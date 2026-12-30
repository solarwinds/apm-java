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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.ValueType;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextStorage;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.profiles.data.LinkData;
import io.opentelemetry.sdk.profiles.data.ProfileData;
import io.opentelemetry.sdk.profiles.data.ProfilesDictionaryData;
import io.opentelemetry.sdk.profiles.data.SampleData;
import io.opentelemetry.sdk.resources.Resource;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("Since15")
class JfrProfileConverterTest {
  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";

  private static final String SPAN_ID = "b7ad6b7169203331";

  private static final Duration SAMPLE_PERIOD = Duration.ofMillis(10);

  private static final Resource RESOURCE =
      Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "profiled"));

  private static ProfileData profile;

  private static Path recordingFile;

  private static Instant start;

  private static Instant end;

  @TempDir static Path tempDir;

  @BeforeAll
  static void recordProfile() throws Exception {
    ContextStorage storage =
        new ContinuousProfiler.ScopeRecordingContextStorage(ContextStorage.defaultStorage());
    Context spanContext =
        Context.root()
            .with(
                Span.wrap(
                    SpanContext.create(
                        TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault())));

    try (Recording recording = new Recording()) {
      recording.enable(JfrProfileConverter.EXECUTION_SAMPLE_EVENT).withPeriod(SAMPLE_PERIOD);
      recording.enable(JfrProfileConverter.SCOPE_EVENT);

      // recorded by the default and profile settings, which is where the sample period comes from
      recording.enable("jdk.ActiveSetting");
      recording.start();

      start = Instant.now();
      Scope scope = storage.attach(spanContext);
      try {
        spinInsideSpan();
      } finally {
        scope.close();
      }

      spinOutsideSpan();
      end = Instant.now();
      recording.stop();

      recordingFile = tempDir.resolve("recording.jfr");
      recording.dump(recordingFile);
      List<ProfileData> profiles =
          JfrProfileConverter.convertWindow(recordingFile, start, end, SAMPLE_PERIOD, RESOURCE);

      assertEquals(1, profiles.size());
      profile = profiles.get(0);
    }
  }

  @Test
  void linksSamplesTakenInsideScopeToTheSpan() {
    ProfilesDictionaryData dictionary = profile.getProfileDictionaryData();
    int linkIndex = dictionary.getLinkTable().indexOf(LinkData.create(TRACE_ID, SPAN_ID));
    assertTrue(linkIndex > 0, "span link is in the link table");

    List<SampleData> linked = samplesWithLink(linkIndex);
    assertFalse(linked.isEmpty(), "some samples are linked to the span");

    for (SampleData sample : linked) {
      List<String> functions = functionNames(sample);
      assertTrue(functions.stream().anyMatch(name -> name.endsWith(".spinInsideSpan")));
      assertFalse(functions.stream().anyMatch(name -> name.endsWith(".spinOutsideSpan")));
    }
  }

  @Test
  void doesNotLinkSamplesTakenOutsideScope() {
    List<SampleData> outside =
        profile.getSamples().stream()
            .filter(
                sample ->
                    functionNames(sample).stream()
                        .anyMatch(name -> name.endsWith(".spinOutsideSpan")))
            .collect(Collectors.toList());

    assertFalse(outside.isEmpty(), "samples were taken outside the span");
    outside.forEach(sample -> assertEquals(0, sample.getLinkIndex()));
  }

  @Test
  void attributesSamplesToTheSampledThread() {
    ProfilesDictionaryData dictionary = profile.getProfileDictionaryData();
    String threadName = Thread.currentThread().getName();

    boolean found =
        profile.getSamples().stream()
            .flatMap(sample -> sample.getAttributeIndices().stream())
            .map(index -> dictionary.getAttributeTable().get(index))
            .anyMatch(
                attribute ->
                    "thread.name"
                            .equals(dictionary.getStringTable().get(attribute.getKeyStringIndex()))
                        && threadName.equals(attribute.getValue().getValue()));

    assertTrue(found, "samples carry the thread.name attribute");
  }

  @Test
  void describesTheProfile() {
    List<String> strings = profile.getProfileDictionaryData().getStringTable();
    assertEquals(RESOURCE, profile.getResource());
    assertEquals(JfrProfileConverter.SCOPE_INFO, profile.getInstrumentationScopeInfo());

    assertEquals("samples", strings.get(profile.getSampleType().getTypeStringIndex()));
    assertEquals("count", strings.get(profile.getSampleType().getUnitStringIndex()));
    assertEquals("cpu", strings.get(profile.getPeriodType().getTypeStringIndex()));

    assertEquals("nanoseconds", strings.get(profile.getPeriodType().getUnitStringIndex()));
    assertEquals(SAMPLE_PERIOD.toNanos(), profile.getPeriod());
    assertEquals(toEpochNanos(start), profile.getTimeNanos());

    assertEquals(Duration.between(start, end).toNanos(), profile.getDurationNanos());
    assertEquals(32, profile.getProfileId().length());
  }

  @Test
  void reservesZeroValueAttributeAtIndexZero() {
    assertEquals(
        ValueType.EMPTY,
        profile.getProfileDictionaryData().getAttributeTable().get(0).getValue().getType());
  }

  @Test
  void keepsOnlySamplesInsideTheWindow() {
    long windowStart = profile.getTimeNanos();
    long windowEnd = windowStart + profile.getDurationNanos();

    profile.getSamples().stream()
        .flatMap(sample -> sample.getTimestamps().stream())
        .forEach(
            timestamp ->
                assertTrue(
                    timestamp >= windowStart && timestamp < windowEnd,
                    "sample timestamp is inside the window"));
  }

  @Test
  void convertsWholeFileIntoWindowsUsingTheRecordedSamplePeriod() throws Exception {
    Duration windowSize = Duration.ofMillis(400);
    List<ProfileData> windows =
        JfrProfileConverter.convertFile(recordingFile, windowSize, RESOURCE);

    assertTrue(windows.size() >= 3, "the 1.6s of samples are split into 400ms windows");
    long sampleCount = 0;
    for (int i = 0; i < windows.size(); i++) {
      ProfileData window = windows.get(i);

      assertEquals(SAMPLE_PERIOD.toNanos(), window.getPeriod(), "period read from the recording");
      assertTrue(window.getDurationNanos() <= windowSize.toNanos());
      if (i > 0) {
        assertTrue(
            window.getTimeNanos() >= windows.get(i - 1).getTimeNanos() + windowSize.toNanos());
      }

      for (SampleData sample : window.getSamples()) {
        sampleCount += sample.getTimestamps().size();
        sample
            .getTimestamps()
            .forEach(
                timestamp ->
                    assertTrue(
                        timestamp >= window.getTimeNanos()
                            && timestamp < window.getTimeNanos() + window.getDurationNanos()));
      }
    }

    assertTrue(
        windows.stream()
            .anyMatch(
                window ->
                    window
                        .getProfileDictionaryData()
                        .getLinkTable()
                        .contains(LinkData.create(TRACE_ID, SPAN_ID))),
        "samples in the file are linked to the span");
    assertTrue(sampleCount > 0);
  }

  @Test
  void recordsScopeEventsWithoutStackTracesUnderDefaultSettings() throws Exception {
    ContextStorage storage =
        new ContinuousProfiler.ScopeRecordingContextStorage(ContextStorage.defaultStorage());
    Path file = tempDir.resolve("default-settings.jfr");

    try (Recording recording = new Recording(Configuration.getConfiguration("default"))) {
      recording.start();
      storage.attach(Context.root()).close();

      recording.stop();
      recording.dump(file);
    }

    List<RecordedEvent> scopes =
        RecordingFile.readAllEvents(file).stream()
            .filter(event -> JfrProfileConverter.SCOPE_EVENT.equals(event.getEventType().getName()))
            .collect(Collectors.toList());

    assertEquals(1, scopes.size(), "enabled without being configured, e.g. by jcmd JFR.start");
    assertNull(scopes.get(0).getStackTrace());
  }

  @Test
  void parsesJfrPeriodSettings() {
    assertEquals(20_000_000L, JfrProfileConverter.parsePeriodNanos("20 ms"));
    assertEquals(1_000_000_000L, JfrProfileConverter.parsePeriodNanos("1 s"));

    assertEquals(500L, JfrProfileConverter.parsePeriodNanos("500 ns"));
    assertEquals(0L, JfrProfileConverter.parsePeriodNanos("everyChunk"));
    assertEquals(0L, JfrProfileConverter.parsePeriodNanos("20 fortnights"));
  }

  private static List<SampleData> samplesWithLink(int linkIndex) {
    return profile.getSamples().stream()
        .filter(sample -> sample.getLinkIndex() == linkIndex)
        .collect(Collectors.toList());
  }

  private static List<String> functionNames(SampleData sample) {
    ProfilesDictionaryData dictionary = profile.getProfileDictionaryData();

    return dictionary.getStackTable().get(sample.getStackIndex()).getLocationIndices().stream()
        .map(index -> dictionary.getLocationTable().get(index))
        .flatMap(location -> location.getLines().stream())
        .map(line -> dictionary.getFunctionTable().get(line.getFunctionIndex()))
        .map(function -> dictionary.getStringTable().get(function.getNameStringIndex()))
        .collect(Collectors.toList());
  }

  private static long toEpochNanos(Instant instant) {
    return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
  }

  private static void spinInsideSpan() {
    spin(Duration.ofMillis(800));
  }

  private static void spinOutsideSpan() {
    spin(Duration.ofMillis(800));
  }

  private static long sink;

  // pure java arithmetic: execution samples only capture threads running java code
  private static void spin(Duration duration) {
    long deadline = System.nanoTime() + duration.toNanos();
    long value = 1;
    while (System.nanoTime() < deadline) {
      for (int i = 0; i < 100_000; i++) {
        value = value * 6364136223846793005L + 1442695040888963407L;
      }
    }
    sink += value;
  }
}
