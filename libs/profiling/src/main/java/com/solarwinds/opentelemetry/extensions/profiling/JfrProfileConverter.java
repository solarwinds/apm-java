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

import com.solarwinds.opentelemetry.extensions.BuildConfig;
import io.opentelemetry.api.common.Value;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.profiles.ProfileExporter;
import io.opentelemetry.sdk.profiles.ProfilesDictionaryCompositor;
import io.opentelemetry.sdk.profiles.SampleCompositionBuilder;
import io.opentelemetry.sdk.profiles.SampleCompositionKey;
import io.opentelemetry.sdk.profiles.data.FunctionData;
import io.opentelemetry.sdk.profiles.data.KeyValueAndUnitData;
import io.opentelemetry.sdk.profiles.data.LineData;
import io.opentelemetry.sdk.profiles.data.LinkData;
import io.opentelemetry.sdk.profiles.data.LocationData;
import io.opentelemetry.sdk.profiles.data.ProfileData;
import io.opentelemetry.sdk.profiles.data.ProfilesDictionaryData;
import io.opentelemetry.sdk.profiles.data.SampleData;
import io.opentelemetry.sdk.profiles.data.StackData;
import io.opentelemetry.sdk.profiles.data.ValueTypeData;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.IdGenerator;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import jdk.jfr.EventType;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/**
 * Converts the {@code jdk.ExecutionSample} events of a JFR recording into OTLP profiles, linking
 * each sample to the span that was current on the sampled thread, as recorded by {@link
 * #SCOPE_EVENT} events.
 *
 * <p>Events in a recording are not ordered by time, so the recording is read twice: once to index
 * the scopes and once to convert the samples. Adapted from the unpublished opentelemetry-java
 * {@code opentelemetry-jfr-profiles-shim} module.
 */
@SuppressWarnings("Since15")
final class JfrProfileConverter {
  static final String EXECUTION_SAMPLE_EVENT = "jdk.ExecutionSample";

  static final String SCOPE_EVENT = "com.solarwinds.opentelemetry.ContextScope";

  static final InstrumentationScopeInfo SCOPE_INFO =
      InstrumentationScopeInfo.builder("com.solarwinds.apm.java/continuous-profiling")
          .setVersion(BuildConfig.SOLARWINDS_AGENT_VERSION)
          .build();

  private static final Duration EXPORT_TIMEOUT = Duration.ofSeconds(30);

  private final ProfilesDictionaryCompositor dictionary = new ProfilesDictionaryCompositor();

  private final SampleCompositionBuilder samples = new SampleCompositionBuilder();

  private final int threadNameKeyIndex = dictionary.putIfAbsent("thread.name");

  // https://opentelemetry.io/docs/specs/semconv/general/profiles/#frame-types
  private final int jvmFrameTypeIndex =
      dictionary.putIfAbsent(
          KeyValueAndUnitData.create(
              dictionary.putIfAbsent("profile.frame.type"), Value.of("jvm"), 0));

  private boolean empty = true;

  private JfrProfileConverter() {}

  /** Converts the samples taken in [{@code start}, {@code end}) into at most one profile. */
  static List<ProfileData> convertWindow(
      Path recording, Instant start, Instant end, Duration samplePeriod, Resource resource)
      throws IOException {
    long startNanos = toEpochNanos(start);
    long endNanos = toEpochNanos(end);

    return convert(
        recording,
        Index.read(recording),
        startNanos,
        endNanos,
        Math.max(endNanos - startNanos, 1),
        samplePeriod.toNanos(),
        resource);
  }

  /**
   * Converts all samples of a recording, one profile per {@code windowSize}. The sample period is
   * taken from the recording's settings.
   */
  static List<ProfileData> convertFile(Path recording, Duration windowSize, Resource resource)
      throws IOException {
    Index index = Index.read(recording);
    if (index.firstSample > index.lastSample) {
      return Collections.emptyList();
    }

    return convert(
        recording,
        index,
        index.firstSample,
        index.lastSample + 1,
        windowSize.toNanos(),
        index.samplePeriod,
        resource);
  }

