/*
 * Copyright (c) 2014-2026 Stream.io Inc. All rights reserved.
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

// Builds stream-video-android-core's sources against the audio-only WebRTC.
// The two artifacts share packages and classes; only the WebRTC dependency
// and BuildConfig.STREAM_AUDIO_ONLY differ.

plugins {
    id("io.getstream.video.android.library")
    id("io.getstream.video.generateServices")
    id(libs.plugins.kotlin.serialization.get().pluginId)
    id(libs.plugins.kotlin.parcelize.get().pluginId)
    id(libs.plugins.wire.get().pluginId)
    id(libs.plugins.ksp.get().pluginId)
}

val coreMain = rootProject.file("stream-video-android-core/src/main")

wire {
    kotlin {
        rpcRole = "none"
    }

    sourcePath {
        srcDir(coreMain.resolve("proto").path)
    }

    protoPath {
        srcDir(coreMain.resolve("proto").path)
    }
}

generateRPCServices {}

apiValidation {
    // Same sources as stream-video-android-core, whose dump covers this API.
    validationDisabled = true
}

android {
    namespace = "io.getstream.video.android.core"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles(
            rootProject.file("stream-video-android-core/consumer-proguard-rules.pro"),
        )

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
        buildConfigField("boolean", "STREAM_AUDIO_ONLY", "true")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "DEBUG_TOOLS_ENABLED", "true")
        }
        release {
            buildConfigField("boolean", "DEBUG_TOOLS_ENABLED", "false")
        }
    }

    resourcePrefix = "stream_video_"

    sourceSets.getByName("main") {
        manifest.srcFile(coreMain.resolve("AndroidManifest.xml"))
        kotlin.srcDir(coreMain.resolve("kotlin"))
        kotlin.srcDir("${project.buildDir}/generated/source/services")
        res.srcDir(coreMain.resolve("res"))
    }

    packaging {
        exclude("META-INF/LICENSE.md")
        exclude("META-INF/LICENSE-notice.md")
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

// Same as stream-video-android-core, except the WebRTC artifact.
dependencies {
    // webrtc
    api(libs.stream.webrtc.audioonly)

    implementation(libs.audioswitch)

    // video filter dependencies
    implementation(libs.libyuv)

    // androidx
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.process)

    // coroutines
    implementation(libs.kotlinx.coroutines.core)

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
}
