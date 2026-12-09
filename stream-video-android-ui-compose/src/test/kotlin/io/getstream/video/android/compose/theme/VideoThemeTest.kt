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

package io.getstream.video.android.compose.theme

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
internal class VideoThemeTest {

    @Test
    fun `theme accessors fall back to defaults outside a VideoTheme`() {
        var colors: StreamColors? = null
        var dimens: StreamDimens? = null
        var typography: StreamTypography? = null
        var shapes: StreamShapes? = null
        var factory: VideoComponentFactory? = null
        var styleProviderRead = false
        var reactionMapperRead = false

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            colors = VideoTheme.colors
            dimens = VideoTheme.dimens
            typography = VideoTheme.typography
            shapes = VideoTheme.shapes
            factory = VideoTheme.componentFactory
            styleProviderRead = VideoTheme.styles != null
            reactionMapperRead = VideoTheme.reactionMapper != null
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(colors).isNotNull()
        assertThat(dimens).isNotNull()
        assertThat(typography).isNotNull()
        assertThat(shapes).isNotNull()
        assertThat(factory).isSameInstanceAs(DefaultVideoComponentFactory)
        assertThat(styleProviderRead).isTrue()
        assertThat(reactionMapperRead).isTrue()
    }

    @Test
    fun `VideoTheme provides the supplied values to its content`() {
        val customFactory = object : VideoComponentFactory {}
        var factory: VideoComponentFactory? = null

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            VideoTheme(componentFactory = customFactory) {
                factory = VideoTheme.componentFactory
            }
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(factory).isSameInstanceAs(customFactory)
    }
}
