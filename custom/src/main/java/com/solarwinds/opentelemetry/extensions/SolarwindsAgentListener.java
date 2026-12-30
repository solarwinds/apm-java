/*
 * © SolarWinds Worldwide, LLC. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.solarwinds.opentelemetry.extensions;

import static com.solarwinds.opentelemetry.extensions.config.provider.AutoConfigurationCustomizerProviderImpl.isAgentEnabled;

import com.google.auto.service.AutoService;
import com.solarwinds.joboe.config.ConfigManager;
import com.solarwinds.joboe.config.ConfigProperty;
import com.solarwinds.joboe.config.JavaRuntimeVersionChecker;
import com.solarwinds.joboe.config.ServiceKeyUtils;
import com.solarwinds.joboe.core.ReporterFactory;
import com.solarwinds.joboe.core.profiler.Profiler;
import com.solarwinds.joboe.core.profiler.ProfilerSetting;
import com.solarwinds.joboe.core.rpc.ClientManagerProvider;
import com.solarwinds.joboe.core.rpc.RpcClientManager;
import com.solarwinds.joboe.core.util.DaemonThreadFactory;
import com.solarwinds.joboe.core.util.HostInfoUtils;
import com.solarwinds.joboe.logging.LogSanitizer;
import com.solarwinds.joboe.logging.Logger;
import com.solarwinds.joboe.logging.LoggerFactory;
import com.solarwinds.joboe.sampling.SettingsManager;
import com.solarwinds.opentelemetry.core.AgentState;
import com.solarwinds.opentelemetry.extensions.config.SdkResourceServiceName;
import com.solarwinds.opentelemetry.extensions.profiling.ContinuousProfiler;
import io.opentelemetry.javaagent.extension.AgentListener;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.internal.AutoConfigureUtil;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.internal.SdkTracerProviderUtil;
import io.opentelemetry.semconv.ServiceAttributes;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Executes startup task after it's safe to do so. See <a
 * href="https://github.com/appoptics/opentelemetry-custom-distro/pull/7">...</a>
 */
@AutoService(AgentListener.class)
public class SolarwindsAgentListener implements AgentListener {
  private static final Logger logger = LoggerFactory.getLogger();

  @Override
  public void afterAgent(AutoConfiguredOpenTelemetrySdk autoConfiguredOpenTelemetrySdk) {
    if (isAgentEnabled()) {
      Resource resource = resolveResource(autoConfiguredOpenTelemetrySdk.getOpenTelemetrySdk());
      String serviceName =
          resource != null ? resource.getAttribute(ServiceAttributes.SERVICE_NAME) : null;
      logger.info("Resolved service name: " + LogSanitizer.sanitize(serviceName));
      SdkResourceServiceName.set(serviceName);

      ConfigProperties sdkConfig = AutoConfigureUtil.getConfig(autoConfiguredOpenTelemetrySdk);
      ContinuousProfiler.start(resource != null ? resource : Resource.getDefault(), sdkConfig);
      executeStartupTasks(serviceName);

      registerShutdownTasks();
      logger.info(
          "Successfully submitted SolarwindsAPM OpenTelemetry extensions initialization tasks");
    }
  }

  /**
   * Reads the final {@code service.name} from the built SDK's resource. Works for both declarative
   * and system config since the tracer provider always carries the merged resource.
   */
  static String resolveServiceName(OpenTelemetrySdk sdk) {
    Resource resource = resolveResource(sdk);
    return resource != null ? resource.getAttribute(ServiceAttributes.SERVICE_NAME) : null;
  }

  static Resource resolveResource(OpenTelemetrySdk sdk) {
    if (sdk == null) {
      return null;
    }

    try {
      return SdkTracerProviderUtil.getSdkResourceProvider(sdk.getSdkTracerProvider()).getResource();
    } catch (RuntimeException e) {
      logger.warn("Unable to read the SDK resource", e);
      return null;
    }
  }

  /** The service key for the profiling client, carrying the final, normalized service name. */
  static String profilingServiceKey(String serviceName) {
    return ServiceKeyUtils.withServiceName(
        ConfigManager.getConfigOptional(ConfigProperty.AGENT_SERVICE_KEY, ""), serviceName);
  }

  private void executeStartupTasks(String serviceName) {
    ExecutorService service =
        Executors.newSingleThreadExecutor(DaemonThreadFactory.newInstance("post-startup-tasks"));

    AgentState.setStartupTasksFuture(
        service.submit(
            () -> {
              try {
                logger.info("Starting startup task");
                // trigger init on the Settings reader

                logger.debug("Initializing HostUtils");
                HostInfoUtils.NetworkAddressInfo networkAddressInfo =
                    HostInfoUtils.getNetworkAddressInfo();
                List<String> ipAddresses =
                    networkAddressInfo != null
                        ? networkAddressInfo.getIpAddresses()
                        : Collections.<String>emptyList();

                logger.debug(
                    () ->
                        "Detected host id: "
                            + HostInfoUtils.getHostId()
                            + " ip addresses: "
                            + ipAddresses);

                CountDownLatch settingsLatch = SettingsManager.getSettingsAvailableLatch();
                logger.debug("Initialized HostUtils");

                ProfilerSetting profilerSetting =
                    (ProfilerSetting) ConfigManager.getConfig(ConfigProperty.PROFILER);
                if (JavaRuntimeVersionChecker.isJdkVersionSupported()
                    && profilerSetting != null
                    && profilerSetting.isEnabled()) {
                  logger.debug(() -> "Profiler is enabled, local settings : " + profilerSetting);
                  Profiler.initialize(
                      profilerSetting,
                      ReporterFactory.getInstance()
                          .createQueuingEventReporter(
                              RpcClientManager.getClient(
                                  RpcClientManager.OperationType.PROFILING,
                                  profilingServiceKey(serviceName))));
                } else {
                  logger.info("Profiler is disabled, local settings : " + profilerSetting);
                }

                // now wait for all the latches (for now there's only one for settings)
                try {
                  if (settingsLatch != null) {
                    settingsLatch.await();
                  }
                } catch (InterruptedException e) {
                  logger.warn(
                      "Failed to wait for settings from RpcSettingsReader : " + e.getMessage());
                }
              } catch (Throwable e) {
                logger.warn("Failed post system startup operations due to : " + e.getMessage(), e);
              }
              logger.info("Startup task completed");
            }));
    service.shutdown();
  }

  private void registerShutdownTasks() {
    Thread shutdownThread =
        new Thread("SolarwindsAPM-shutdown-hook") {
          @Override
          public void run() {
            ContinuousProfiler.shutdown();
            ClientManagerProvider
                .closeAllManagers(); // close all rpc client, this should flush out all messages or
            // stop immediately (if not connected)
          }
        };

    shutdownThread.setContextClassLoader(null); // avoid memory leak warning
    Runtime.getRuntime().addShutdownHook(shutdownThread);
  }
}
