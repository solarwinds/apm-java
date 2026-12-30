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

plugins {
  id("solarwinds.java-conventions")
}

dependencies {
  compileOnly(project(":libs:config"))
  compileOnly(project(":libs:logging"))
  compileOnly(project(":libs:shared"))

  compileOnly("io.opentelemetry:opentelemetry-api")
  compileOnly("io.opentelemetry:opentelemetry-sdk")
  compileOnly("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure")

  compileOnly("io.opentelemetry:opentelemetry-exporter-otlp")
  compileOnly("io.opentelemetry:opentelemetry-exporter-common")

  // the agent already bundles the sdk and otlp exporter internals these depend on
  implementation("io.opentelemetry:opentelemetry-sdk-profiles") { isTransitive = false }
  implementation("io.opentelemetry:opentelemetry-exporter-otlp-profiles") { isTransitive = false }

  testImplementation(project(":libs:config"))
  testImplementation(project(":libs:logging"))
  testImplementation(project(":libs:shared"))

  testImplementation("io.opentelemetry:opentelemetry-sdk")
  testImplementation("io.opentelemetry:opentelemetry-exporter-otlp")
  testImplementation("io.opentelemetry:opentelemetry-exporter-common")
  // okhttp 5 only resolves its jvm variant through gradle module metadata, which this build skips
  testRuntimeOnly("com.squareup.okhttp3:okhttp-jvm:5.5.1")
}

swoJava {
  maxJavaVersionSupported.set(JavaVersion.VERSION_11)
}

tasks.withType<JavaCompile>().configureEach {
  with(options) {
    release.set(null as Int?)
    compilerArgs.add("-Xlint:-options")
  }
  sourceCompatibility = "1.8"
  targetCompatibility = "1.8"
}
