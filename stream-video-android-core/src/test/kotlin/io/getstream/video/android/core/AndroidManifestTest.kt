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

package io.getstream.video.android.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the library manifest so camera hardware stays optional.
 *
 * Library manifests are merged into the host app, and `required="true"` (the default) on a
 * `<uses-feature>` makes Google Play hide the app from devices without that hardware, which
 * breaks audio-only and livestream-viewer apps.
 */
class AndroidManifestTest {

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private const val CAMERA = "android.hardware.camera"
        private const val CAMERA_AUTOFOCUS = "android.hardware.camera.autofocus"
    }

    @Test
    fun `camera hardware features are declared as optional`() {
        val requiredByFeature = usesFeatureRequiredFlags()

        assertThat(requiredByFeature[CAMERA]).isEqualTo("false")
        assertThat(requiredByFeature[CAMERA_AUTOFOCUS]).isEqualTo("false")
    }

    private fun usesFeatureRequiredFlags(): Map<String, String?> {
        val manifest = File("src/main/AndroidManifest.xml")
        val document =
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(manifest)
        val features = document.getElementsByTagName("uses-feature")
        return (0 until features.length)
            .map { features.item(it) as Element }
            .filter { it.hasAttributeNS(ANDROID_NS, "name") }
            .associate {
                it.getAttributeNS(ANDROID_NS, "name") to
                    it.getAttributeNS(ANDROID_NS, "required").ifEmpty { null }
            }
    }
}
