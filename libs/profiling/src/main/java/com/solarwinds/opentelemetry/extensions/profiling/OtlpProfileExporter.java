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

import static com.solarwinds.opentelemetry.extensions.SharedNames.SW_OTEL_PROXY_HOST_KEY;
import static com.solarwinds.opentelemetry.extensions.SharedNames.SW_OTEL_PROXY_PORT_KEY;

import com.solarwinds.joboe.logging.LoggerFactory;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.exporter.otlp.internal.HttpExporter;
import io.opentelemetry.exporter.otlp.internal.HttpExporterBuilder;
import io.opentelemetry.exporter.otlp.internal.OtlpUserAgent;
import io.opentelemetry.exporter.otlp.profiles.OtlpGrpcProfileExporter;
import io.opentelemetry.exporter.otlp.profiles.OtlpGrpcProfilesExporterBuilder;
import io.opentelemetry.exporter.otlp.profiles.ProfilesRequestMarshaler;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.ProxyOptions;
import io.opentelemetry.sdk.common.internal.StandardComponentId;
import io.opentelemetry.sdk.profiles.ProfileExporter;
import io.opentelemetry.sdk.profiles.data.ProfileData;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * OTLP profiles exporter configured from the same settings the SDK uses for traces, metrics and
 * logs: {@code otel.exporter.otlp.profiles.*} wins over {@code otel.exporter.otlp.*}. Exports over
 * gRPC or HTTP/protobuf depending on the configured protocol.
 */
final class OtlpProfileExporter implements ProfileExporter {
  static final String PROTOCOL_GRPC = "grpc";

  static final String PROTOCOL_HTTP_PROTOBUF = "http/protobuf";

  static final String HTTP_PATH = "v1development/profiles";

  static final String DEFAULT_GRPC_ENDPOINT = "http://localhost:4317";

  static final String DEFAULT_HTTP_ENDPOINT = "http://localhost:4318/" + HTTP_PATH;

  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

  private static final String GENERIC_PREFIX = "otel.exporter.otlp.";

  private static final String PROFILES_PREFIX = "otel.exporter.otlp.profiles.";

  private final ProfileExporter delegate;

  private OtlpProfileExporter(ProfileExporter delegate) {
    this.delegate = delegate;
  }

  /** Creates the exporter for the configured protocol. */
  public static OtlpProfileExporter from(ConfigProperties config) {
    Settings settings = Settings.from(config);
    LoggerFactory.getLogger().debug("Profile settings: " + settings);
    return PROTOCOL_GRPC.equals(settings.protocol) ? grpcFrom(settings) : httpFrom(settings);
  }

  @Override
  public CompletableResultCode export(@NonNull Collection<ProfileData> profiles) {
    return delegate.export(profiles);
  }

  @Override
  public CompletableResultCode flush() {
    return delegate.flush();
  }

  @Override
  public CompletableResultCode shutdown() {
    return delegate.shutdown();
  }

  public static OtlpProfileExporter grpcFrom(Settings settings) {
    OtlpGrpcProfilesExporterBuilder builder =
        OtlpGrpcProfileExporter.builder()
            .setEndpoint(settings.endpoint)
            .setTimeout(settings.timeout);

    settings.headers.forEach(builder::addHeader);
    builder.setCompression(settings.compression);

    if (settings.trustedCertificatesPath != null) {
      builder.setTrustedCertificates(readFile(settings.trustedCertificatesPath));
    }

    if (settings.clientKeyPath != null && settings.clientCertificatePath != null) {
      builder.setClientTls(
          readFile(settings.clientKeyPath), readFile(settings.clientCertificatePath));
    }

    return new OtlpProfileExporter(builder.build());
  }

  // opentelemetry-exporter-otlp-profiles only ships a grpc exporter, while the agent defaults to
  // http/protobuf for every other signal
  public static OtlpProfileExporter httpFrom(Settings settings) {
    // there is no http profiles exporter type yet; the type only names internal telemetry
    HttpExporterBuilder builder =
        new HttpExporterBuilder(
                StandardComponentId.ExporterType.OTLP_GRPC_PROFILES_EXPORTER, DEFAULT_HTTP_ENDPOINT)
            .setMeterProvider(MeterProvider::noop)
            .setEndpoint(settings.endpoint)
            .setTimeout(settings.timeout);

    OtlpUserAgent.addUserAgentHeader(builder::addConstantHeaders);
    settings.headers.forEach(builder::addConstantHeaders);
    builder.setCompression(settings.compression);

    if (settings.trustedCertificatesPath != null) {
      builder.setTrustManagerFromCerts(readFile(settings.trustedCertificatesPath));
    }

    if (settings.clientKeyPath != null && settings.clientCertificatePath != null) {
      builder.setKeyManagerFromCerts(
          readFile(settings.clientKeyPath), readFile(settings.clientCertificatePath));
    }

    if (settings.proxy != null) {
      builder.setProxyOptions(ProxyOptions.create(settings.proxy));
    }

    return new OtlpProfileExporter(new HttpProfileExporter(builder.build()));
  }

