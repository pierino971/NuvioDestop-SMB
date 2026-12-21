package com.nuvio.app.features.player

import android.media.AudioDeviceInfo
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        val loopbackHeap = NuvioExoPlayerPerformanceHelper.resolveStockLoadControlProfile(
            loopbackSource = true,
            localFileSource = false,
            lowRamDevice = false,
            nativeMemoryEnabled = false,
        )
        assertEquals(10_000, loopbackHeap.minBufferMs)
        assertEquals(25_000, loopbackHeap.maxBufferMs)
        assertEquals(1_500, loopbackHeap.bufferForPlaybackMs)
        assertEquals(2_500, loopbackHeap.bufferForPlaybackAfterRebufferMs)
        assertEquals(0, loopbackHeap.backBufferMs)
        assertEquals(24 * 1024 * 1024, loopbackHeap.targetBufferBytes)
        assertFalse(loopbackHeap.prioritizeTimeOverSizeThresholds)

        val loopbackNative = NuvioExoPlayerPerformanceHelper.resolveStockLoadControlProfile(
            loopbackSource = true,
            localFileSource = false,
            lowRamDevice = false,
            nativeMemoryEnabled = true,
        )
        assertEquals(10_000, loopbackNative.minBufferMs)
        assertEquals(25_000, loopbackNative.maxBufferMs)
        assertEquals(32 * 1024 * 1024, loopbackNative.targetBufferBytes)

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
        assertEquals(64, NuvioExoPlayerPerformanceHelper.safeNativeMemoryLimitMbForRam(2L * gb))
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

    @Test
    fun autoFrameRateSelectsExactAndIntegerMultipleModesAtActiveResolution() {
        val mode1080p60 = DisplayModeCandidate(modeId = 1, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 60.0f)
        val mode1080p5994 = DisplayModeCandidate(modeId = 2, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 59.94f)
        val mode1080p50 = DisplayModeCandidate(modeId = 3, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 50.0f)
        val mode1080p24 = DisplayModeCandidate(modeId = 4, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 24.0f)
        val mode1080p23976 = DisplayModeCandidate(modeId = 5, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 23.976f)
        val mode4k23976 = DisplayModeCandidate(modeId = 6, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 23.976f)

        val allModes = listOf(mode1080p60, mode1080p5994, mode1080p50, mode1080p24, mode1080p23976, mode4k23976)

        // Exact 23.976 Hz wins over 24.0 Hz when both exist at active 1080p resolution (including 23.976216 fps H.264).
        assertEquals(mode1080p23976, selectBestDisplayMode(23.976f, mode1080p60, allModes))
        assertEquals(mode1080p23976, selectBestDisplayMode(23.976216f, mode1080p60, allModes))
        // Exact 59.94 Hz wins over 60.0 Hz when both exist.
        assertEquals(mode1080p5994, selectBestDisplayMode(59.94006f, mode1080p60, allModes))
        // Falls back to 24.0 Hz when 23.976 Hz is absent (never picks 4K mode for a 1080p active display).
        assertEquals(
            mode1080p24,
            selectBestDisplayMode(23.976f, mode1080p60, listOf(mode1080p60, mode1080p24, mode4k23976)),
        )
        // Integer multiple matching: 25 fps -> 50 Hz, 29.97 fps -> 59.94 Hz, 30 fps -> 60 Hz.
        assertEquals(mode1080p50, selectBestDisplayMode(25.0f, mode1080p60, allModes))
        assertEquals(mode1080p5994, selectBestDisplayMode(29.97f, mode1080p60, allModes))
        assertEquals(mode1080p60, selectBestDisplayMode(30.0f, mode1080p50, allModes))

        // 2x multiple when 24 Hz is absent but 48 Hz exists.
        val mode1080p48 = DisplayModeCandidate(modeId = 7, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 48.0f)
        assertEquals(mode1080p48, selectBestDisplayMode(24.0f, mode1080p60, listOf(mode1080p60, mode1080p48)))

        // Invalid or out-of-range frame rates return null cleanly.
        assertNull(selectBestDisplayMode(Float.NaN, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(0f, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(-24f, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(240f, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(23.976f, mode1080p60, emptyList()))
    }

    @Test
    fun dolbyVisionFallbackSelectorMapsToHevcWhenNoHardwareDvDecoderExists() {
        val hevcHw = MediaCodecInfo.newInstance(
            "OMX.amlogic.hevc.decoder.awesome",
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_H265,
            null,
            true,
            false,
            true,
            false,
            false,
        )
        val dvSw = MediaCodecInfo.newInstance(
            "c2.android.dv.software",
            MimeTypes.VIDEO_DOLBY_VISION,
            MimeTypes.VIDEO_DOLBY_VISION,
            null,
            false,
            true,
            false,
            false,
            false,
        )
        val dvHw = MediaCodecInfo.newInstance(
            "OMX.qcom.video.decoder.dv",
            MimeTypes.VIDEO_DOLBY_VISION,
            MimeTypes.VIDEO_DOLBY_VISION,
            null,
            true,
            false,
            true,
            false,
            false,
        )

        // Empty DV list -> falls back to HEVC decoders.
        val emptyDvSelector = DolbyVisionFallbackMediaCodecSelector(
            delegate = MediaCodecSelector { _, _, _ -> emptyList() },
            mapDvToHevc = true,
            hevcFallbackProvider = { _, _ -> listOf(hevcHw) },
        )
        assertEquals(listOf(hevcHw), emptyDvSelector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false))

        // Software-only DV list -> falls back to HEVC hardware decoder.
        val swDvSelector = DolbyVisionFallbackMediaCodecSelector(
            delegate = MediaCodecSelector { _, _, _ -> listOf(dvSw) },
            mapDvToHevc = true,
            hevcFallbackProvider = { _, _ -> listOf(hevcHw) },
        )
        assertEquals(listOf(hevcHw), swDvSelector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false))

        // Hardware DV decoder present -> preserves hardware DV decoder.
        val hwDvSelector = DolbyVisionFallbackMediaCodecSelector(
            delegate = MediaCodecSelector { _, _, _ -> listOf(dvHw) },
            mapDvToHevc = true,
            hevcFallbackProvider = { _, _ -> listOf(hevcHw) },
        )
        assertEquals(listOf(dvHw), hwDvSelector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false))

        // Disabled fallback -> returns delegate list untouched.
        val disabledSelector = DolbyVisionFallbackMediaCodecSelector(
            delegate = MediaCodecSelector { _, _, _ -> listOf(dvSw) },
            mapDvToHevc = false,
            hevcFallbackProvider = { _, _ -> listOf(hevcHw) },
        )
        assertEquals(listOf(dvSw), disabledSelector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false))

        // Non-DV mime types pass through unchanged.
        assertEquals(emptyList(), emptyDvSelector.getDecoderInfos(MimeTypes.VIDEO_H264, false, false))
    }

    @Test
    fun expandedAmlogicDetectionRecognizesTx3MiniAndFamilyIdentifiers() {
        assertTrue(isAmlogicDevice(hardware = "amlogic", board = "", manufacturer = "", brand = "", model = "", device = "", product = ""))
        assertTrue(isAmlogicDevice(hardware = "", board = "meson-gxl", manufacturer = "", brand = "", model = "", device = "", product = ""))
        assertTrue(isAmlogicDevice(hardware = "", board = "p281", manufacturer = "", brand = "", model = "", device = "", product = ""))
        assertTrue(isAmlogicDevice(hardware = "", board = "", manufacturer = "", brand = "", model = "TX3 Mini", device = "", product = ""))
        assertTrue(isAmlogicDevice(hardware = "", board = "", manufacturer = "Tanix", brand = "", model = "", device = "", product = ""))
        assertTrue(isAmlogicDevice(hardware = "", board = "", manufacturer = "", brand = "", model = "", device = "s905w", product = ""))
        assertTrue(isAmlogicDevice(hardware = "", board = "", manufacturer = "", brand = "", model = "", device = "", product = "gxl_p281"))
        assertFalse(
            isAmlogicDevice(
                hardware = "qcom",
                board = "kalama",
                manufacturer = "Google",
                brand = "google",
                model = "Pixel 8",
                device = "shiba",
                product = "shiba",
            ),
        )
    }

    @Test
    fun gainAudioProcessorBypassesAtZeroDbAndActivatesForNonZeroGain() {
        var gainDb = 0
        val processor = GainAudioProcessor { gainDb }
        val pcm16 = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)

        processor.configure(pcm16)
        processor.flush()
        assertFalse(processor.isActive(), "GainAudioProcessor must be inactive (zero-copy bypass) at 0 dB")

        gainDb = 6
        processor.flush()
        assertTrue(processor.isActive(), "GainAudioProcessor must activate when gainDb != 0")

        val input = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        input.putShort(1000)
        input.putShort(-1000)
        input.flip()
        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.nativeOrder())
        assertEquals(4, out.remaining())
        assertTrue(out.short > 1500, "Positive PCM sample should be amplified at +6 dB")
        assertTrue(out.short < -1500, "Negative PCM sample should be amplified at +6 dB")

        // Encoded passthrough audio remains inactive even at +6 dB.
        val encoded = AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_AC3)
        processor.configure(encoded)
        processor.flush()
        assertFalse(processor.isActive())
    }

    @Test
    fun legacyAndroidAndAmlogicAudioVideoDefaultsMatchTx3MiniHardening() {
        // Stereo downmix defaults ON for API <= 28 or Amlogic when HDMI passthrough is off.
        assertTrue(defaultDownmixEnabledFor(sdkInt = Build.VERSION_CODES.P, isAmlogic = false, hdmiPassthroughEnabled = false))
        assertTrue(defaultDownmixEnabledFor(sdkInt = Build.VERSION_CODES.R, isAmlogic = true, hdmiPassthroughEnabled = false))
        assertFalse(defaultDownmixEnabledFor(sdkInt = Build.VERSION_CODES.R, isAmlogic = false, hdmiPassthroughEnabled = false))
        assertFalse(defaultDownmixEnabledFor(sdkInt = Build.VERSION_CODES.P, isAmlogic = true, hdmiPassthroughEnabled = true))

        // FFmpeg audio decoder is active & unlocked for Downmix on legacy/Amlogic PCM devices even at decoderPriority=1.
        assertTrue(isFfmpegAudioDecoderActiveFor(decoderPriority = 1, hdmiPassthroughEnabled = false, sdkInt = Build.VERSION_CODES.P, isAmlogic = false))
        assertTrue(isFfmpegAudioDecoderActiveFor(decoderPriority = 1, hdmiPassthroughEnabled = false, sdkInt = Build.VERSION_CODES.R, isAmlogic = true))
        assertFalse(isFfmpegAudioDecoderActiveFor(decoderPriority = 1, hdmiPassthroughEnabled = false, sdkInt = Build.VERSION_CODES.R, isAmlogic = false))
        assertTrue(isFfmpegAudioDecoderActiveFor(decoderPriority = 2, hdmiPassthroughEnabled = true, sdkInt = Build.VERSION_CODES.R, isAmlogic = false))

        // Legacy/Amlogic passthrough-off promotes audio extension renderer to EXTENSION_RENDERER_MODE_PREFER.
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            resolveAudioExtensionRendererMode(
                preferAppAudioDecoder = false,
                hdmiPassthroughEnabled = false,
                requestedExtensionRendererMode = DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
                preferFfmpegForLegacyPcm = true,
            ),
        )

        // Broadened OMX.amlogic.* audio exclusion catches non-standard vendor names while leaving video decoders alone.
        assertTrue(shouldExcludeAudioDecoder("OMX.amlogic.ac3.decoder", MimeTypes.AUDIO_AC3, hdmiPassthroughEnabled = false))
        assertFalse(shouldExcludeAudioDecoder("OMX.amlogic.avc.decoder.awesome", MimeTypes.VIDEO_H264, hdmiPassthroughEnabled = false))

        // Native memory defaults ON for low-RAM API 26+.
        assertTrue(defaultExoNativeMemoryEnabledFor(sdkInt = Build.VERSION_CODES.P, isLowRam = true))
        assertFalse(defaultExoNativeMemoryEnabledFor(sdkInt = Build.VERSION_CODES.N_MR1, isLowRam = true))
        assertFalse(defaultExoNativeMemoryEnabledFor(sdkInt = Build.VERSION_CODES.P, isLowRam = false))

        // Legacy GLES color options, libmpv zero-copy default (yuv420p OFF to prevent CPU swscale stutter),
        // and libass OVERLAY on API <= 28 / GLES 2.0.
        assertFalse(defaultAndroidLibmpvYuv420pEnabledFor(sdkInt = Build.VERSION_CODES.P, isAmlogic = false))
        assertFalse(defaultAndroidLibmpvYuv420pEnabledFor(sdkInt = Build.VERSION_CODES.R, isAmlogic = true))
        assertFalse(defaultAndroidLibmpvYuv420pEnabledFor(sdkInt = Build.VERSION_CODES.R, isAmlogic = false))
        assertTrue(shouldApplyLegacyGlesColorOptions(sdkInt = Build.VERSION_CODES.P, isAmlogic = false))
        assertEquals("OVERLAY", resolveEffectiveLibassRenderMode("ASS", tunnelingEnabled = false, sdkInt = Build.VERSION_CODES.P, glEsVersion = 0x30000))
        assertEquals("OVERLAY", resolveEffectiveLibassRenderMode("ASS", tunnelingEnabled = false, sdkInt = Build.VERSION_CODES.TIRAMISU, glEsVersion = 0x20000))
        assertEquals("ASS", resolveEffectiveLibassRenderMode("ASS", tunnelingEnabled = false, sdkInt = Build.VERSION_CODES.TIRAMISU, glEsVersion = 0x30000))
    }
}