  static boolean export(ProfileExporter exporter, List<ProfileData> profiles) {
    CompletableResultCode result = exporter.export((profiles));
    result.join(EXPORT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    return result.isSuccess();
  }

  private static List<ProfileData> convert(
      Path recording,
      Index index,
      long start,
      long end,
      long windowSize,
      long samplePeriod,
      Resource resource)
      throws IOException {

    Map<Long, JfrProfileConverter> windows = new TreeMap<>();
    try (RecordingFile file = new RecordingFile(recording)) {
      while (file.hasMoreEvents()) {
        RecordedEvent event = file.readEvent();
        if (!EXECUTION_SAMPLE_EVENT.equals(event.getEventType().getName())) {
          continue;
        }

        long timestamp = toEpochNanos(event.getStartTime());
        if (timestamp >= start && timestamp < end) {
          windows
              .computeIfAbsent(
                  (timestamp - start) / windowSize, window -> new JfrProfileConverter())
              .accept(event, timestamp, index.scopes);
        }
      }
    }

    List<ProfileData> profiles = new ArrayList<>(windows.size());
    for (Map.Entry<Long, JfrProfileConverter> window : windows.entrySet()) {

      if (!window.getValue().empty) {
        long windowStart = start + window.getKey() * windowSize;
        long windowEnd = Math.min(windowStart + windowSize, end);

        profiles.add(
            window
                .getValue()
                .toProfileData(windowStart, windowEnd - windowStart, samplePeriod, resource));
      }
    }
    return profiles;
  }

  private void accept(RecordedEvent event, long timestamp, ScopeIndex scopes) {
    RecordedThread thread = event.getThread("sampledThread");
    RecordedStackTrace stackTrace = event.getStackTrace();
    if (thread == null || stackTrace == null) {
      // spec valid, but backends can't group or render these in a useful way
      return;
    }

    String threadName = thread.getJavaName() != null ? thread.getJavaName() : "";
    int threadNameIndex =
        dictionary.putIfAbsent(
            KeyValueAndUnitData.create(threadNameKeyIndex, Value.of(threadName), 0));

    LinkData link = scopes.find(thread.getJavaThreadId(), timestamp);
    int linkIndex = link != null ? dictionary.putIfAbsent(link) : 0;

    samples.add(
        new SampleCompositionKey(
            stackIndex(stackTrace.getFrames()),
            Collections.singletonList(threadNameIndex),
            linkIndex),
        null,
        timestamp);
    empty = false;
  }

  /** Frames are ordered leaf first, as in the profiles stack table. */
  private int stackIndex(List<RecordedFrame> frames) {
    List<Integer> locationIndices = new ArrayList<>(frames.size());

    for (RecordedFrame frame : frames) {
      int nameIndex = dictionary.putIfAbsent(functionName(frame.getMethod()));
      int functionIndex = dictionary.putIfAbsent(FunctionData.create(nameIndex, 0, 0, 0));

      LineData line = LineData.create(functionIndex, Math.max(frame.getLineNumber(), 0), 0);
      locationIndices.add(
          dictionary.putIfAbsent(
              LocationData.create(
                  0,
                  0,
                  Collections.singletonList(line),
                  Collections.singletonList(jvmFrameTypeIndex))));
    }

    return dictionary.putIfAbsent(StackData.create(locationIndices));
  }

  private static String functionName(RecordedMethod method) {
    String type = method.getType() != null ? method.getType().getName() : "";
    String name = method.getName() != null ? method.getName() : "";
    return type + "." + name;
  }

  private ProfileData toProfileData(
      long startNanos, long durationNanos, long samplePeriodNanos, Resource resource) {

    List<SampleData> sampleData = samples.build();
    ValueTypeData sampleType =
        ValueTypeData.create(dictionary.putIfAbsent("samples"), dictionary.putIfAbsent("count"));

    ValueTypeData periodType =
        ValueTypeData.create(dictionary.putIfAbsent("cpu"), dictionary.putIfAbsent("nanoseconds"));

    return ProfileData.create(
        resource,
        SCOPE_INFO,
        withZeroValueAttribute(dictionary.getProfileDictionaryData()),
        sampleType,
        sampleData,
        startNanos,
        durationNanos,
        periodType,
        samplePeriodNanos,
        IdGenerator.random().generateTraceId(),
        0,
        null,
        ByteBuffer.allocate(0),
        Collections.emptyList());
  }

  /**
   * The compositor seeds {@code attribute_table[0]} with an empty string value, but the spec
   * requires the zero value there and receivers such as the collector reject anything else.
   */
  static ProfilesDictionaryData withZeroValueAttribute(ProfilesDictionaryData dictionary) {
    List<KeyValueAndUnitData> attributes = new ArrayList<>(dictionary.getAttributeTable());
    attributes.set(0, KeyValueAndUnitData.create(0, Value.empty(), 0));

    return ProfilesDictionaryData.create(
        dictionary.getMappingTable(),
        dictionary.getLocationTable(),
        dictionary.getFunctionTable(),
        dictionary.getLinkTable(),
        dictionary.getStringTable(),
        attributes,
        dictionary.getStackTable());
  }

  static long toEpochNanos(Instant instant) {
    return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
  }

  /** Parses a JFR period setting such as {@code "20 ms"} into nanoseconds, or 0 when unknown. */
  static long parsePeriodNanos(String value) {
    String[] parts = value.trim().split("\\s+");
    if (parts.length != 2) {
      return 0;
    }

    long amount;
    try {
      amount = Long.parseLong(parts[0]);
    } catch (NumberFormatException e) {
      return 0;
    }

    switch (parts[1]) {
      case "ns":
        return amount;
      case "us":
        return TimeUnit.MICROSECONDS.toNanos(amount);
      case "ms":
        return TimeUnit.MILLISECONDS.toNanos(amount);
      case "s":
        return TimeUnit.SECONDS.toNanos(amount);
      case "m":
        return TimeUnit.MINUTES.toNanos(amount);
      case "h":
        return TimeUnit.HOURS.toNanos(amount);
      case "d":
        return TimeUnit.DAYS.toNanos(amount);
      default:
        return 0;
    }
  }

  /** What the first pass over a recording learns: scopes, sample time range and sample period. */
  private static final class Index {
    final ScopeIndex scopes;

    final long firstSample;

    final long lastSample;

    final long samplePeriod;

    private Index(ScopeIndex scopes, long firstSample, long lastSample, long samplePeriod) {
      this.scopes = scopes;
      this.firstSample = firstSample;
      this.lastSample = lastSample;
      this.samplePeriod = samplePeriod;
    }

    static Index read(Path recording) throws IOException {
      ScopeIndex.Builder scopes = ScopeIndex.builder();
      long firstSample = Long.MAX_VALUE;
      long lastSample = Long.MIN_VALUE;

      long samplePeriod = 0;
      try (RecordingFile file = new RecordingFile(recording)) {
        long executionSampleTypeId = -1;

        for (EventType type : file.readEventTypes()) {
          if (EXECUTION_SAMPLE_EVENT.equals(type.getName())) {
            executionSampleTypeId = type.getId();
            break;
          }
        }

        while (file.hasMoreEvents()) {
          RecordedEvent event = file.readEvent();
          String name = event.getEventType().getName();

          if (SCOPE_EVENT.equals(name)) {
            RecordedThread thread = event.getThread();
            if (thread != null) {
              scopes.add(
                  thread.getJavaThreadId(),
                  toEpochNanos(event.getStartTime()),
                  toEpochNanos(event.getEndTime()),
                  event.getString("traceId"),
                  event.getString("spanId"));
            }

          } else if (EXECUTION_SAMPLE_EVENT.equals(name)) {
            long timestamp = toEpochNanos(event.getStartTime());
            firstSample = Math.min(firstSample, timestamp);

            lastSample = Math.max(lastSample, timestamp);

          } else if ("jdk.ActiveSetting".equals(name)
              && event.getLong("id") == executionSampleTypeId
              && "period".equals(event.getString("name"))) {

            // with several recordings JFR samples at the shortest period
            long period = parsePeriodNanos(event.getString("value"));
            if (period > 0 && (samplePeriod == 0 || period < samplePeriod)) {
              samplePeriod = period;
            }
          }
        }
      }
      return new Index(scopes.build(), firstSample, lastSample, samplePeriod);
    }
  }
}
