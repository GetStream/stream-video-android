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

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import com.google.common.truth.Truth.assertThat
import io.getstream.video.android.core.camera.CameraCharacteristicsValidator
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.webrtc.Camera2Capturer
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerationAndroid.CaptureFormat
import org.webrtc.EglBase
import org.webrtc.SurfaceTextureHelper
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class CameraManagerTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `Sort devices by resolution even if there is an error in one of the devices`() {
        // Given
        val failingId = "2"
        val successIdMaxRes = "1"
        val successIdMinRes = "3"
        val minFormat = CaptureFormat(100, 100, CaptureFormat.FramerateRange(25, 60))
        val maxFormat = CaptureFormat(1000, 1000, CaptureFormat.FramerateRange(25, 60))
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val elgContext = mockk<EglBase.Context>(relaxed = true)
        val cameraManagerSystem = mockk<android.hardware.camera2.CameraManager>(relaxed = true)
        val characteristics = mockk<CameraCharacteristics>(relaxed = true)
        val enumerator = mockk<Camera2Enumerator>(relaxed = true)
        every { cameraManagerSystem.cameraIdList } returns arrayOf("1", "2", "3")
        every { enumerator.getSupportedFormats(failingId) } throws IllegalArgumentException()
        every { enumerator.getSupportedFormats(successIdMinRes) } returns listOf(minFormat)
        every { enumerator.getSupportedFormats(successIdMaxRes) } returns listOf(maxFormat)
        every { cameraManagerSystem.getCameraCharacteristics(any()) } returns characteristics

        val cameraCharacteristicsValidator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        every {
            cameraCharacteristicsValidator.getLensFacing(characteristics)
        } returns CameraCharacteristics.LENS_FACING_FRONT
        every { cameraCharacteristicsValidator.isUsable(characteristics) } returns true
        val cameraManager = CameraManager(mediaManager, elgContext, cameraCharacteristicsValidator)

        // When
        val actual = cameraManager.sortDevices(
            cameraManagerSystem.cameraIdList,
            cameraManagerSystem,
            enumerator,
        )
        // Then
        // Verify only two devices, failing ID is not included in the list
        assertEquals(2, actual.size)
        // Check that the actual IDs are correct and sort order is correct i.e. from min res to max.
        assertEquals(listOf(successIdMinRes, successIdMaxRes), actual.map { it.id })
    }

    @Test
    fun `enable on released mediaManager does not mark camera enabled or touch videoSource`() {
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.isReleased() } returns true
        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val validator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        val cameraManager = CameraManager(mediaManager, eglContext, validator)
        mockkStatic(SurfaceTextureHelper::class)

        cameraManager.enable()

        assertThat(cameraManager.status.value).isNotEqualTo(DeviceStatus.Enabled)
        assertThat(cameraManager.isEnabled.value).isFalse()
        verify(exactly = 0) { SurfaceTextureHelper.create(any(), any()) }
        verify(exactly = 0) { mediaManager.videoSource }
    }

    @Test
    fun `enable does not mark camera enabled when SurfaceTextureHelper creation returns null`() {
        val context = mockk<Context>(relaxed = true)
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.isReleased() } returns false
        every { mediaManager.context } returns context
        every { mediaManager.call.state.settings } returns MutableStateFlow(null)
        val cameraManagerSystem = mockk<android.hardware.camera2.CameraManager>(relaxed = true)
        val characteristics = mockk<CameraCharacteristics>(relaxed = true)
        val format = CaptureFormat(1280, 720, CaptureFormat.FramerateRange(15000, 30000))
        every { context.getSystemServiceName(android.hardware.camera2.CameraManager::class.java) } returns
            Context.CAMERA_SERVICE
        every { context.getSystemService(Context.CAMERA_SERVICE) } returns cameraManagerSystem
        every {
            context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        } returns cameraManagerSystem
        every { cameraManagerSystem.cameraIdList } returns arrayOf("0")
        every { cameraManagerSystem.getCameraCharacteristics("0") } returns characteristics

        mockkConstructor(Camera2Enumerator::class)
        every { anyConstructed<Camera2Enumerator>().getSupportedFormats("0") } returns listOf(format)

        val validator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        every { validator.getLensFacing(characteristics) } returns CameraCharacteristics.LENS_FACING_FRONT
        every { validator.isUsable(characteristics) } returns true

        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val cameraManager = CameraManager(mediaManager, eglContext, validator)
        mockkStatic(SurfaceTextureHelper::class)
        every { SurfaceTextureHelper.create("CaptureThread", eglContext) } returns null

        val result = cameraManager.setup()
        assertThat(result.exceptionOrNull()?.message).contains("SurfaceTextureHelper")
        cameraManager.enable()

        verify(atLeast = 1) { SurfaceTextureHelper.create("CaptureThread", eglContext) }
        assertThat(cameraManager.status.value).isNotEqualTo(DeviceStatus.Enabled)
        assertThat(cameraManager.isEnabled.value).isFalse()
        assertThat(cameraManager.hasSurfaceTextureHelper()).isFalse()
        verify(exactly = 0) { mediaManager.videoSource }
    }

    @Test
    fun `enable on a device with no camera still marks camera enabled`() {
        val context = mockk<Context>(relaxed = true)
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.isReleased() } returns false
        every { mediaManager.context } returns context
        every { mediaManager.call.state.settings } returns MutableStateFlow(null)
        val cameraManagerSystem = mockk<android.hardware.camera2.CameraManager>(relaxed = true)
        every { context.getSystemServiceName(android.hardware.camera2.CameraManager::class.java) } returns
            Context.CAMERA_SERVICE
        every { context.getSystemService(Context.CAMERA_SERVICE) } returns cameraManagerSystem
        every {
            context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        } returns cameraManagerSystem
        every { cameraManagerSystem.cameraIdList } returns emptyArray()

        mockkConstructor(Camera2Enumerator::class)

        val validator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val cameraManager = CameraManager(mediaManager, eglContext, validator)
        mockkStatic(SurfaceTextureHelper::class)

        cameraManager.enable()

        assertThat(cameraManager.status.value).isEqualTo(DeviceStatus.Enabled)
        assertThat(cameraManager.isEnabled.value).isTrue()
        assertThat(cameraManager.selectedDevice.value).isNull()
        assertThat(cameraManager.hasSurfaceTextureHelper()).isFalse()
        verify(exactly = 0) { SurfaceTextureHelper.create(any(), any()) }
    }

    @Test
    fun `enable on released mediaManager with no camera does not mark camera enabled`() {
        val context = mockk<Context>(relaxed = true)
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.isReleased() } returns true
        every { mediaManager.context } returns context
        val cameraManagerSystem = mockk<android.hardware.camera2.CameraManager>(relaxed = true)
        every { cameraManagerSystem.cameraIdList } returns emptyArray()
        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val validator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        val cameraManager = CameraManager(mediaManager, eglContext, validator)
        mockkStatic(SurfaceTextureHelper::class)

        cameraManager.enable()

        assertThat(cameraManager.status.value).isNotEqualTo(DeviceStatus.Enabled)
        assertThat(cameraManager.isEnabled.value).isFalse()
        verify(exactly = 0) { SurfaceTextureHelper.create(any(), any()) }
        verify(exactly = 0) { mediaManager.videoSource }
    }

    @Test
    fun `enable does not mark camera enabled when startCapture throws and disposes capturer`() {
        val context = mockk<Context>(relaxed = true)
        val cameraManagerSystem = mockk<android.hardware.camera2.CameraManager>(relaxed = true)
        every { context.getSystemService(Context.CAMERA_SERVICE) } returns cameraManagerSystem
        every { cameraManagerSystem.cameraIdList } returns arrayOf("0")
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        every { mediaManager.isReleased() } returns false
        every { mediaManager.context } returns context
        every { mediaManager.call.state.settings } returns MutableStateFlow(null)
        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val validator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        val cameraManager = CameraManager(mediaManager, eglContext, validator)
        val helper = mockk<SurfaceTextureHelper>(relaxed = true)
        val format = CaptureFormat(1280, 720, CaptureFormat.FramerateRange(15000, 30000))
        val device = CameraDeviceWrapped(
            id = "0",
            direction = CameraDirection.Front,
            characteristics = null,
            supportedFormats = mutableListOf(format),
            maxResolution = 1280 * 720,
        )
        setField(cameraManager, "surfaceTextureHelper", helper)
        setField(cameraManager, "surfaceTextureHelperDisposed", false)
        setField(cameraManager, "setupCompleted", true)
        stateFlowField<CameraDeviceWrapped?>(cameraManager, "_selectedDevice").value = device
        stateFlowField<CaptureFormat?>(cameraManager, "_resolution").value = format

        mockkConstructor(Camera2Capturer::class)
        every { anyConstructed<Camera2Capturer>().initialize(any(), any(), any()) } returns Unit
        every {
            anyConstructed<Camera2Capturer>().startCapture(any(), any(), any())
        } throws RuntimeException("camera busy")
        every { anyConstructed<Camera2Capturer>().dispose() } returns Unit

        cameraManager.enable()

        assertThat(cameraManager.status.value).isNotEqualTo(DeviceStatus.Enabled)
        assertThat(cameraManager.isEnabled.value).isFalse()
        verify(exactly = 1) { anyConstructed<Camera2Capturer>().dispose() }
    }

    @Test
    fun `calling cleanup twice only disposes helper and capturer once even if dispose throws`() {
        val mediaManager = mockk<MediaManagerImpl>(relaxed = true)
        val eglContext = mockk<EglBase.Context>(relaxed = true)
        val validator = mockk<CameraCharacteristicsValidator>(relaxed = true)
        val cameraManager = CameraManager(mediaManager, eglContext, validator)
        val helper = mockk<SurfaceTextureHelper>(relaxed = true)
        val capturer = mockk<Camera2Capturer>(relaxed = true)
        every { helper.dispose() } throws RuntimeException("egl error")
        every { capturer.dispose() } throws RuntimeException("capturer error")

        setField(cameraManager, "surfaceTextureHelper", helper)
        setField(cameraManager, "surfaceTextureHelperDisposed", false)
        setField(cameraManager, "videoCapturer", capturer)
        setField(cameraManager, "videoCapturerDisposed", false)
        stateFlowField<DeviceStatus>(cameraManager, "_status").value = DeviceStatus.Enabled

        cameraManager.cleanup()
        cameraManager.cleanup()

        assertThat(cameraManager.hasSurfaceTextureHelper()).isFalse()
        assertThat(cameraManager.status.value).isEqualTo(DeviceStatus.Disabled)
        verify(exactly = 1) { helper.dispose() }
        verify(exactly = 1) { capturer.dispose() }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> stateFlowField(target: Any, name: String): MutableStateFlow<T> {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target) as MutableStateFlow<T>
    }
}