  /**
   * opentelemetry-exporter-otlp-profiles only ships a gRPC exporter; this adapts the generic OTLP
   * HTTP exporter to profiles.
   */
  private static final class HttpProfileExporter implements ProfileExporter {
    private final HttpExporter exporter;

    HttpProfileExporter(HttpExporter exporter) {
      this.exporter = exporter;
    }

    @Override
    public CompletableResultCode export(Collection<ProfileData> profiles) {
      return exporter.export(ProfilesRequestMarshaler.create(profiles), profiles.size());
    }

    @Override
    public CompletableResultCode flush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      return exporter.shutdown();
    }
  }

  private static byte[] readFile(String path) {
    try {
      return Files.readAllBytes(Paths.get(path));
    } catch (IOException e) {
      throw new UncheckedIOException("Unable to read " + path, e);
    }
  }

  static final class Settings {
    final String protocol;

    final String endpoint;

    final Map<String, String> headers = new LinkedHashMap<>();

    final String compression;

    final Duration timeout;

    @Nullable final String trustedCertificatesPath;

    @Nullable final String clientKeyPath;

    @Nullable final String clientCertificatePath;

    @Nullable final InetSocketAddress proxy;

    private Settings(ConfigProperties config) {
      protocol = resolveProtocol(config.getString(key(config, "protocol")));
      String signalEndpoint = config.getString(PROFILES_PREFIX + "endpoint");

      String genericEndpoint = config.getString(GENERIC_PREFIX + "endpoint");
      if (signalEndpoint != null) {
        endpoint = signalEndpoint;

      } else if (genericEndpoint != null) {
        endpoint = PROTOCOL_GRPC.equals(protocol) ? genericEndpoint : appendPath(genericEndpoint);

      } else {
        endpoint = PROTOCOL_GRPC.equals(protocol) ? DEFAULT_GRPC_ENDPOINT : DEFAULT_HTTP_ENDPOINT;
      }

      String headersKey =
          config.getMap(PROFILES_PREFIX + "headers").isEmpty()
              ? GENERIC_PREFIX + "headers"
              : PROFILES_PREFIX + "headers";
      config.getMap(headersKey).forEach((name, value) -> headers.put(name, urlDecode(value)));

      Duration configuredTimeout = config.getDuration(key(config, "timeout"));
      timeout = configuredTimeout != null ? configuredTimeout : DEFAULT_TIMEOUT;
      compression = config.getString(key(config, "compression"), "gzip");

      trustedCertificatesPath = config.getString(key(config, "certificate"));
      clientKeyPath = config.getString(key(config, "client.key"));
      clientCertificatePath = config.getString(key(config, "client.certificate"));

      String proxyHost = config.getString(SW_OTEL_PROXY_HOST_KEY);
      Integer proxyPort = config.getInt(SW_OTEL_PROXY_PORT_KEY);
      proxy =
          proxyHost != null && proxyPort != null
              ? new InetSocketAddress(proxyHost, proxyPort)
              : null;
    }

    static Settings from(ConfigProperties config) {
      return new Settings(config);
    }

    /** Header values are left out: they carry credentials such as the service key's token. */
    @Override
    public String toString() {
      return "Settings{protocol="
          + protocol
          + ", endpoint="
          + endpoint
          + ", headers="
          + headers.keySet()
          + ", compression="
          + compression
          + ", timeout="
          + timeout
          + ", trustedCertificatesPath="
          + trustedCertificatesPath
          + ", clientKeyPath="
          + clientKeyPath
          + ", clientCertificatePath="
          + clientCertificatePath
          + ", proxy="
          + proxy
          + "}";
    }

    private static String key(ConfigProperties config, String suffix) {
      return config.getString(PROFILES_PREFIX + suffix) != null
          ? PROFILES_PREFIX + suffix
          : GENERIC_PREFIX + suffix;
    }

    private static String resolveProtocol(@Nullable String configured) {
      if (configured == null || PROTOCOL_HTTP_PROTOBUF.equals(configured)) {
        return PROTOCOL_HTTP_PROTOBUF;
      }

      if (PROTOCOL_GRPC.equals(configured)) {
        return PROTOCOL_GRPC;
      }

      LoggerFactory.getLogger()
          .warn(
              String.format(
                  "OTLP protocol %s is not supported for profiles, using %s",
                  configured, PROTOCOL_HTTP_PROTOBUF));

      return PROTOCOL_HTTP_PROTOBUF;
    }

    private static String appendPath(String endpoint) {
      return endpoint.endsWith("/") ? endpoint + HTTP_PATH : endpoint + "/" + HTTP_PATH;
    }

    private static String urlDecode(String value) {
      try {
        return URLDecoder.decode(value, "UTF-8");
      } catch (UnsupportedEncodingException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
