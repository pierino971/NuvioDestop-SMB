package com.nuvio.app.core.diagnostics

import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppDiagnosticsTest {

    @AfterTest
    fun tearDown() {
        AppDiagnostics.clearLogs()
    }

    @Test
    fun `redactSensitive strips credentials from SMB URLs, headers, query params, and JSON`() {
        val raw = """
            Failed connecting to smb://admin:SuperSecret99@192.168.1.50/Media
            Header: Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secretpayload
            Query: https://api.themoviedb.org/3/search?api_key=abc123def&token=tok_98765&password=myPass!
            Body: {"username":"alice","password":"hiddenPassword","token":"tok_json_1"}
        """.trimIndent()

        val redacted = AppDiagnostics.redactSensitive(raw)

        assertFalse("SuperSecret99" in redacted, "SMB password must be redacted")
        assertFalse("admin:SuperSecret99" in redacted, "SMB credentials must be redacted")
        assertTrue("smb://***:***@192.168.1.50/Media" in redacted)
        assertFalse("eyJhbGciOiJIUzI1NiJ9" in redacted, "Bearer token must be redacted")
        assertFalse("abc123def" in redacted, "api_key must be redacted")
        assertFalse("tok_98765" in redacted, "token query param must be redacted")
        assertFalse("myPass!" in redacted, "password query param must be redacted")
        assertFalse("hiddenPassword" in redacted, "JSON password must be redacted")
        assertFalse("tok_json_1" in redacted, "JSON token must be redacted")
    }

    @Test
    fun `recordError keeps bounded ring buffer and redacts stored messages`() {
        AppDiagnostics.clearLogs()
        repeat(50) { idx ->
            AppDiagnostics.recordError(
                tag = "TestTag",
                message = "Error #$idx password=secret$idx",
            )
        }

        val entries = AppDiagnostics.recentErrors.value
        assertEquals(40, entries.size)
        assertTrue(entries.first().message.contains("Error #49"))
        assertFalse(entries.any { "secret" in it.message })
    }

    @Test
    fun `userMessageFor produces readable messages for OOM and ServerException`() {
        val oomMsg = AppDiagnostics.userMessageFor(OutOfMemoryError("Java heap space"), "Fallback")
        assertTrue(oomMsg.contains("Low memory", ignoreCase = true))

        val srvMsg = AppDiagnostics.userMessageFor(
            ServerException(ServerFailure.UNREACHABLE, "Cannot reach smb://user:pass@10.0.0.5/Share"),
            "Fallback",
        )
        assertFalse("user:pass" in srvMsg)
        assertTrue("10.0.0.5/Share" in srvMsg)
    }
}
