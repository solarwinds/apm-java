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

import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OtlpProfileExporterTest {

  private static OtlpProfileExporter.Settings settings(String... keyValues) {
    return OtlpProfileExporter.Settings.from(config(keyValues));
  }

  @Test
  void defaultsToHttpProtobufOnLocalhost() {
    OtlpProfileExporter.Settings settings = settings();
    assertEquals("http/protobuf", settings.protocol);

    assertEquals("http://localhost:4318/v1development/profiles", settings.endpoint);
    assertEquals(Collections.emptyMap(), settings.headers);
    assertEquals(Duration.ofSeconds(10), settings.timeout);

    assertEquals("gzip", settings.compression);
    assertNull(settings.proxy);
  }

  @Test
  void appendsProfilesPathToGenericHttpEndpoint() {
    assertEquals(
        "https://otel.collector.na-01.cloud.solarwinds.com/v1development/profiles",
        settings("otel.exporter.otlp.endpoint", "https://otel.collector.na-01.cloud.solarwinds.com")
            .endpoint);

    assertEquals(
        "http://collector:4318/v1development/profiles",
        settings("otel.exporter.otlp.endpoint", "http://collector:4318/").endpoint);
  }

  @Test
  void usesGenericGrpcEndpointAsIs() {
    OtlpProfileExporter.Settings settings =
        settings(
            "otel.exporter.otlp.protocol", "grpc",
            "otel.exporter.otlp.endpoint", "http://collector:4317");

    assertEquals("grpc", settings.protocol);
    assertEquals("http://collector:4317", settings.endpoint);
  }

  @Test
  void defaultsGrpcEndpointToLocalhost() {
    assertEquals("http://localhost:4317", settings("otel.exporter.otlp.protocol", "grpc").endpoint);
  }

  @Test
  void profilesSettingsTakePrecedenceOverGenericSettings() {
    OtlpProfileExporter.Settings settings =
        settings(
            "otel.exporter.otlp.endpoint", "https://generic",
            "otel.exporter.otlp.profiles.endpoint", "http://profiles:4318/custom/path",
            "otel.exporter.otlp.protocol", "grpc",
            "otel.exporter.otlp.profiles.protocol", "http/protobuf",
            "otel.exporter.otlp.headers", "authorization=Bearer generic",
            "otel.exporter.otlp.profiles.headers", "authorization=Bearer profiles",
            "otel.exporter.otlp.compression", "gzip",
            "otel.exporter.otlp.profiles.compression", "none",
            "otel.exporter.otlp.timeout", "1s",
            "otel.exporter.otlp.profiles.timeout", "2s",
            "otel.exporter.otlp.certificate", "/generic.pem",
            "otel.exporter.otlp.profiles.certificate", "/profiles.pem");

    assertEquals("http/protobuf", settings.protocol);
    assertEquals("http://profiles:4318/custom/path", settings.endpoint);
    assertEquals(Collections.singletonMap("authorization", "Bearer profiles"), settings.headers);

    assertEquals("none", settings.compression);
    assertEquals(Duration.ofSeconds(2), settings.timeout);
    assertEquals("/profiles.pem", settings.trustedCertificatesPath);
  }

  @Test
  void fallsBackToGenericSettings() {
    OtlpProfileExporter.Settings settings =
        settings(
            "otel.exporter.otlp.headers", "authorization=Bearer%20token",
            "otel.exporter.otlp.compression", "gzip",
            "otel.exporter.otlp.timeout", "3000",
            "otel.exporter.otlp.client.key", "/key.pem",
            "otel.exporter.otlp.client.certificate", "/cert.pem");

    assertEquals(Collections.singletonMap("authorization", "Bearer token"), settings.headers);
    assertEquals("gzip", settings.compression);

    assertEquals(Duration.ofSeconds(3), settings.timeout);
    assertEquals("/key.pem", settings.clientKeyPath);
    assertEquals("/cert.pem", settings.clientCertificatePath);
  }

  @Test
  void fallsBackToHttpProtobufForUnsupportedProtocol() {
    OtlpProfileExporter.Settings settings =
        settings(
            "otel.exporter.otlp.protocol", "http/json",
            "otel.exporter.otlp.endpoint", "http://collector:4318");

    assertEquals("http/protobuf", settings.protocol);
    assertEquals("http://collector:4318/v1development/profiles", settings.endpoint);
  }

  @Test
  void usesSolarwindsProxySettings() {
    InetSocketAddress proxy =
        settings("sw.otel.exporter.proxy.host", "localhost", "sw.otel.exporter.proxy.port", "3128")
            .proxy;

    assertEquals("localhost", proxy.getHostString());
    assertEquals(3128, proxy.getPort());
  }

  @Test
  void ignoresIncompleteProxySettings() {
    assertNull(settings("sw.otel.exporter.proxy.host", "localhost").proxy);
  }

  @Test
  void describesSettingsWithoutHeaderValues() {
    String description =
        settings(
                "otel.exporter.otlp.endpoint", "https://collector:4318",
                "otel.exporter.otlp.headers", "authorization=Bearer secret-token",
                "otel.exporter.otlp.compression", "gzip")
            .toString();

    assertEquals(
        "Settings{protocol=http/protobuf, endpoint=https://collector:4318/v1development/profiles,"
            + " headers=[authorization], compression=gzip, timeout=PT10S,"
            + " trustedCertificatesPath=null, clientKeyPath=null, clientCertificatePath=null,"
            + " proxy=null}",
        description);
    assertFalse(description.contains("secret-token"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {OtlpProfileExporter.PROTOCOL_HTTP_PROTOBUF, OtlpProfileExporter.PROTOCOL_GRPC})
  void createsExporterForEachSupportedProtocol(String protocol) {
    try (OtlpProfileExporter exporter =
        OtlpProfileExporter.from(config("otel.exporter.otlp.protocol", protocol))) {
      assertTrue(exporter.flush().isSuccess(), protocol);
      assertTrue(exporter.shutdown().join(10, TimeUnit.SECONDS).isSuccess(), protocol);
    }
  }

  private static DefaultConfigProperties config(String... keyValues) {
    Map<String, String> properties = new HashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      properties.put(keyValues[i], keyValues[i + 1]);
    }
    return DefaultConfigProperties.createFromMap(properties);
  }
}
