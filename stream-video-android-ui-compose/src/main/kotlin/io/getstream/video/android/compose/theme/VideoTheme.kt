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

@file:OptIn(ExperimentalComposeUiApi::class)

package io.getstream.video.android.compose.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.LocalContentColor
import androidx.compose.material.LocalRippleConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import io.getstream.android.core.ui.design.StreamDesign
import io.getstream.video.android.core.header.HeadersUtil
import io.getstream.video.android.core.header.VersionPrefixHeader

/**
 * Local providers for various properties we connect to our components, for styling.
 *
 * Every local has a safe default, so Stream components render with the default theme even when
 * they are used outside a [VideoTheme]. Wrap your UI in [VideoTheme] to customize them.
 */
private val LocalColors = compositionLocalOf { StreamDesign.Colors.default() }

private val LocalTypography = compositionLocalOf { StreamDesign.Typography.default() }

/** Tint of the elevation shadows. Below API 28 the platform ignores it. */
internal val LocalShadowColor = compositionLocalOf { ShadowColorLight }

private val ShadowColorLight = Color.Black.copy(alpha = 0.45f)
private val ShadowColorDark = Color.Black

/**
 * The local composition containing the current [VideoComponentFactory].
 */
public val LocalComponentFactory: ProvidableCompositionLocal<VideoComponentFactory> =
    compositionLocalOf { DefaultVideoComponentFactory }

/**
 * The local composition containing the current [VideoUiConfig].
 */
public val LocalVideoUiConfig: ProvidableCompositionLocal<VideoUiConfig> =
    compositionLocalOf { VideoUiConfig() }

/**
 * Our theme that provides all the important properties for styling to the user.
 *
 * @param isInDarkMode Whether the UI is dark. Selects the default [colors], the ripple and the shadow
 * tint. A custom [colors] value is used as is, so set this to match it.
 * @param config Central behavioral configuration for the Video SDK. See [VideoUiConfig].
 * @param colors The semantic color tokens. See [StreamDesign.Colors].
 * @param typography The text styles. See [StreamDesign.Typography].
 * @param componentFactory Provide to customize the components used throughout the UI.
 * @param content The content shown within the theme wrapper.
 */
@Composable
@OptIn(ExperimentalMaterialApi::class)
public fun VideoTheme(
    isInDarkMode: Boolean = isSystemInDarkTheme(),
    config: VideoUiConfig = VideoUiConfig(),
    colors: StreamDesign.Colors = if (isInDarkMode) {
        StreamDesign.Colors.defaultDark()
    } else {
        StreamDesign.Colors.default()
    },
    typography: StreamDesign.Typography = StreamDesign.Typography.default(),
    componentFactory: VideoComponentFactory = DefaultVideoComponentFactory,
    content: @Composable () -> Unit,
) {
    LaunchedEffect(Unit) {
        HeadersUtil.VERSION_PREFIX_HEADER = VersionPrefixHeader.Compose
    }
    CompositionLocalProvider(
        LocalVideoUiConfig provides config,
        LocalColors provides colors,
        LocalShadowColor provides if (isInDarkMode) ShadowColorDark else ShadowColorLight,
        LocalTypography provides typography,
        LocalContentColor provides colors.textPrimary,
        LocalRippleConfiguration provides streamRippleConfiguration(colors, lightTheme = !isInDarkMode),
        LocalComponentFactory provides componentFactory,
    ) {
        Box(
            modifier = Modifier.semantics {
                testTagsAsResourceId = config.allowUIAutomationTest
            },
        ) {
            content()
        }
    }
}

public interface StreamTheme {
    /**
     * Retrieves the current [VideoUiConfig] at the call site's position in the hierarchy.
     */
    public val config: VideoUiConfig
        @Composable @ReadOnlyComposable
        get() = LocalVideoUiConfig.current

    /**
     * Retrieves the current [StreamDesign.Colors] at the call site's position in the hierarchy.
     */
    public val colors: StreamDesign.Colors
        @Composable @ReadOnlyComposable
        get() = LocalColors.current

    /**
     * Retrieves the current [StreamDesign.Typography] at the call site's position in the hierarchy.
     */
    public val typography: StreamDesign.Typography
        @Composable @ReadOnlyComposable
        get() = LocalTypography.current

    /**
     * Retrieves the current [VideoComponentFactory] at the call site's position in the hierarchy.
     */
    public val componentFactory: VideoComponentFactory
        @Composable @ReadOnlyComposable
        get() = LocalComponentFactory.current
}

/**
 * Contains ease-of-use accessors for different properties used to style and customize the app
 * look and feel.
 */
public object VideoTheme : StreamTheme
