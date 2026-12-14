package com.nuvio.app.features.player

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PlayerSettingsDeviceLocalSyncTest {
    private val originalHdmiPassthrough = PlayerSettingsStorage.loadHdmiPassthroughEnabled()
    private val originalAutoFrameRate = PlayerSettingsStorage.loadAutoFrameRateEnabled()

    @AfterTest
    fun tearDown() {
        originalHdmiPassthrough?.let(PlayerSettingsStorage::saveHdmiPassthroughEnabled)
        originalAutoFrameRate?.let(PlayerSettingsStorage::saveAutoFrameRateEnabled)
    }

    @Test
    fun hdmiPassthroughAndAutoFrameRateAreExcludedFromCloudSync() {
        PlayerSettingsStorage.saveHdmiPassthroughEnabled(false)
        PlayerSettingsStorage.saveAutoFrameRateEnabled(true)

        val exported = PlayerSettingsStorage.exportToSyncPayload()
        assertFalse(
            exported.containsKey("hdmi_passthrough_enabled"),
            "hdmi_passthrough_enabled must stay device-local and never export to cloud sync",
        )
        assertFalse(
            exported.containsKey("auto_frame_rate_enabled"),
            "auto_frame_rate_enabled must stay device-local and never export to cloud sync",
        )

        // Applying a remote sync payload attempting to flip both keys must NOT clobber local values.
        PlayerSettingsStorage.replaceFromSyncPayload(
            buildJsonObject {
                put("hdmi_passthrough_enabled", JsonPrimitive(true))
                put("auto_frame_rate_enabled", JsonPrimitive(false))
            },
        )
        assertEquals(false, PlayerSettingsStorage.loadHdmiPassthroughEnabled())
        assertEquals(true, PlayerSettingsStorage.loadAutoFrameRateEnabled())
    }
}
