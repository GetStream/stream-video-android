/*
 * Copyright (c) 2014-2024 Stream.io Inc. All rights reserved.
 *
 * Licensed under the Stream License;
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://github.com/GetStream/stream-video-android/blob/main/LICENSE
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import io.getstream.video.android.Configuration
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("io.getstream.video.android.library")
    id("io.getstream.video.generateServices")
    id(libs.plugins.kotlin.serialization.get().pluginId)
    id(libs.plugins.kotlin.parcelize.get().pluginId)
    id(libs.plugins.wire.get().pluginId)
    id(libs.plugins.ksp.get().pluginId)
}

wire {
    kotlin {
        rpcRole = "none"
    }

    protoPath {
        srcDir("src/main/proto")
    }
}

generateRPCServices {}

// Robolectric loads a large android-all-instrumented jar into the forked test worker, which
// defaults to a 512 MB heap. The whole suite shares one worker, so as it grew that load started
// failing with OutOfMemoryError in whichever Robolectric class happened to run first.
tasks.withType<Test>().configureEach {
    maxHeapSize = "4g"
}

apiValidation {
    /**
     * Classes (fully qualified) that are excluded from public API dumps even if they
     * contain public API.
     */
    ignoredClasses.add("io.getstream.video.android.core.BuildConfig")

    /**
     * Set of annotations that exclude API from being public.
     * Typically, it is all kinds of `@InternalApi` annotations that mark
     * effectively private API that cannot be actually private for technical reasons.
     */
    nonPublicMarkers.add("io.getstream.video.android.core.internal.InternalStreamVideoApi")
}

android {
    namespace = "io.getstream.video.android.core"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-proguard-rules.pro")

        val versionParts =
            version.toString()
                .takeWhile { it.isDigit() || it == '.' }
                .split(".")
                .mapNotNull(String::toIntOrNull)
                .also { require(it.size == 3) { "Unexpected version format: $version" } }
        buildConfigField("String", "STREAM_VIDEO_VERSION", "\"$version\"")
        buildConfigField("Integer", "STREAM_VIDEO_VERSION_MAJOR", "${versionParts[0]}")
        buildConfigField("Integer", "STREAM_VIDEO_VERSION_MINOR", "${versionParts[1]}")
        buildConfigField("Integer", "STREAM_VIDEO_VERSION_PATCH", "${versionParts[2]}")
        buildConfigField(
            "String",
            "STREAM_WEBRTC_VERSION",
            "\"${Configuration.streamWebRtcVersionName}\"",
        )
        buildConfigField("boolean", "STREAM_AUDIO_ONLY", "false")
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true

            all {
                // Robolectric builds a full Android sandbox per SDK level named in @Config, and
                // this module's suite spans six of them in one JVM — nothing sets forkEvery here,
                // so they accumulate. On CI that runs out of heap while loading an android-all
                // jar, and which class reports it depends on execution order, which is why the
                // telecom and notification tests kept getting blamed. The Xmx in
                // gradle.properties is the daemon's, not the test JVM's, so it never applied.
                it.maxHeapSize = "2g"
            }
        }

        managedDevices {
            devices {
                maybeCreate<com.android.build.api.dsl.ManagedVirtualDevice>("pixel2api31").apply {
                    device = "Pixel 2"
                    apiLevel = 31
                    systemImageSource = "aosp"
                }
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "DEBUG_TOOLS_ENABLED", "true")
        }
        release {
            buildConfigField("boolean", "DEBUG_TOOLS_ENABLED", "false")
        }
    }

    val envProps: File = rootProject.file(".env.properties")
    if (envProps.exists()) {
        val properties = Properties()
        properties.load(FileInputStream(envProps))
        buildTypes.forEach { buildType ->
            properties
                .filterKeys { "$it".startsWith("CORE") }
                .forEach {
                    buildType.buildConfigField("String", "${it.key}", "\"${it.value}\"")
                }
        }
    }

    resourcePrefix = "stream_video_"

    sourceSets.getByName("main") {
        kotlin.srcDir("${project.buildDir}/generated/source/services")
    }

    packaging {
        exclude("META-INF/LICENSE.md")
        exclude("META-INF/LICENSE-notice.md")
    }
}

baselineProfile {
    baselineProfileOutputDir = "."
    filter {
        include("io.getstream.video.android.core.**")
        include("io.getstream.video.android.datastore.**")
        include("io.getstream.video.android.model.**")
        include("io.getstream.android.video.generated.**")
        include("org.webrtc.**")
    }
}

// Core and core-audioonly ship the same classes, so a classpath can hold only one of them.
val coreCapability = "io.getstream:stream-video-android-core-capability:$version"
val ownCapability = "$group:$name:$version"
configurations.matching {
    (it.name.startsWith("release") || it.name.startsWith("debug")) &&
        (it.name.endsWith("Elements") || it.name.endsWith("Publication"))
}.configureEach {
    outgoing.capability(ownCapability)
    outgoing.capability(coreCapability)
}

dependencies {
    // webrtc
    api(libs.stream.webrtc)

    implementation(libs.audioswitch)

    // video filter dependencies
    implementation(libs.libyuv)

    // androidx
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.process)

    // coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    // serialization
    implementation(libs.kotlinx.serialization.protobuf)
    implementation(libs.kotlinx.serialization.json)

    // API & Protobuf
    api(libs.wire.runtime)
    implementation(libs.retrofit)
    implementation(libs.retrofit.moshi)
    implementation(libs.retrofit.scalars)
    implementation(libs.retrofit.wire.converter)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)

    implementation(libs.ituDate)

    implementation(libs.moshi)
    implementation(libs.moshi.adapters)
    ksp(libs.moshi.kotlin.codegen)

    api(libs.threentenabp2)

    // stable marker annotations
    compileOnly(libs.compose.stable.marker)

    // Stream
    api(libs.stream.result)
    api(libs.stream.result.call)
    api(libs.stream.log)
    implementation(libs.stream.push)
    implementation(libs.stream.push.delegate)
    api(libs.stream.push.permissions)

    // jetpack telecom
    implementation(libs.androidx.telecom)

    // datastore
    api(libs.androidx.datastore)
    api(libs.androidx.datastore.core)

    // crypto
    implementation(libs.tink)

    implementation(libs.androidx.media.media)

    // unit tests
    testImplementation(libs.stream.result)
    testImplementation(libs.stream.result.call)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.mockk)

    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.debug)
    testImplementation(libs.kotlinx.serialization.converter)
    testImplementation(libs.retrofit)
    testImplementation(libs.retrofit.moshi)
    testImplementation(libs.retrofit.scalars)
    testImplementation(libs.retrofit.wire.converter)

    // instrument tests
    androidTestImplementation(libs.stream.log)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.truth)
    androidTestImplementation(libs.mockk)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.kotlin.test.junit)
    androidTestImplementation(libs.turbine)
}

afterEvaluate {
    tasks.named("testDebugUnitTest") {
        dependsOn("isolatedTest")
    }
}

tasks.register<Test>("isolatedTest") {

    description = "Runs Tests in an isolation"
    group = "verification"

    // Only this class
    include(
        "**/StreamVideoBuilderTest.class",
        "**/ClientAndAuthTest.class",
    )

    // Force new JVM
    forkEvery = 1

    // Reuse Android's debug unit test configuration
    val androidTestTask = tasks.named<Test>("testDebugUnitTest").get()

    testClassesDirs = androidTestTask.testClassesDirs
    classpath = androidTestTask.classpath
}
