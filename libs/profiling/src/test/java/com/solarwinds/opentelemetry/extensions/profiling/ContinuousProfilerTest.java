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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextStorage;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.profiles.ProfileExporter;
import io.opentelemetry.sdk.resources.Resource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadFactory;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContinuousProfilerTest {
  private static final Resource RESOURCE =
      Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "profiled-service"));

  private final List<Request> requests = new CopyOnWriteArrayList<>();

  private volatile int responseStatus = 200;

  private HttpServer server;

  @TempDir Path tempDir;

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.add(
              new Request(
                  exchange.getRequestURI().getPath(),
                  exchange.getRequestHeaders().getFirst("Authorization"),
                  exchange.getRequestHeaders().getFirst("Content-Type"),
                  readAll(exchange.getRequestBody())));
          exchange.sendResponseHeaders(responseStatus, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void tearDown() {
    ContinuousProfiler.shutdown();
    server.stop(0);
  }

  @Test
  void exportsContinuousProfilesWithTheConfiguredExporterSettings() {
    Map<String, String> properties = otelProperties();
    properties.put(ContinuousProfiler.ENABLED_KEY, "true");

    properties.put(ContinuousProfiler.EXPORT_INTERVAL_KEY, "1s");
    DefaultConfigProperties config = DefaultConfigProperties.createFromMap(properties);
    ContinuousProfiler.start(RESOURCE, config, config);

    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (requests.isEmpty() && System.nanoTime() < deadline) {
      spinForProfiler(Duration.ofMillis(200));
    }

    ContinuousProfiler.shutdown();
    assertFalse(requests.isEmpty(), "profiles were exported");
    Request request = requests.get(0);

    assertEquals("/v1development/profiles", request.path);
    assertEquals("Bearer token", request.authorization);
    assertEquals("application/x-protobuf", request.contentType);

    String payloads = payloads();
    assertTrue(payloads.contains("profiled-service"), "resource is exported");
    assertTrue(payloads.contains("spinForProfiler"), "sampled function is exported");
  }

  @Test
  void createsTheConfiguredDirectory() {
    Path directory = tempDir.resolve("created/by/agent");
    Map<String, String> properties = otelProperties();
    properties.put(ContinuousProfiler.JFR_DIRECTORY_KEY, directory.toString());

    DefaultConfigProperties config = DefaultConfigProperties.createFromMap(properties);
    assertFalse(Files.isDirectory(directory));
    ContinuousProfiler.start(RESOURCE, config, config);

    assertTrue(Files.isDirectory(directory));
  }

  @Test
  void exportsAndDeletesJfrFilesOnceComplete() throws Exception {
    Path directory = tempDir.resolve("jfr");
    JfrDirectoryExporter directoryExporter = directoryExporter(directory);
    Path file = directory.resolve("dump.jfr");

    recordProfile(file);
    directoryExporter.poll();
    assertTrue(requests.isEmpty(), "a file is exported once its size is stable");

    directoryExporter.poll();
    assertFalse(requests.isEmpty(), "profiles were exported");
    assertFalse(Files.exists(file), "exported file is deleted");

    String payloads = payloads();
    assertTrue(payloads.contains("spinForProfiler"), "sampled function is exported");
    assertTrue(payloads.contains("profiled-service"), "resource is exported");
  }

  @Test
  void retriesFailedExportsThenGivesUp() throws Exception {
    responseStatus = 400;
    Path directory = tempDir.resolve("jfr");
    JfrDirectoryExporter directoryExporter = directoryExporter(directory);

    recordProfile(directory.resolve("dump.jfr"));
    directoryExporter.poll();
    directoryExporter.poll();

    assertEquals(1, requests.size(), "first attempt");
    assertEquals(1, fileCount(processing(directory)), "kept for a retry");
    directoryExporter.poll();

    directoryExporter.poll();
    assertEquals(JfrDirectoryExporter.MAX_EXPORT_ATTEMPTS, requests.size());
    assertEquals(0, fileCount(processing(directory)));

    assertEquals(1, failedFiles(directory).size(), "given up after the last attempt");
    directoryExporter.poll();
    assertEquals(JfrDirectoryExporter.MAX_EXPORT_ATTEMPTS, requests.size(), "not retried again");
  }

  @Test
  void renamesUnreadableFiles() throws Exception {
    Path directory = tempDir.resolve("jfr");
    JfrDirectoryExporter directoryExporter = directoryExporter(directory);
    Path file =
        Files.write(
            directory.resolve("broken.jfr"), "not a recording".getBytes(StandardCharsets.UTF_8));

    directoryExporter.poll();
    directoryExporter.poll();
    assertTrue(requests.isEmpty());

    assertFalse(Files.exists(file));
    List<Path> failed = failedFiles(directory);
    assertEquals(1, failed.size());

    assertTrue(failed.get(0).getFileName().toString().contains("broken.jfr."));
    // a second file with the same name fails too, without colliding with the first
    Files.write(file, "not a recording".getBytes(StandardCharsets.UTF_8));

    directoryExporter.poll();
    directoryExporter.poll();
    assertEquals(2, failedFiles(directory).size());
  }

  @Test
  void rejectsFilesOverTheSizeLimitWithoutParsingThem() throws Exception {
    Path directory = tempDir.resolve("jfr");
    JfrDirectoryExporter directoryExporter = directoryExporter(directory, 10);
    recordProfile(directory.resolve("big.jfr"));

    directoryExporter.poll();
    directoryExporter.poll();

    assertTrue(requests.isEmpty());
    assertEquals(1, failedFiles(directory).size());
  }

  @Test
  void neverFollowsSymbolicLinks() throws Exception {
    Path target = Files.createDirectories(tempDir.resolve("outside")).resolve("secret.jfr");
    recordProfile(target);
    Path directory = tempDir.resolve("jfr");

    JfrDirectoryExporter directoryExporter = directoryExporter(directory);
    Path link = Files.createSymbolicLink(directory.resolve("link.jfr"), target);
    directoryExporter.poll();

    directoryExporter.poll();

    assertTrue(requests.isEmpty(), "the link target is not exported");
    assertTrue(Files.exists(target), "the link target is not touched");
    assertTrue(Files.isSymbolicLink(link));
  }

  @Test
  void keepsExportingPastFilesItCannotHandle() throws Exception {
    Path directory = tempDir.resolve("jfr");
    JfrDirectoryExporter directoryExporter = directoryExporter(directory);
    Files.createDirectories(directory.resolve("a-directory.jfr"));

    Path file = directory.resolve("z-dump.jfr");
    recordProfile(file);
    directoryExporter.poll();

    directoryExporter.poll();
    assertFalse(requests.isEmpty());
    assertFalse(Files.exists(file));
  }

  @Test
  void createsTheDirectoryOwnerOnly() throws Exception {
    assumeTrue(isPosix());
    Path directory = tempDir.resolve("new/jfr");
    directoryExporter(directory);

    assertEquals(
        PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
    assertEquals(
        PosixFilePermissions.fromString("rwx------"),
        Files.getPosixFilePermissions(processing(directory)));
  }

  @Test
  void refusesExistingPaths() throws Exception {
    Path privateDirectory = Files.createDirectories(tempDir.resolve("existing"));
    Path file = Files.write(tempDir.resolve("file"), new byte[] {1});
    Path link = Files.createSymbolicLink(tempDir.resolve("link"), tempDir.resolve("missing"));

    for (Path existing : new Path[] {privateDirectory, file, link}) {
      IOException error = assertThrows(IOException.class, () -> directoryExporter(existing));
      assertTrue(error.getMessage().contains("must not exist"), error.getMessage());
    }

    assertFalse(Files.exists(privateDirectory.resolve(JfrDirectoryExporter.PROCESSING_DIRECTORY)));
    assertFalse(Files.exists(tempDir.resolve("missing")), "the link is not followed");
  }

  @Test
  void deletesTheDirectoryWithItsContentAtShutdown() throws Exception {
    responseStatus = 400;
    Path target = Files.createDirectories(tempDir.resolve("outside")).resolve("kept.jfr");
    Files.write(target, new byte[] {1});
    Path directory = tempDir.resolve("jfr");

    JfrDirectoryExporter directoryExporter = directoryExporter(directory);
    recordProfile(directory.resolve("claimed.jfr"));
    Files.write(directory.resolve("broken.jfr"), new byte[] {1});

    directoryExporter.poll();
    directoryExporter.poll();
    recordProfile(directory.resolve("pending.jfr"));

    Files.createSymbolicLink(directory.resolve("link.jfr"), target);
    assertEquals(1, fileCount(processing(directory)), "a claimed file awaiting a retry");
    assertEquals(1, failedFiles(directory).size());

    directoryExporter.shutdown();

    assertFalse(Files.exists(directory, LinkOption.NOFOLLOW_LINKS), "deleted with its content");
    assertTrue(Files.exists(target), "links are deleted, not followed");
    directoryExporter(directory).shutdown();
  }

  @Test
  void refusesTheDirectoryOnNextStartWhenItCouldNotBeDeleted() throws Exception {
    assumeTrue(isPosix());
    Path directory = tempDir.resolve("jfr");
    JfrDirectoryExporter directoryExporter = directoryExporter(directory);
    recordProfile(directory.resolve("pending.jfr"));

    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
    try {
      directoryExporter.shutdown();

      assertTrue(Files.exists(directory.resolve("pending.jfr")));
      IOException error = assertThrows(IOException.class, () -> directoryExporter(directory));
      assertTrue(error.getMessage().contains("must not exist"));

    } finally {
      Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void neverRemovesRefusedDirectories() throws Exception {
    Path existing = Files.createDirectories(tempDir.resolve("existing"));
    JfrDirectoryExporter directoryExporter =
        new JfrDirectoryExporter(
            existing,
            OtlpProfileExporter.from(DefaultConfigProperties.createFromMap(otelProperties())),
            RESOURCE,
            Duration.ofSeconds(60),
            Duration.ofSeconds(5),
            1024);

    assertThrows(IOException.class, directoryExporter::prepare);
    directoryExporter.shutdown();
    assertTrue(Files.isDirectory(existing));
  }

  @Test
  void keepsContinuousProfilingWhenTheDirectoryIsRefused() throws Exception {
    Path directory = Files.createDirectories(tempDir.resolve("existing"));
    Map<String, String> properties = otelProperties();
    properties.put(ContinuousProfiler.ENABLED_KEY, "true");

    properties.put(ContinuousProfiler.EXPORT_INTERVAL_KEY, "1s");
    properties.put(ContinuousProfiler.JFR_DIRECTORY_KEY, directory.toString());
    DefaultConfigProperties config = DefaultConfigProperties.createFromMap(properties);

    ContinuousProfiler.start(RESOURCE, config, config);
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (requests.isEmpty() && System.nanoTime() < deadline) {
      spinForProfiler(Duration.ofMillis(200));
    }

    assertFalse(requests.isEmpty(), "continuous profiles are still exported");
    assertFalse(Files.exists(processing(directory)), "nothing is created in a refused directory");
    ContinuousProfiler.shutdown();

    assertTrue(Files.isDirectory(directory), "a refused directory is not removed");
  }

  private static long fileCount(Path directory) throws IOException {
    try (Stream<Path> files = Files.list(directory)) {
      return files.count();
    }
  }

  private boolean isPosix() {
    return tempDir.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  @Test
  void spanTrackingFollowsTheAgentRecordingUnlessSetExplicitly() {
    assertFalse(spanTracking(null, null), "off by default");
    assertTrue(spanTracking("true", null), "on with the agent recording");
    assertFalse(spanTracking("false", null), "off with the agent recording off");

    assertTrue(spanTracking("false", "true"), "explicitly on");
    assertTrue(spanTracking(null, "true"), "explicitly on");
    assertFalse(spanTracking("true", "false"), "explicitly off, even with the agent recording");
  }

  private static boolean spanTracking(String enabled, String spanTracking) {
    Map<String, String> properties = new HashMap<>();
    if (enabled != null) {
      properties.put(ContinuousProfiler.ENABLED_KEY, enabled);
    }

    if (spanTracking != null) {
      properties.put(ContinuousProfiler.SPAN_TRACKING_KEY, spanTracking);
    }

    return ContinuousProfiler.isSpanTrackingEnabled(
        DefaultConfigProperties.createFromMap(properties));
  }

  /**
   * The agent calls this class on Java 8, where jdk.jfr may not exist. Loading it must not load any
   * jdk.jfr class before the Java version is checked.
   */
  @Test
  void neverLoadsJfrOnJava8() throws Exception {
    Map<String, String> properties = new HashMap<>();
    properties.put("java.version", "1.8.0_442");
    properties.put(ContinuousProfiler.ENABLED_KEY, "true");

    properties.put(ContinuousProfiler.SPAN_TRACKING_KEY, "true");
    properties.put(ContinuousProfiler.JFR_DIRECTORY_KEY, tempDir.resolve("java8").toString());
    Map<String, String> previous = new HashMap<>();

    properties.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
    List<String> jfrLoads = new CopyOnWriteArrayList<>();
    try (WithoutJfrClassLoader loader = new WithoutJfrClassLoader(jfrLoads)) {
      Class<?> profiler = loader.loadClass(ContinuousProfiler.class.getName());

      profiler.getMethod("installContextStorageWrapper").invoke(null);
      profiler
          .getMethod("start", Resource.class, ConfigProperties.class)
          .invoke(null, RESOURCE, null);

      profiler.getMethod("shutdown").invoke(null);

      assertEquals(Collections.emptyList(), jfrLoads);
      assertFalse(Files.exists(tempDir.resolve("java8")), "nothing is started");
      assertThrows(
          NoClassDefFoundError.class,
          () -> loader.loadClass(ContinuousProfiler.ScopeEvent.class.getName()),
          "the loader does hide jdk.jfr");

    } finally {
      previous.forEach(
          (key, value) -> {
            if (value == null) {
              System.clearProperty(key);
            } else {
              System.setProperty(key, value);
            }
          });
    }
  }

  /** Defines this module's classes itself, and fails to load any jdk.jfr class. */
  private static final class WithoutJfrClassLoader extends URLClassLoader {
    private static final String PACKAGE = ContinuousProfiler.class.getPackage().getName() + ".";
    private final List<String> jfrLoads;

    WithoutJfrClassLoader(List<String> jfrLoads) {
      super(
          new URL[] {ContinuousProfiler.class.getProtectionDomain().getCodeSource().getLocation()},
          ContinuousProfilerTest.class.getClassLoader());
      this.jfrLoads = jfrLoads;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (name.startsWith("jdk.jfr.")) {
        jfrLoads.add(name);
        throw new ClassNotFoundException(name);
      }

      if (!name.startsWith(PACKAGE)) {
        return super.loadClass(name, resolve);
      }

      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        return loaded != null ? loaded : findClass(name);
      }
    }
  }

  @Test
  void namesThreadsLikeTheAgentsOtherThreads() {
    ThreadFactory threads = ContinuousProfiler.daemonThreads("continuous-profiler");
    Thread first = threads.newThread(() -> {});

    Thread second = threads.newThread(() -> {});
    assertEquals("SolarwindsAPM-continuous-profiler-1", first.getName());
    assertEquals("SolarwindsAPM-continuous-profiler-2", second.getName());

    assertTrue(first.isDaemon());
    assertNull(first.getContextClassLoader());
  }

  @Test
  void detectsJava11OrLater() {
    assertFalse(ContinuousProfiler.isSupportedJavaVersion("1.8.0_442"));
    assertFalse(ContinuousProfiler.isSupportedJavaVersion("10.0.2"));
    assertFalse(ContinuousProfiler.isSupportedJavaVersion(null));

    assertTrue(ContinuousProfiler.isSupportedJavaVersion("11"));
    assertTrue(ContinuousProfiler.isSupportedJavaVersion("11.0.26"));
    assertTrue(ContinuousProfiler.isSupportedJavaVersion("21.0.8"));

    assertTrue(ContinuousProfiler.isSupportedJavaVersion("25.0.2"));
  }

  @Test
  void usesFallbackForValuesBelowMinimum() {
    Duration fallback = Duration.ofSeconds(60);
    assertEquals(
        fallback,
        ContinuousProfiler.atLeast("key", Duration.ofMillis(10), Duration.ofSeconds(1), fallback));

    assertEquals(
        Duration.ofSeconds(5),
        ContinuousProfiler.atLeast("key", Duration.ofSeconds(5), Duration.ofSeconds(1), fallback));
  }

  @Test
  void lagsExportsToCaptureScopesClosingAfterTheExport() {
    assertEquals(Duration.ofMillis(500), ProfilingSession.linkGracePeriod(Duration.ofSeconds(1)));
    assertEquals(Duration.ofSeconds(10), ProfilingSession.linkGracePeriod(Duration.ofSeconds(60)));
  }

  /** Like {@code jcmd <pid> JFR.start} with default settings, then {@code JFR.dump}. */
  @SuppressWarnings("Since15")
  private static void recordProfile(Path file) throws Exception {
    ContextStorage storage =
        new ContinuousProfiler.ScopeRecordingContextStorage(ContextStorage.defaultStorage());
    Context spanContext =
        Context.root()
            .with(
                Span.wrap(
                    SpanContext.create(
                        "0af7651916cd43dd8448eb211c80319c",
                        "b7ad6b7169203331",
                        TraceFlags.getSampled(),
                        TraceState.getDefault())));

    try (Recording recording = new Recording(Configuration.getConfiguration("default"))) {
      recording.start();
      Scope scope = storage.attach(spanContext);
      try {
        spinForProfiler(Duration.ofMillis(500));
      } finally {
        scope.close();
      }
      recording.dump(file);
    }
  }

  private JfrDirectoryExporter directoryExporter(Path directory) throws IOException {
    return directoryExporter(directory, 100L * 1024 * 1024);
  }

  private JfrDirectoryExporter directoryExporter(Path directory, long maxFileSize)
      throws IOException {
    ProfileExporter exporter =
        OtlpProfileExporter.from(DefaultConfigProperties.createFromMap(otelProperties()));

    JfrDirectoryExporter directoryExporter =
        new JfrDirectoryExporter(
            directory,
            exporter,
            RESOURCE,
            Duration.ofSeconds(60),
            Duration.ofSeconds(5),
            maxFileSize);

    directoryExporter.prepare();
    return directoryExporter;
  }

  private static List<Path> failedFiles(Path directory) throws IOException {
    try (Stream<Path> files = Files.list(directory)) {
      return files
          .filter(
              file -> file.getFileName().toString().endsWith(JfrDirectoryExporter.FAILED_SUFFIX))
          .collect(Collectors.toList());
    }
  }

  private static Path processing(Path directory) {
    return directory.resolve(JfrDirectoryExporter.PROCESSING_DIRECTORY);
  }

  private Map<String, String> otelProperties() {
    Map<String, String> properties = new HashMap<>();
    properties.put(
        "otel.exporter.otlp.endpoint", "http://localhost:" + server.getAddress().getPort());

    properties.put("otel.exporter.otlp.headers", "authorization=Bearer token");
    properties.put("otel.exporter.otlp.compression", "none");
    return properties;
  }

  private String payloads() {
    return requests.stream()
        .map(exported -> new String(exported.body, StandardCharsets.ISO_8859_1))
        .reduce("", String::concat);
  }

  // pure java arithmetic: execution samples only capture threads running java code
  private static long sink;

  private static void spinForProfiler(Duration duration) {
    long deadline = System.nanoTime() + duration.toNanos();
    long value = 1;

    while (System.nanoTime() < deadline) {
      for (int i = 0; i < 100_000; i++) {
        value = value * 6364136223846793005L + 1442695040888963407L;
      }
    }

    sink += value;
  }

  private static byte[] readAll(InputStream inputStream) throws IOException {
    ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int read;

    while ((read = inputStream.read(buffer)) != -1) {
      outputStream.write(buffer, 0, read);
    }

    return outputStream.toByteArray();
  }

  private static final class Request {
    final String path;

    final String authorization;

    final String contentType;

    final byte[] body;

    Request(String path, String authorization, String contentType, byte[] body) {
      this.path = path;
      this.authorization = authorization;
      this.contentType = contentType;
      this.body = body;
    }
  }
}
