package com.nuvio.app.features.player

import com.nuvio.app.core.ui.TvKeyRoutingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackAndTvPolicyTest {

    @Test
    fun autoFrameRateSelectsExactAndIntegerMultipleModesAtActiveResolution() {
        val mode1080p60 = DisplayModeCandidate(1, 1920, 1080, 60.0f)
        val mode1080p5994 = DisplayModeCandidate(2, 1920, 1080, 59.94f)
        val mode1080p50 = DisplayModeCandidate(3, 1920, 1080, 50.0f)
        val mode1080p24 = DisplayModeCandidate(4, 1920, 1080, 24.0f)
        val mode1080p23976 = DisplayModeCandidate(5, 1920, 1080, 23.976f)
        val mode4k23976 = DisplayModeCandidate(6, 3840, 2160, 23.976f)
        val allModes = listOf(mode1080p60, mode1080p5994, mode1080p50, mode1080p24, mode1080p23976, mode4k23976)

        // Exact 23.976 Hz wins over 24.0 Hz when both exist at active 1080p resolution.
        assertEquals(mode1080p23976, selectBestDisplayMode(23.976f, mode1080p60, allModes))
        // Falls back to 24.0 Hz when 23.976 Hz is absent; never switches physical resolution to 4K.
        assertEquals(mode1080p24, selectBestDisplayMode(23.976f, mode1080p60, listOf(mode1080p60, mode1080p24, mode4k23976)))
        // Integer multiples: 25 -> 50, 29.97 -> 59.94, 30 -> 60, 24 -> 48 when 24 absent.
        assertEquals(mode1080p50, selectBestDisplayMode(25.0f, mode1080p60, allModes))
        assertEquals(mode1080p5994, selectBestDisplayMode(29.97f, mode1080p60, allModes))
        assertEquals(mode1080p60, selectBestDisplayMode(30.0f, mode1080p50, allModes))
        val mode1080p48 = DisplayModeCandidate(7, 1920, 1080, 48.0f)
        assertEquals(mode1080p48, selectBestDisplayMode(24.0f, mode1080p60, listOf(mode1080p60, mode1080p48)))

        // Invalid / out-of-range FPS return null cleanly.
        assertNull(selectBestDisplayMode(Float.NaN, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(0f, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(-24f, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(240f, mode1080p60, allModes))
        assertNull(selectBestDisplayMode(23.976f, mode1080p60, emptyList()))
    }

    @Test
    fun dolbyVisionFallbackRuleMapsToHevcOnlyWithoutHardwareDv() {
        assertTrue(shouldFallbackDolbyVisionToHevc(mapDvToHevc = true, isDolbyVisionMime = true, hasAnyDvDecoder = false, hasHardwareDvDecoder = false))
        assertTrue(shouldFallbackDolbyVisionToHevc(mapDvToHevc = true, isDolbyVisionMime = true, hasAnyDvDecoder = true, hasHardwareDvDecoder = false))
        assertFalse(shouldFallbackDolbyVisionToHevc(mapDvToHevc = true, isDolbyVisionMime = true, hasAnyDvDecoder = true, hasHardwareDvDecoder = true))
        assertFalse(shouldFallbackDolbyVisionToHevc(mapDvToHevc = false, isDolbyVisionMime = true, hasAnyDvDecoder = false, hasHardwareDvDecoder = false))
        assertFalse(shouldFallbackDolbyVisionToHevc(mapDvToHevc = true, isDolbyVisionMime = false, hasAnyDvDecoder = false, hasHardwareDvDecoder = false))
    }

    @Test
    fun expandedAmlogicDetectionRecognizesTx3MiniAndFamilyIdentifiers() {
        assertTrue(isAmlogicHardwareIdentifier("amlogic", "", "", "", "", "", ""))
        assertTrue(isAmlogicHardwareIdentifier("", "meson-gxl", "", "", "", "", ""))
        assertTrue(isAmlogicHardwareIdentifier("", "p281", "", "", "", "", ""))
        assertTrue(isAmlogicHardwareIdentifier("", "", "", "", "TX3 Mini", "", ""))
        assertTrue(isAmlogicHardwareIdentifier("", "", "Tanix", "", "", "", ""))
        assertTrue(isAmlogicHardwareIdentifier("", "", "", "", "", "s905w", ""))
        assertTrue(isAmlogicHardwareIdentifier("", "", "", "", "", "", "gxl_p281"))
        assertFalse(isAmlogicHardwareIdentifier("qcom", "kalama", "Google", "google", "Pixel 8", "shiba", "shiba"))
    }

    @Test
    fun gainAudioProcessorBypassAndLegacyAndroidAudioVideoDefaults() {
        // GainAudioProcessor zero-copy bypass at 0 dB.
        assertFalse(isGainAudioProcessorActive(superActive = true, gainDb = 0))
        assertTrue(isGainAudioProcessorActive(superActive = true, gainDb = 6))
        assertTrue(isGainAudioProcessorActive(superActive = true, gainDb = -3))
        assertFalse(isGainAudioProcessorActive(superActive = false, gainDb = 6))

        // API <= 28 / Amlogic stereo downmix & FFmpeg audio activation defaults.
        assertTrue(defaultDownmixEnabledFor(sdkInt = ANDROID_API_P, isAmlogic = false, hdmiPassthroughEnabled = false))
        assertTrue(defaultDownmixEnabledFor(sdkInt = 30, isAmlogic = true, hdmiPassthroughEnabled = false))
        assertFalse(defaultDownmixEnabledFor(sdkInt = 30, isAmlogic = false, hdmiPassthroughEnabled = false))
        assertFalse(defaultDownmixEnabledFor(sdkInt = ANDROID_API_P, isAmlogic = true, hdmiPassthroughEnabled = true))

        assertTrue(isFfmpegAudioDecoderActiveFor(decoderPriority = 1, hdmiPassthroughEnabled = false, sdkInt = ANDROID_API_P, isAmlogic = false))
        assertTrue(isFfmpegAudioDecoderActiveFor(decoderPriority = 1, hdmiPassthroughEnabled = false, sdkInt = 30, isAmlogic = true))
        assertFalse(isFfmpegAudioDecoderActiveFor(decoderPriority = 1, hdmiPassthroughEnabled = false, sdkInt = 30, isAmlogic = false))
        assertTrue(isFfmpegAudioDecoderActiveFor(decoderPriority = 2, hdmiPassthroughEnabled = true, sdkInt = 30, isAmlogic = false))

        // HDMI passthrough, native memory, yuv420p, legacy GLES color options, and libass OVERLAY defaults.
        assertFalse(defaultHdmiPassthroughEnabledFor(sdkInt = ANDROID_API_P, isAmlogic = false))
        assertFalse(defaultHdmiPassthroughEnabledFor(sdkInt = 30, isAmlogic = true))
        assertTrue(defaultHdmiPassthroughEnabledFor(sdkInt = 30, isAmlogic = false))

        assertTrue(defaultExoNativeMemoryEnabledFor(sdkInt = ANDROID_API_P, isLowRam = true))
        assertFalse(defaultExoNativeMemoryEnabledFor(sdkInt = 25, isLowRam = true))
        assertFalse(defaultExoNativeMemoryEnabledFor(sdkInt = ANDROID_API_P, isLowRam = false))

        assertFalse(defaultAndroidLibmpvYuv420pEnabledFor(sdkInt = ANDROID_API_P, isAmlogic = false))
        assertFalse(defaultAndroidLibmpvYuv420pEnabledFor(sdkInt = 30, isAmlogic = true))
        assertFalse(defaultAndroidLibmpvYuv420pEnabledFor(sdkInt = 30, isAmlogic = false))

        assertTrue(shouldApplyLegacyGlesColorOptionsFor(sdkInt = ANDROID_API_P, isAmlogic = false))
        assertTrue(shouldApplyLegacyGlesColorOptionsFor(sdkInt = 30, isAmlogic = true))
        assertFalse(shouldApplyLegacyGlesColorOptionsFor(sdkInt = 30, isAmlogic = false))

        assertEquals("OVERLAY", resolveEffectiveLibassRenderModeFor("ASS", tunnelingEnabled = false, sdkInt = ANDROID_API_P, glEsVersion = 0x30000))
        assertEquals("OVERLAY", resolveEffectiveLibassRenderModeFor("ASS", tunnelingEnabled = false, sdkInt = 33, glEsVersion = 0x20000))
        assertEquals("OVERLAY", resolveEffectiveLibassRenderModeFor("ASS", tunnelingEnabled = true, sdkInt = 33, glEsVersion = 0x30000))
        assertEquals("ASS", resolveEffectiveLibassRenderModeFor("ASS", tunnelingEnabled = false, sdkInt = 33, glEsVersion = 0x30000))
    }

    @Test
    fun tvKeyRoutingStatePassesThroughDuringImeEditingAndTracksOverlappingKeys() {
        val state = TvKeyRoutingState()

        // Normal mode: untracked key-down proceeds to bridge handling (null).
        assertNull(state.preDispatchDecision(isActionUp = false, keyCode = 23))

        // Overlapping consumed keys: Key1 DOWN -> Key2 DOWN -> Key1 UP -> Key2 UP.
        state.markKeyConsumed(82)
        state.markKeyConsumed(84)
        assertEquals(true, state.preDispatchDecision(isActionUp = true, keyCode = 82))
        assertEquals(true, state.preDispatchDecision(isActionUp = true, keyCode = 84))
        // Repeated key-up is no longer tracked.
        assertNull(state.preDispatchDecision(isActionUp = true, keyCode = 82))

        // Nested IME editing gate: while active, ALL key-downs immediately return false (pass-through).
        state.setImeEditingGateActive(true)
        state.setImeEditingGateActive(true)
        assertTrue(state.isImeEditingActive)
        assertEquals(false, state.preDispatchDecision(isActionUp = false, keyCode = 19))
        assertEquals(false, state.preDispatchDecision(isActionUp = false, keyCode = 23))
        assertEquals(false, state.preDispatchDecision(isActionUp = false, keyCode = 4))

        // Still active until all nested gates close; never underflows below 0.
        state.setImeEditingGateActive(false)
        assertTrue(state.isImeEditingActive)
        state.setImeEditingGateActive(false)
        assertFalse(state.isImeEditingActive)
        state.setImeEditingGateActive(false)
        assertFalse(state.isImeEditingActive)
        assertNull(state.preDispatchDecision(isActionUp = false, keyCode = 23))
    }
}
