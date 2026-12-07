package com.nuvio.app.features.player

import android.media.AudioDeviceInfo
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAvSyncAndLowRamTest {

    @Test
    fun audioDelaySampleStreamShiftsPtsWithoutClampingNegativeBFramesAndGuardsEosAndUnset() {
        var delayUs = 500_000L // +500 ms audio delay -> shift video by -500_000 us

        val fakeChild = object : SampleStream {
            var nextResult: Int = C.RESULT_BUFFER_READ
            var nextTimeUs: Long = 0L
            var nextEndOfStream: Boolean = false
            var skippedPositionUs: Long = -1L

            override fun isReady(): Boolean = true
            override fun maybeThrowError() = Unit
            override fun readData(
                formatHolder: FormatHolder,
                buffer: DecoderInputBuffer,
                readFlags: Int,
            ): Int {
                buffer.clear()
                if (nextEndOfStream) {
                    buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                }
                buffer.timeUs = nextTimeUs
                return nextResult
            }

            override fun skipData(positionUs: Long): Int {
                skippedPositionUs = positionUs
                return 0
            }
        }

        val stream = AudioDelaySampleStream(fakeChild) { delayUs }
        val formatHolder = FormatHolder()
        val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)

        // Normal early frame: 100_000 - 500_000 = -400_000 (MUST NOT be clamped to 0L!)
        fakeChild.nextResult = C.RESULT_BUFFER_READ
        fakeChild.nextTimeUs = 100_000L
        fakeChild.nextEndOfStream = false
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(formatHolder, buffer, 0))
        assertEquals(-400_000L, buffer.timeUs)

        // Subsequent B-frame with smaller PTS maintains exact relative ordering
        fakeChild.nextTimeUs = 60_000L
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(formatHolder, buffer, 0))
        assertEquals(-440_000L, buffer.timeUs)

        // End-of-stream buffer must not be shifted
        fakeChild.nextTimeUs = 0L
        fakeChild.nextEndOfStream = true
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(formatHolder, buffer, 0))
        assertEquals(0L, buffer.timeUs)

        // TIME_UNSET buffer must remain TIME_UNSET
        fakeChild.nextEndOfStream = false
        fakeChild.nextTimeUs = C.TIME_UNSET
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(formatHolder, buffer, 0))
        assertEquals(C.TIME_UNSET, buffer.timeUs)

        // Non-buffer reads must not touch buffer.timeUs
        fakeChild.nextResult = C.RESULT_FORMAT_READ
        fakeChild.nextTimeUs = 250_000L
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(formatHolder, buffer, 0))
        assertEquals(250_000L, buffer.timeUs)

        // Negative audio delay shifts video forward
        delayUs = -200_000L
        fakeChild.nextResult = C.RESULT_BUFFER_READ
        fakeChild.nextTimeUs = 100_000L
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(formatHolder, buffer, 0))
        assertEquals(300_000L, buffer.timeUs)
    }

    @Test
    fun isVideoTrackSelectionMatchesTrackGroupTypeAndMimeFallback() {
        val videoGroup = TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build())
        val audioGroup = TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build())
        val textGroup = TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build())

        assertTrue(isVideoTrackSelection(FixedTrackSelection(videoGroup, 0)))
        assertFalse(isVideoTrackSelection(FixedTrackSelection(audioGroup, 0)))
        assertFalse(isVideoTrackSelection(FixedTrackSelection(textGroup, 0)))
        assertFalse(isVideoTrackSelection(null))
    }

    @Test
    fun loopbackPlaybackSourceDetectionCoversIpv4LocalhostAndIpv6() {
        assertTrue(isLoopbackPlaybackSource("http://127.0.0.1:41234/smb/abc123/Movie.mkv"))
        assertTrue(isLoopbackPlaybackSource("http://localhost:8080/stream.mp4"))
        assertTrue(isLoopbackPlaybackSource("http://[::1]:9000/video.ts"))
        assertFalse(isLoopbackPlaybackSource("http://192.168.1.42:8096/Items/1/Download"))
        assertFalse(isLoopbackPlaybackSource("https://cdn.example.com/master.m3u8"))
        assertFalse(isLoopbackPlaybackSource(""))
    }

    @Test
    fun loadControlProfilesCapLoopbackAndLowRamDevices() {
        val loopback = NuvioExoPlayerPerformanceHelper.resolveStockLoadControlProfile(
            loopbackSource = true,
            localFileSource = false,
            lowRamDevice = false,
        )
        assertEquals(5_000, loopback.minBufferMs)
        assertEquals(15_000, loopback.maxBufferMs)
        assertEquals(1_500, loopback.bufferForPlaybackMs)
        assertEquals(2_500, loopback.bufferForPlaybackAfterRebufferMs)
        assertEquals(0, loopback.backBufferMs)
        assertEquals(32 * 1024 * 1024, loopback.targetBufferBytes)
        assertFalse(loopback.prioritizeTimeOverSizeThresholds)

        val lowRam = NuvioExoPlayerPerformanceHelper.resolveStockLoadControlProfile(
            loopbackSource = false,
            localFileSource = false,
            lowRamDevice = true,
        )
        assertEquals(10_000, lowRam.minBufferMs)
        assertEquals(25_000, lowRam.maxBufferMs)
        assertEquals(0, lowRam.backBufferMs)
        assertEquals(32 * 1024 * 1024, lowRam.targetBufferBytes)
        assertFalse(lowRam.prioritizeTimeOverSizeThresholds)

        val gb = 1024L * 1024L * 1024L
        assertTrue(NuvioExoPlayerPerformanceHelper.isLowRam(2L * gb, isAndroidLowRam = false))
        assertTrue(NuvioExoPlayerPerformanceHelper.isLowRam(4L * gb, isAndroidLowRam = true))
        assertFalse(NuvioExoPlayerPerformanceHelper.isLowRam(4L * gb, isAndroidLowRam = false))

        assertEquals(64, NuvioExoPlayerPerformanceHelper.safeNativeMemoryLimitMbForRam(1L * gb))
        assertEquals(96, NuvioExoPlayerPerformanceHelper.safeNativeMemoryLimitMbForRam(2L * gb))
        assertEquals(1000, NuvioExoPlayerPerformanceHelper.safeNativeMemoryLimitMbForRam(4L * gb))

        // 256 MB heap must drop to 50 MB floor instead of forcing 100 MB
        assertEquals(50, computePlaybackHeapBufferMaxMb(256L))
        assertEquals(50, computePlaybackHeapBufferMaxMb(192L))

        // backBufferMs == 0 must not retain back to keyframe (avoids holding full 4K GOP in RAM)
        assertFalse(NuvioExoPlayerPerformanceHelper.retainBackBufferFromKeyframe(0))
        assertTrue(NuvioExoPlayerPerformanceHelper.retainBackBufferFromKeyframe(10_000))
    }

    @Test
    fun hdmiPassthroughDefaultsAndAmlogicDecoderExclusions() {
        assertFalse(defaultHdmiPassthroughEnabledFor(sdkInt = Build.VERSION_CODES.P, isAmlogic = false))
        assertFalse(defaultHdmiPassthroughEnabledFor(sdkInt = Build.VERSION_CODES.R, isAmlogic = true))
        assertTrue(defaultHdmiPassthroughEnabledFor(sdkInt = Build.VERSION_CODES.R, isAmlogic = false))

        assertTrue(shouldExcludeAudioDecoder("c2.dolby.eac3.decoder.eac3", MimeTypes.AUDIO_E_AC3, hdmiPassthroughEnabled = true))
        assertTrue(shouldExcludeAudioDecoder("OMX.amlogic.audio.decoder.ac3", MimeTypes.AUDIO_AC3, hdmiPassthroughEnabled = true))
        assertTrue(shouldExcludeAudioDecoder("OMX.amlogic.audio.decoder.dts", MimeTypes.AUDIO_DTS, hdmiPassthroughEnabled = true))
        assertTrue(shouldExcludeAudioDecoder("OMX.amlogic.audio.decoder.aac", MimeTypes.AUDIO_AAC, hdmiPassthroughEnabled = false))
        assertFalse(shouldExcludeAudioDecoder("OMX.amlogic.audio.decoder.aac", MimeTypes.AUDIO_AAC, hdmiPassthroughEnabled = true))
        assertFalse(shouldExcludeAudioDecoder("c2.android.aac.decoder", MimeTypes.AUDIO_AAC, hdmiPassthroughEnabled = false))

        // When HDMI passthrough is off (Amlogic OMX audio decoders hidden), FFmpeg audio fallback must stay enabled
        // even if user selected EXTENSION_RENDERER_MODE_OFF for hardware video decoding.
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
            resolveAudioExtensionRendererMode(
                preferAppAudioDecoder = false,
                hdmiPassthroughEnabled = false,
                requestedExtensionRendererMode = DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
            ),
        )
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
            resolveAudioExtensionRendererMode(
                preferAppAudioDecoder = false,
                hdmiPassthroughEnabled = true,
                requestedExtensionRendererMode = DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
            ),
        )
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            resolveAudioExtensionRendererMode(
                preferAppAudioDecoder = true,
                hdmiPassthroughEnabled = true,
                requestedExtensionRendererMode = DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
            ),
        )
    }

    @Test
    fun audioOutputRankingSupportsLineOutputsAndGatesIdleBluetoothA2dp() {
        val hdmiRank = outputRank(AudioDeviceInfo.TYPE_HDMI, bluetoothA2dpActive = false)
        val lineDigitalRank = outputRank(AudioDeviceInfo.TYPE_LINE_DIGITAL, bluetoothA2dpActive = false)
        val lineAnalogRank = outputRank(AudioDeviceInfo.TYPE_LINE_ANALOG, bluetoothA2dpActive = false)
        val speakerRank = outputRank(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, bluetoothA2dpActive = false)

        assertEquals(30, hdmiRank)
        assertEquals(35, lineDigitalRank)
        assertEquals(36, lineAnalogRank)
        assertEquals(40, speakerRank)
        assertTrue(hdmiRank < lineDigitalRank && lineDigitalRank < lineAnalogRank && lineAnalogRank < speakerRank)

        // Active BT A2DP takes priority (0); idle paired BT A2DP must NOT hijack HDMI
        assertEquals(0, outputRank(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, bluetoothA2dpActive = true))
        assertTrue(outputRank(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, bluetoothA2dpActive = false) > speakerRank)

        assertEquals("line_digital", outputTypeName(AudioDeviceInfo.TYPE_LINE_DIGITAL))
        assertEquals("line_analog", outputTypeName(AudioDeviceInfo.TYPE_LINE_ANALOG))
    }

    @Test
    fun closestSyncSeekAndAndroid9LibmpvSafetyRules() {
        assertTrue(shouldUseClosestSyncSeek(sdkInt = Build.VERSION_CODES.P, isLowRam = false))
        assertTrue(shouldUseClosestSyncSeek(sdkInt = Build.VERSION_CODES.TIRAMISU, isLowRam = true))
        assertFalse(shouldUseClosestSyncSeek(sdkInt = Build.VERSION_CODES.TIRAMISU, isLowRam = false))

        assertEquals("gpu", resolveAndroidLibmpvVideoOutput(AndroidLibmpvVideoOutput.GpuNext, sdkInt = Build.VERSION_CODES.P))
        assertEquals("gpu-next", resolveAndroidLibmpvVideoOutput(AndroidLibmpvVideoOutput.GpuNext, sdkInt = Build.VERSION_CODES.Q))

        val gb = 1024L * 1024L * 1024L
        val lowRamCache = resolveLibmpvCacheLimits(totalRamBytes = 2L * gb, isAndroidLowRam = false, sdkInt = Build.VERSION_CODES.P)
        assertEquals(24 * 1024 * 1024, lowRamCache.maxBytes)
        assertEquals(8 * 1024 * 1024, lowRamCache.maxBackBytes)

        val normalCache = resolveLibmpvCacheLimits(totalRamBytes = 4L * gb, isAndroidLowRam = false, sdkInt = Build.VERSION_CODES.TIRAMISU)
        assertEquals(64 * 1024 * 1024, normalCache.maxBytes)
        assertEquals(64 * 1024 * 1024, normalCache.maxBackBytes)
    }
}
