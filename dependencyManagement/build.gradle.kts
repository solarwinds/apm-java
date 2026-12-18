plugins {
  `java-platform`
}

val otelAgentVersion = "2.34.0"
val otelSdkVersion = "1.68.0"

val mockitoVersion = "5.2.0"
val byteBuddyVersion = "1.18.17"

val opentelemetryJavaagentAlpha = "$otelAgentVersion-alpha"
val opentelemetryAlpha = "$otelSdkVersion-alpha"
val opentelemetrySemconv = "1.44.0"
val opentelemetrySemconvAlpha = "$opentelemetrySemconv-alpha"

val autoservice = "1.1.1"
val otelJavaContribVersion = "1.63.0-alpha"
val junit5 = "5.9.2"

rootProject.extra["otelAgentVersion"] = otelAgentVersion
rootProject.extra["otelSdkVersion"] = otelSdkVersion

javaPlatform {
  allowDependencies()
}

dependencies {
  api(platform("io.netty:netty-bom:4.2.21.Final"))
  api(platform("com.google.protobuf:protobuf-bom:4.36.2"))

  constraints {
    api("org.mockito:mockito-core:$mockitoVersion")
    api("org.mockito:mockito-junit-jupiter:$mockitoVersion")
    api("org.mockito:mockito-inline:$mockitoVersion")

    api("javax.annotation:javax.annotation-api:1.3.2")
    api("org.junit.jupiter:junit-jupiter-api:$junit5")
    api("org.junit.jupiter:junit-jupiter-engine:$junit5")

    api("io.opentelemetry:opentelemetry-api:$otelSdkVersion")
    api("io.opentelemetry.javaagent:opentelemetry-javaagent:$otelAgentVersion")
    api("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure:$otelSdkVersion")

    api("io.opentelemetry.instrumentation:opentelemetry-instrumentation-api:$otelAgentVersion")
    api("io.opentelemetry.javaagent:opentelemetry-javaagent-tooling:$opentelemetryJavaagentAlpha")
    api("io.opentelemetry.javaagent:opentelemetry-javaagent-extension-api:$opentelemetryJavaagentAlpha")

    api("io.opentelemetry.instrumentation:opentelemetry-instrumentation-api-incubator:$opentelemetryJavaagentAlpha")
    api("io.opentelemetry.javaagent:opentelemetry-agent-for-testing:$opentelemetryJavaagentAlpha")
    api("io.opentelemetry.javaagent:opentelemetry-javaagent-bootstrap:$opentelemetryJavaagentAlpha")

    api("io.opentelemetry.javaagent:opentelemetry-testing-common:$opentelemetryJavaagentAlpha")
    api("io.opentelemetry.instrumentation:opentelemetry-instrumentation-annotations-support:$opentelemetryJavaagentAlpha")
    api("io.opentelemetry:opentelemetry-sdk-testing:$otelSdkVersion")

    api("io.opentelemetry:opentelemetry-sdk:$otelSdkVersion")
    api("io.opentelemetry.semconv:opentelemetry-semconv:$opentelemetrySemconv")
    api("org.junit-pioneer:junit-pioneer:2.3.0")

    api("net.bytebuddy:byte-buddy:${byteBuddyVersion}")
    api("com.google.auto.service:auto-service:$autoservice")

    api("org.json:json:20260814")
    api("com.google.code.gson:gson:2.15.0")
    api("com.github.ben-manes.caffeine:caffeine:2.9.3")

    api("io.opentelemetry.contrib:opentelemetry-span-stacktrace:$otelJavaContribVersion")
    api("io.opentelemetry.contrib:opentelemetry-cel-sampler:$otelJavaContribVersion")
    api("io.opentelemetry.semconv:opentelemetry-semconv-incubating:$opentelemetrySemconvAlpha")

    api("io.opentelemetry:opentelemetry-api-incubator:$opentelemetryAlpha")
    api("io.opentelemetry:opentelemetry-exporter-otlp:$otelSdkVersion")
    api("io.opentelemetry:opentelemetry-exporter-common:$otelSdkVersion")
    api("io.opentelemetry:opentelemetry-sdk-extension-declarative-config:$opentelemetryAlpha")
    api("io.opentelemetry:opentelemetry-sdk-profiles:$opentelemetryAlpha")
    api("io.opentelemetry:opentelemetry-exporter-otlp-profiles:$opentelemetryAlpha")

    api("org.junit.jupiter:junit-jupiter-params:$junit5")
    api("dev.cel:cel:0.15.0")
    api("com.google.guava:guava:33.8.0-jre")
  }
}