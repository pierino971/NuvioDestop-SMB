package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.AUDIO_DELAY_MAX_MS
import com.nuvio.app.features.player.AUDIO_DELAY_MIN_MS
import com.nuvio.app.features.player.normalizeDesktopAudioOutputKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopAudioDelayTest {

    @Test
    fun normalizesDesktopAudioOutputKeyWithFallback() {
        assertEquals("desktop:default", normalizeDesktopAudioOutputKey(null))
        assertEquals("desktop:default", normalizeDesktopAudioOutputKey(""))
        assertEquals("desktop:default", normalizeDesktopAudioOutputKey("auto"))
        assertEquals("desktop:default", normalizeDesktopAudioOutputKey("AUTO"))
        assertEquals(
            "desktop:coreaudio/builtinspeakerdevice",
            normalizeDesktopAudioOutputKey("coreaudio/BuiltInSpeakerDevice"),
        )
        assertEquals(
            "desktop:wasapi/hdmi_output",
            normalizeDesktopAudioOutputKey("  wasapi/HDMI Output!  "),
        )
    }

    @Test
    fun nativePlayerControllerSupportsAudioDelayClampsAndReplaysPendingOnAttach() {
        val appliedCalls = mutableListOf<Pair<Long, Int>>()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, _, _, _, _, _, _, _, _, _ -> error("nativeCreate must not run") },
            nativeDispose = {},
            nativeSeekTo = { _, _ -> },
            nativeSetAudioDelayMs = { handle, delayMs ->
                appliedCalls += handle to delayMs
            },
        )

        assertTrue(controller.supportsAudioDelay)

        // Setting audio delay before attach stores clamped pending value without calling native bridge
        controller.setAudioDelayMs(AUDIO_DELAY_MAX_MS + 5_000)
        assertTrue(appliedCalls.isEmpty())

        // Once native handle is attached, applyPendingAudioSettings replays the clamped pending value
        controller.setNativeHandleForTest(42L)
        controller.applyPendingAudioSettings()
        assertEquals(listOf(42L to AUDIO_DELAY_MAX_MS), appliedCalls)

        // Live updates clamp and forward directly to the native bridge
        controller.setAudioDelayMs(AUDIO_DELAY_MIN_MS - 1_000)
        controller.setAudioDelayMs(-75)
        assertEquals(
            listOf(
                42L to AUDIO_DELAY_MAX_MS,
                42L to AUDIO_DELAY_MIN_MS,
                42L to -75,
            ),
            appliedCalls,
        )

        controller.dispose()
    }

    @Test
    fun disposingOlderControllerDoesNotClobberNewerActiveAudioDevice() {
        val older = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, _, _, _, _, _, _, _, _, _ -> error("nativeCreate must not run") },
            nativeDispose = {},
            nativeSeekTo = { _, _ -> },
            nativeSetAudioDelayMs = { _, _ -> },
            nativeStringProperty = { _, prop ->
                if (prop == "audio-device") "coreaudio/OldSpeaker" else ""
            },
        )
        val newer = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, _, _, _, _, _, _, _, _, _ -> error("nativeCreate must not run") },
            nativeDispose = {},
            nativeSeekTo = { _, _ -> },
            nativeSetAudioDelayMs = { _, _ -> },
            nativeStringProperty = { _, prop ->
                if (prop == "audio-device") "coreaudio/HdmiReceiver" else ""
            },
        )

        older.refreshActiveAudioDevice(1L)
        assertEquals("coreaudio/OldSpeaker", NativePlayerController.activeAudioDeviceFlow.value)

        newer.refreshActiveAudioDevice(2L)
        assertEquals("coreaudio/HdmiReceiver", NativePlayerController.activeAudioDeviceFlow.value)

        // Disposing the older controller after the newer one took ownership must preserve the newer device.
        older.dispose()
        assertEquals("coreaudio/HdmiReceiver", NativePlayerController.activeAudioDeviceFlow.value)

        // Disposing the current owner clears the active device flow.
        newer.dispose()
        assertNull(NativePlayerController.activeAudioDeviceFlow.value)
    }
}

private fun NativePlayerController.setNativeHandleForTest(value: Long) {
    javaClass.getDeclaredField("handle").also { field ->
        field.isAccessible = true
        field.setLong(this, value)
    }
}
