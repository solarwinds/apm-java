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

package com.solarwinds.opentelemetry.extensions.profiling;

import com.solarwinds.joboe.config.JavaRuntimeVersionChecker;
import com.solarwinds.joboe.logging.Logger;
import com.solarwinds.joboe.logging.LoggerFactory;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.common.ComponentLoader;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextStorage;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.profiles.ProfileExporter;
import io.opentelemetry.sdk.resources.Resource;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * JFR based profiling, linked to spans.
 *
 * <ul>
 *   <li>Span tracking ({@value #SPAN_TRACKING_KEY}, defaults to {@value #ENABLED_KEY}): every
 *       context attach emits a {@value JfrProfileConverter#SCOPE_EVENT} JFR event, so JFR
 *       recordings of this JVM can link their samples to spans.
 *   <li>{@value #ENABLED_KEY}: the agent records and exports profiles continuously.
 *   <li>{@value #JFR_DIRECTORY_KEY}: JFR files saved into this directory, e.g. with {@code jcmd
 *       <pid> JFR.dump}, are exported and deleted. This is how profiling is turned on and off for a
 *       running application.
 * </ul>
 *
 * <p>Settings are read once at startup, from system properties and environment variables. This
 * class runs on Java 8 too, so nothing JFR related is touched before {@link #isSupported()} is
 * checked.
 */
public final class ContinuousProfiler {
  private static final Logger logger = LoggerFactory.getLogger();

  static final String ENABLED_KEY = "sw.otel.profiling.enabled";

  static final String EXPORT_INTERVAL_KEY = "sw.otel.profiling.export.interval";

  static final String SAMPLE_PERIOD_KEY = "sw.otel.profiling.sample.period";

  static final String JFR_DIRECTORY_KEY = "sw.otel.profiling.jfr.directory";

  static final String SPAN_TRACKING_KEY = "sw.otel.profiling.span.tracking";

  static final String JFR_DIRECTORY_POLL_INTERVAL_KEY =
      "sw.otel.profiling.jfr.directory.poll.interval";

  static final String JFR_DIRECTORY_MAX_FILE_SIZE_KEY =
      "sw.otel.profiling.jfr.directory.max.file.size.mb";

  static final String MIN_JAVA_VERSION = "11";

  static final Duration DEFAULT_EXPORT_INTERVAL = Duration.ofSeconds(60);

  static final Duration MIN_EXPORT_INTERVAL = Duration.ofSeconds(1);

  static final Duration DEFAULT_SAMPLE_PERIOD = Duration.ofMillis(20);

  static final Duration MIN_SAMPLE_PERIOD = Duration.ofMillis(1);

  static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(5);

  static final Duration MIN_POLL_INTERVAL = Duration.ofSeconds(1);

  static final long DEFAULT_MAX_FILE_SIZE_MB = 100;

  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

  private static boolean contextStorageWrapped;

  @Nullable private static ProfileExporter exporter;

  @Nullable private static ProfilingSession session;

  @Nullable private static JfrDirectoryExporter directoryExporter;

  private ContinuousProfiler() {}

  /**
   * Turns span tracking on if configured, see {@link #isSpanTrackingEnabled}. Must run before
   * {@link ContextStorage#get()} is first called.
   */
  public static void installContextStorageWrapper() {
    installContextStorageWrapper(launchConfig());
  }

  static synchronized void installContextStorageWrapper(ConfigProperties profilingConfig) {
    if (contextStorageWrapped || !isSpanTrackingEnabled(profilingConfig) || !isSupported()) {
      return;
    }

    try {
      ContextStorage.addWrapper(ScopeRecordingContextStorage::new);
      contextStorageWrapped = true;
      // initializing the event class registers it with JFR, which initializes JFR (~100ms); do it
      // off the first request.
      daemonThreads("jfr-event-init")
          .newThread(
              () -> {
                try {
                  Class.forName(
                      ScopeEvent.class.getName(), true, ScopeEvent.class.getClassLoader());
                } catch (Throwable e) {
                  logger.debug("Unable to initialize the JFR scope event: " + e);
                }
              })
          .start();
    } catch (Throwable e) {
      logger.warn("Unable to wrap the context storage, profiles will not be linked to spans", e);
    }
  }

  /**
   * Starts continuous profiling and the JFR directory export as configured. The exporter is
   * configured from {@code sdkConfig}, which is null with declarative configuration.
   */
  public static void start(Resource resource, @Nullable ConfigProperties sdkConfig) {
    ConfigProperties profilingConfig = launchConfig();
    start(resource, sdkConfig != null ? sdkConfig : profilingConfig, profilingConfig);
  }

  static synchronized void start(
      Resource resource, ConfigProperties exporterConfig, ConfigProperties config) {
    boolean enabled = config.getBoolean(ENABLED_KEY, false);
    String directory = config.getString(JFR_DIRECTORY_KEY);
    if (!enabled && directory == null) {
      return;
    }

    if (!isSupported()) {
      logger.warn("Profiling requires Java 11 or later with JFR.");
      return;
    }

    if (!contextStorageWrapped) {
      logger.info(
          "Span tracking is off, profiles will not be linked to spans. Set "
              + SPAN_TRACKING_KEY
              + "=true to turn it on.");

    } else if (!(ContextStorage.get() instanceof ScopeRecordingContextStorage)) {
      logger.warn(
          "The context storage wrapper is not active, profiles will not be linked to spans");
    }

    Duration exportInterval =
        atLeast(
            EXPORT_INTERVAL_KEY,
            config.getDuration(EXPORT_INTERVAL_KEY, DEFAULT_EXPORT_INTERVAL),
            MIN_EXPORT_INTERVAL,
            DEFAULT_EXPORT_INTERVAL);
    try {
      exporter = OtlpProfileExporter.from(exporterConfig);
      if (enabled) {
        Duration samplePeriod =
            atLeast(
                SAMPLE_PERIOD_KEY,
                config.getDuration(SAMPLE_PERIOD_KEY, DEFAULT_SAMPLE_PERIOD),
                MIN_SAMPLE_PERIOD,
                DEFAULT_SAMPLE_PERIOD);
        session = new ProfilingSession(exporter, resource, exportInterval, samplePeriod);
        session.start();
      }

      if (directory != null) {
        Duration pollInterval =
            atLeast(
                JFR_DIRECTORY_POLL_INTERVAL_KEY,
                config.getDuration(JFR_DIRECTORY_POLL_INTERVAL_KEY, DEFAULT_POLL_INTERVAL),
                MIN_POLL_INTERVAL,
                DEFAULT_POLL_INTERVAL);

        long maxFileSizeMb =
            config.getLong(JFR_DIRECTORY_MAX_FILE_SIZE_KEY, DEFAULT_MAX_FILE_SIZE_MB);

        if (maxFileSizeMb < 1) {
          logger.warn(
              String.format(
                  "%s=%d is below the minimum of 1, using %d",
                  JFR_DIRECTORY_MAX_FILE_SIZE_KEY, maxFileSizeMb, DEFAULT_MAX_FILE_SIZE_MB));
          maxFileSizeMb = DEFAULT_MAX_FILE_SIZE_MB;
        }

        JfrDirectoryExporter candidate =
            new JfrDirectoryExporter(
                Paths.get(directory),
                exporter,
                resource,
                exportInterval,
                pollInterval,
                maxFileSizeMb * 1024 * 1024);
        try {
          candidate.start();
          directoryExporter = candidate;

        } catch (Throwable e) {
          // continuous profiling is unaffected
          logger.warn("JFR directory export is disabled: " + e.getMessage(), e);
          candidate.shutdown();
        }
      }
    } catch (Throwable e) {
      logger.warn("Profiling is disabled: unable to start it", e);
      shutdown();
    }
  }

  /** Stops profiling from a JVM shutdown hook. */
  public static synchronized void shutdown() {
    if (session != null) {
      session.shutdown();
      session = null;
    }

    if (directoryExporter != null) {
      directoryExporter.shutdown();
      directoryExporter = null;
    }

    if (exporter != null) {
      exporter.shutdown().join(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      exporter = null;
    }
  }

  /**
   * Span tracking follows the agent's own recording ({@value #ENABLED_KEY}) unless {@value
   * #SPAN_TRACKING_KEY} explicitly turns it on, e.g. for recordings started with jcmd, or off.
   */
  static boolean isSpanTrackingEnabled(ConfigProperties config) {
    Boolean explicit = config.getBoolean(SPAN_TRACKING_KEY);
    return explicit != null ? explicit : config.getBoolean(ENABLED_KEY, false);
  }

  /**
   * The profiling settings, read from system properties and environment variables only: span
   * tracking is decided before the SDK configuration exists, and both must agree.
   */
  private static ConfigProperties launchConfig() {
    return DefaultConfigProperties.create(
        Collections.emptyMap(),
        ComponentLoader.forClassLoader(ContinuousProfiler.class.getClassLoader()));
  }

  @SuppressWarnings("Since15")
  private static boolean isSupported() {
    if (!isSupportedJavaVersion(System.getProperty("java.version"))) {
      return false;
    }

    try {
      return FlightRecorder.isAvailable();
    } catch (Throwable e) {
      return false;
    }
  }

  static ThreadFactory daemonThreads(String name) {
    AtomicInteger count = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, "SolarwindsAPM-" + name + "-" + count.incrementAndGet());
      thread.setDaemon(true);
      // the agent's threads must not keep an application class loader alive
      thread.setContextClassLoader(null);
      return thread;
    };
  }

  static boolean isSupportedJavaVersion(@Nullable String javaVersion) {
    return javaVersion != null
        && JavaRuntimeVersionChecker.isJdkVersionGreaterOrEqualToRef(MIN_JAVA_VERSION, javaVersion);
  }

  static Duration atLeast(String key, Duration value, Duration min, Duration fallback) {
    if (value.compareTo(min) < 0) {
      logger.warn(
          String.format(
              "%s=%dms is below the minimum of %dms, using %dms",
              key, value.toMillis(), min.toMillis(), fallback.toMillis()));
      return fallback;
    }
    return value;
  }

  /** Emits a {@link ScopeEvent} for every context attach, for as long as the scope is open. */
  static final class ScopeRecordingContextStorage implements ContextStorage {
    // never let span tracking break context propagation
    private static volatile boolean failed;

    private final ContextStorage delegate;

    ScopeRecordingContextStorage(ContextStorage delegate) {
      this.delegate = delegate;
    }

    @Override
    public Scope attach(@NonNull Context toAttach) {
      Scope scope = delegate.attach(toAttach);
      if (failed) {
        return scope;
      }

      ScopeEvent event;
      try {
        SpanContext spanContext = Span.fromContext(toAttach).getSpanContext();
        event = new ScopeEvent(spanContext.getTraceId(), spanContext.getSpanId());
        event.begin();

      } catch (Throwable e) {
        failed = true;
        logger.warn("Span tracking failed, profiles will not be linked to spans", e);
        return scope;
      }

      return () -> {
        if (event.shouldCommit()) {
          event.commit();
        }
        scope.close();
      };
    }

    @Override
    @Nullable public Context current() {
      return delegate.current();
    }
  }

  @SuppressWarnings("Since15")
  @Name(JfrProfileConverter.SCOPE_EVENT)
  @Label("Context Scope")
  @Category("SolarWinds APM")
  @Description("A span (or no span, if the ids are invalid) was current on the event thread")
  @StackTrace(false)
  static final class ScopeEvent extends Event {
    @Label("Trace Id")
    final String traceId;

    @Label("Span Id")
    final String spanId;

    ScopeEvent(String traceId, String spanId) {
      this.traceId = traceId;
      this.spanId = spanId;
    }
  }
}
