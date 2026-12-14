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

plugins {
    id("io.getstream.video.android.library.compose")
}

android {
    namespace = "io.getstream.video.android.compose"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }
}

// Paparazzi renders and compresses every snapshot in the forked test worker, which defaults to a
// 512 MB heap. Raise it so recordPaparazziDebug / verifyPaparazziDebug do not run out of memory.
tasks.withType<Test>().configureEach {
    maxHeapSize = "4g"
}

baselineProfile {
    baselineProfileOutputDir = "."
    filter {
        include("io.getstream.video.android.compose.**")
    }
}

// Espresso (used by the Compose test rule) pulls in Hamcrest 1.3 library/integration jars, whose
// `Matchers` cannot run against the Hamcrest 2.x `AllOf` it also needs.
configurations.matching { it.name == "testImplementation" }.configureEach {
    exclude(group = "org.hamcrest", module = "hamcrest-library")
    exclude(group = "org.hamcrest", module = "hamcrest-integration")
}

dependencies {
    api(project(":stream-video-android-core"))
    api(project(":stream-video-android-ui-core"))
    api(libs.stream.android.core.ui)

    // androidx
    implementation(libs.stream.log)

    // compose
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.accompanist.permission)

    // image loading
    implementation(libs.landscapist.coil)
    implementation(libs.landscapist.animation)
    implementation(libs.landscapist.placeholder)

    // renderscript-toolkit
    implementation(libs.stream.renderscript)

    // telephoto
    implementation(libs.telephoto)

    // datetime (used by livestream countdown UI in production code)
    implementation(libs.kotlinx.datetime)

    // preview
    // Preview composables live in the debug source set so the preview-data utilities are never
    // referenced from the published (release) artifact. See issue #1448.
    debugImplementation(project(":stream-video-android-previewdata"))
    testImplementation(project(":stream-video-android-previewdata"))

    // unit tests
    // Hamcrest 2.x must precede the legacy 1.x copies bundled by Paparazzi's layoutlib.
    testImplementation(libs.hamcrest)
    testImplementation(libs.hamcrest.core)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.kotlin.test.junit)
}
