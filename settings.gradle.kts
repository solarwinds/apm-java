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

pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "solarwinds-apm-java"

include("agent")
include("solarwinds-otel-sdk")
include("bootstrap")
include("custom")
include("libs:lambda")
include("libs:shared")
include("agent-lambda")
include("instrumentation")
include("instrumentation:jdbc:javaagent")
include("instrumentation:spring-webmvc:spring-webmvc-3.1:javaagent")
include("instrumentation:spring-webmvc:spring-webmvc-6:javaagent")
include("instrumentation:hibernate:hibernate-shared")
include("instrumentation:hibernate:hibernate-6.0:javaagent")
include("instrumentation:hibernate:hibernate-4.0:javaagent")
include("instrumentation:instrumentation-shared")
include("testing")
include("testing:agent-for-testing")
include("testing:agent-test-extension")
include("dependencyManagement")
include("libs:core")
include("libs:config")
include("libs:logging")
include("libs:sampling")
include("libs:profiling")
include("testing:feature-tests")
include("benchmarks")

