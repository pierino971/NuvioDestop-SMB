package com.nuvio.app.core.sync.mariadb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MariaDbModelsTest {
    @Test
    fun configValidationAndBridgeDtoMapping() {
        val incomplete = MariaDbConfig(host = " ", database = "nuvio", username = "user")
        assertFalse(incomplete.isConfigured)

        val valid = MariaDbConfig(
            enabled = true,
            host = " db.tailnet.ts.net ",
            port = 3307,
            database = " nuvio_db ",
            username = " admin ",
            password = "secret",
            tlsMode = MariaDbTlsMode.Required,
            useTailscale = true,
        )
        assertTrue(valid.isConfigured)

        val dto = valid.toBridgeDto()
        assertEquals("db.tailnet.ts.net", dto.host)
        assertEquals(3307, dto.port)
        assertEquals("nuvio_db", dto.database)
        assertEquals("admin", dto.username)
        assertEquals("secret", dto.password)
        assertEquals("required", dto.tlsMode)
        assertTrue(dto.useTailscale)
    }

    @Test
    fun invalidPortFallsBackTo3306InBridgeDto() {
        val cfg = MariaDbConfig(
            host = "192.168.1.5",
            port = 0,
            database = "nuvio",
            username = "root",
        )
        assertFalse(cfg.isConfigured)
        assertEquals(3306, cfg.toBridgeDto().port)
    }
}
