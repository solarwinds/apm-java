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

import com.solarwinds.joboe.logging.Logger;
import com.solarwinds.joboe.logging.LoggerFactory;
import io.opentelemetry.sdk.profiles.ProfileExporter;
import io.opentelemetry.sdk.profiles.data.ProfileData;
import io.opentelemetry.sdk.resources.Resource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;

/** Records CPU samples and context scopes with JFR, exporting a profile every interval. */
@SuppressWarnings("Since15")
final class ProfilingSession {
  private static final Logger logger = LoggerFactory.getLogger();

  private static final String RECORDING_NAME = "solarwinds-continuous-profiling";

  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

  private static final Duration MAX_LINK_GRACE_PERIOD = Duration.ofSeconds(10);

  private final ProfileExporter exporter;

  private final Resource resource;

  private final Duration exportInterval;

  private final Duration samplePeriod;

  private final Duration linkGracePeriod;

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          ContinuousProfiler.daemonThreads("continuous-profiler"));

  // only touched on the scheduler thread
  private Recording recording;

  private Instant windowStart;

  ProfilingSession(
      ProfileExporter exporter, Resource resource, Duration exportInterval, Duration samplePeriod) {
    this.exporter = exporter;
    this.resource = resource;
    this.exportInterval = exportInterval;
    this.samplePeriod = samplePeriod;
    this.linkGracePeriod = linkGracePeriod(exportInterval);
  }

  /**
   * A scope event is only written when its scope closes, so samples taken shortly before an export
   * would miss the scopes still open at that moment. Each export therefore stops this long before
   * the time it runs at.
   */
  static Duration linkGracePeriod(Duration exportInterval) {
    Duration half = exportInterval.dividedBy(2);
    return half.compareTo(MAX_LINK_GRACE_PERIOD) < 0 ? half : MAX_LINK_GRACE_PERIOD;
  }

  void start() {
    // JFR initialization takes a while, keep it off the caller's thread
    scheduler.execute(this::startRecording);
    long intervalMillis = exportInterval.toMillis();

    scheduler.scheduleWithFixedDelay(
        this::exportWindow, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
  }

  /**
   * Runs from a JVM shutdown hook. JFR's own hook deletes the recording's chunk files concurrently,
   * so the recording is left alone and samples taken since the last export are not exported.
   */
  void shutdown() {
    scheduler.shutdownNow();
    try {
      scheduler.awaitTermination(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void startRecording() {
    try {
      Recording newRecording = new Recording();
      newRecording.setName(RECORDING_NAME);
      newRecording.setToDisk(true);

      // dumps rotate chunks, so twice the interval covers the window even with the grace period
      newRecording.setMaxAge(exportInterval.multipliedBy(2));
      newRecording.enable(JfrProfileConverter.EXECUTION_SAMPLE_EVENT).withPeriod(samplePeriod);
      newRecording.enable(JfrProfileConverter.SCOPE_EVENT);

      newRecording.start();
      windowStart = Instant.now();
      recording = newRecording;

      logger.info(
          String.format(
              "Continuous profiling started: sample period %dms, export interval %ds",
              samplePeriod.toMillis(), exportInterval.getSeconds()));

    } catch (Throwable e) {
      logger.warn("Continuous profiling disabled: unable to start JFR recording", e);
      scheduler.shutdown();
    }
  }

  private void exportWindow() {
    if (recording == null) {
      return;
    }

    Instant windowEnd = Instant.now().minus(linkGracePeriod);
    Path file = null;
    try {
      file = Files.createTempFile("solarwinds-profile-", ".jfr");
      recording.dump(file);
      List<ProfileData> profiles =
          JfrProfileConverter.convertWindow(file, windowStart, windowEnd, samplePeriod, resource);

      JfrProfileConverter.export(exporter, profiles);

    } catch (Throwable e) {
      logger.warn("Continuous profiling: unable to collect or export profile", e);

    } finally {
      windowStart = windowEnd;
      if (file != null) {
        try {
          Files.deleteIfExists(file);
        } catch (Exception e) {
          logger.debug("Continuous profiling: unable to delete " + file);
        }
      }
    }
  }
}
