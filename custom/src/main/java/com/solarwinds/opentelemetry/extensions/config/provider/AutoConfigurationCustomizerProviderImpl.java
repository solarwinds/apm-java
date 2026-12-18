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

package com.solarwinds.opentelemetry.extensions.config.provider;

import com.google.auto.service.AutoService;
import com.solarwinds.joboe.config.InvalidConfigException;
import com.solarwinds.joboe.config.JavaRuntimeVersionChecker;
import com.solarwinds.joboe.logging.Logger;
import com.solarwinds.joboe.logging.LoggerFactory;
import com.solarwinds.opentelemetry.extensions.MetricExporterCustomizer;
import com.solarwinds.opentelemetry.extensions.ResourceCustomizer;
import com.solarwinds.opentelemetry.extensions.SharedPropertiesSupplier;
import com.solarwinds.opentelemetry.extensions.SolarwindsPropertiesSupplier;
import com.solarwinds.opentelemetry.extensions.SolarwindsTracerProviderCustomizer;
import com.solarwinds.opentelemetry.extensions.config.ConfigurationLoader;
import com.solarwinds.opentelemetry.extensions.config.LogRecordExporterCustomizer;
import com.solarwinds.opentelemetry.extensions.config.SpanExporterCustomizer;
import com.solarwinds.opentelemetry.extensions.profiling.ContinuousProfiler;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import javax.annotation.Nonnull;

/**
 * An implementation of {@link AutoConfigurationCustomizer} which serves as the bootstrap for our
 * distro. It's the first user class loaded by the upstream agent. We use the opportunity to
 * bootstrap our configuration via static code.
 */
@AutoService({AutoConfigurationCustomizerProvider.class})
public class AutoConfigurationCustomizerProviderImpl
    implements AutoConfigurationCustomizerProvider {
  private static final Logger logger = LoggerFactory.getLogger();

  private static boolean agentEnabled = true;

  public static boolean isAgentEnabled() {
    return agentEnabled;
  }

  @Override
  public void customize(@Nonnull AutoConfigurationCustomizer autoConfiguration) {
    try {
      ConfigurationLoader.load();
      logger.debug("Loaded via normal config");
      ContinuousProfiler.installContextStorageWrapper();
      if (!JavaRuntimeVersionChecker.isJdkVersionSupported()) {
        logger.warn(
            String.format(
                "Profiling is not supported for Java runtime version: %s . The lowest Java version supported for profiling is %s.",
                System.getProperty("java.version"), JavaRuntimeVersionChecker.minVersionSupported));
      }

    } catch (InvalidConfigException invalidConfigException) {
      logger.warn("Error loading agent config", invalidConfigException);
      agentEnabled = false;

      // This is fine because this method is invoked before the SDK configuration is loaded
      System.setProperty("otel.sdk.disabled", "true");
      logger.warn("Solarwinds' extension is disabled");
      return;
    }

    autoConfiguration
        .addPropertiesSupplier(new SharedPropertiesSupplier())
        .addPropertiesSupplier(new SolarwindsPropertiesSupplier())
        .addTracerProviderCustomizer(new SolarwindsTracerProviderCustomizer())
        .addMetricExporterCustomizer(new MetricExporterCustomizer())
        .addSpanExporterCustomizer(new SpanExporterCustomizer())
        .addLogRecordExporterCustomizer(new LogRecordExporterCustomizer())
        .addResourceCustomizer(new ResourceCustomizer());
  }
}
