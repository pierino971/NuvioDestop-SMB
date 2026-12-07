package com.nuvio.app.features.servers.smb

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.nuvio.app.features.servers.ServerFailure
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbHttpStreamServerTest {
    private val server = SmbHttpStreamServer()

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun servesFullGetHeadAndAllByteRangeForms() {
        val payload = ByteArray(100_000) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val handle = server.register("conn-1", "Movie 4K.mkv", ByteArraySource(payload))

        // Full GET -> 200 OK
        val full = request(handle.url, method = "GET")
        assertEquals(200, full.status)
        assertEquals("bytes", full.headers["Accept-Ranges"])
        assertEquals("video/x-matroska", full.headers["Content-Type"])
        assertEquals(payload.size.toString(), full.headers["Content-Length"])
        assertContentEquals(payload, full.body)

        // HEAD -> 200 OK with full Content-Length and empty body
        val head = request(handle.url, method = "HEAD")
        assertEquals(200, head.status)
        assertEquals(payload.size.toString(), head.headers["Content-Length"])
        assertEquals(0, head.body.size)

        // Range start-end -> 206 Partial Content
        val mid = request(handle.url, range = "bytes=4096-12287")
        assertEquals(206, mid.status)
        assertEquals("bytes 4096-12287/100000", mid.headers["Content-Range"])
        assertEquals("8192", mid.headers["Content-Length"])
        assertContentEquals(payload.copyOfRange(4096, 12288), mid.body)

        // Open-ended range -> 206 to EOF
        val openEnded = request(handle.url, range = "bytes=99500-")
        assertEquals(206, openEnded.status)
        assertEquals("bytes 99500-99999/100000", openEnded.headers["Content-Range"])
        assertContentEquals(payload.copyOfRange(99500, 100_000), openEnded.body)

        // Suffix range -> last 512 bytes
        val suffix = request(handle.url, range = "bytes=-512")
        assertEquals(206, suffix.status)
        assertEquals("bytes 99488-99999/100000", suffix.headers["Content-Range"])
        assertContentEquals(payload.copyOfRange(99488, 100_000), suffix.body)

        // Clamped end range -> clamped to totalSize - 1
        val clamped = request(handle.url, range = "bytes=99900-9999999")
        assertEquals(206, clamped.status)
        assertEquals("bytes 99900-99999/100000", clamped.headers["Content-Range"])
        assertContentEquals(payload.copyOfRange(99900, 100_000), clamped.body)

        // Out-of-bounds range -> 416
        val invalid = request(handle.url, range = "bytes=200000-200100")
        assertEquals(416, invalid.status)
        assertEquals("bytes */100000", invalid.headers["Content-Range"])

        // Unsupported method -> 405
        val post = request(handle.url, method = "POST")
        assertEquals(405, post.status)
    }

    @Test
    fun servesConcurrentRangeRequestsWithoutCorruption() {
        val payload = ByteArray(1_048_576) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val handle = server.register("conn-concurrent", "remux.mkv", ByteArraySource(payload))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val ranges = listOf(
                0 to 65_535,
                262_144 to 524_287,
                524_288 to 786_431,
                900_000 to 1_048_575,
            )
            val futures = ranges.map { (start, end) ->
                pool.submit(
                    Callable {
                        val res = request(handle.url, range = "bytes=$start-$end")
                        assertEquals(206, res.status)
                        assertContentEquals(payload.copyOfRange(start, end + 1), res.body)
                    },
                )
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun enforcesTokenLifecycleAndConnectionCleanup() {
        val data = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello\n".toByteArray()
        val conn1 = server.register("conn-1", "movie.en.vtt", ByteArraySource(data))
        val conn2 = server.register("conn-2", "other.srt", ByteArraySource(data))

        val subResp = request(conn1.url)
        assertEquals(200, subResp.status)
        assertTrue(subResp.headers["Content-Type"].orEmpty().startsWith("text/vtt"))

        // Unknown token -> 404
        val badUrl = conn1.url.replace(conn1.token, "00000000000000000000000000000000")
        assertEquals(404, request(badUrl).status)

        // Unregister conn-1 -> 404 for conn-1, still 200 for conn-2
        server.unregisterConnection("conn-1")
        assertEquals(404, request(conn1.url).status)
        assertEquals(200, request(conn2.url).status)
    }

    @Test
    fun parsesByteRangeEdgeCasesAndDesktopTransportHelpers() {
        assertNull(SmbHttpStreamServer.parseByteRange("bytes=0-10", 0L))
        assertNull(SmbHttpStreamServer.parseByteRange("items=0-10", 100L))
        assertNull(SmbHttpStreamServer.parseByteRange("bytes=50-20", 100L))
        assertNull(SmbHttpStreamServer.parseByteRange("bytes=-0", 100L))
        assertNotNull(SmbHttpStreamServer.parseByteRange("bytes=0-0", 1L))

        assertEquals("Movies\\The Matrix\\matrix.mkv", DesktopSmbTransport.toSmbPath("/Movies/The Matrix/matrix.mkv"))
        assertEquals("", DesktopSmbTransport.toSmbPath("/"))

        assertEquals(ServerFailure.UNREACHABLE, DesktopSmbTransport.mapSmbException(IOException("Connection refused")).failure)
        // Wrapped transport/timeout exceptions inside RuntimeException/SMBRuntimeException must still map to UNREACHABLE
        assertEquals(
            ServerFailure.UNREACHABLE,
            DesktopSmbTransport.mapSmbException(
                com.hierynomus.smbj.common.SMBRuntimeException(IOException("Socket closed")),
            ).failure,
        )
        assertEquals(
            ServerFailure.UNREACHABLE,
            DesktopSmbTransport.mapSmbException(
                SMBRuntimeException(java.util.concurrent.TimeoutException("Timed out")),
            ).failure,
        )
    }

    @Test
    fun shutdownDoesNotEagerlyInitializeUnusedSmbClientOrBackend() {
        var clientFactoryCalled = false
        val transport = DesktopSmbTransport(
            clientFactory = {
                clientFactoryCalled = true
                error("SMBClient must not be initialized during shutdown")
            },
        )
        assertFalse(transport.isClientInitialized)
        transport.shutdown()
        assertFalse(transport.isClientInitialized)
        assertFalse(clientFactoryCalled)

        // Closing the platform backend when SMB was never used must not instantiate DesktopSmbTransport
        val wasInitialized = SmbPlatformBackend.isTransportInitialized
        SmbPlatformBackend.shutdown()
        assertEquals(wasInitialized, SmbPlatformBackend.isTransportInitialized)
        assertFalse(wasInitialized, "SmbPlatformBackend transport should remain uninitialized during unit tests")
    }

    @Test
    fun guestAuthenticationFallsBackToAnonymousOnWrappedSmbApiExceptionUnlessUnreachable() {
        val guestCreds = SmbCredentials.fromInputs(username = "", password = "")

        // Wrapped SMBRuntimeException(SMBApiException(STATUS_LOGON_FAILURE)) falls back to anonymous
        val attemptedWrapped = mutableListOf<String>()
        val wrappedResult = DesktopSmbTransport.authenticateWithFallback(guestCreds) { ctx ->
            attemptedWrapped += if (ctx.isGuest) "guest" else if (ctx.isAnonymous) "anonymous" else ctx.username
            if (ctx.isGuest) {
                throw SMBRuntimeException(
                    SMBApiException(
                        NtStatus.STATUS_LOGON_FAILURE.value,
                        SMB2MessageCommandCode.SMB2_SESSION_SETUP,
                        "Guest disabled",
                        null,
                    ),
                )
            }
            "anon-session"
        }
        assertEquals("anon-session", wrappedResult)
        assertEquals(listOf("guest", "anonymous"), attemptedWrapped)

        // Unreachable transport error does NOT retry anonymous
        val attemptedUnreachable = mutableListOf<String>()
        assertFailsWith<SMBRuntimeException> {
            DesktopSmbTransport.authenticateWithFallback(guestCreds) { ctx ->
                attemptedUnreachable += if (ctx.isGuest) "guest" else "anonymous"
                throw SMBRuntimeException(IOException("Connection reset"))
            }
        }
        assertEquals(listOf("guest"), attemptedUnreachable)

        // Cancellation / thread interruption MUST propagate without retrying anonymous
        val attemptedCancel = mutableListOf<String>()
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            DesktopSmbTransport.authenticateWithFallback(guestCreds) { ctx ->
                attemptedCancel += if (ctx.isGuest) "guest" else "anonymous"
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }
        assertEquals(listOf("guest"), attemptedCancel)

        val attemptedInterrupt = mutableListOf<String>()
        assertFailsWith<InterruptedException> {
            DesktopSmbTransport.authenticateWithFallback(guestCreds) { ctx ->
                attemptedInterrupt += if (ctx.isGuest) "guest" else "anonymous"
                throw InterruptedException("interrupted")
            }
        }
        assertEquals(listOf("guest"), attemptedInterrupt)

        // Authenticated user credentials are passed directly without guest/anonymous fallback
        val userCreds = SmbCredentials.fromInputs(username = "HOME\\alice", password = "secret")
        var capturedAuth: AuthenticationContext? = null
        val userResult = DesktopSmbTransport.authenticateWithFallback(userCreds) { ctx ->
            capturedAuth = ctx
            "user-session"
        }
        assertEquals("user-session", userResult)
        assertEquals("alice", capturedAuth?.username)
        assertEquals("HOME", capturedAuth?.domain)
    }

    @Test
    fun retriesTransientZeroByteReadWithoutTruncatingResponse() {
        val payload = ByteArray(128 * 1024) { idx -> ((idx * 13 + 5) and 0xFF).toByte() }
        var injectedZeroOnce = false
        var callsAtZeroOffset = 0
        val flakySource = object : SmbRandomAccessSource {
            override fun sizeBytes(): Long = payload.size.toLong()
            override fun openReader(): SmbByteReader = object : SmbByteReader {
                override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                    if (offset >= payload.size) return -1
                    if (offset == 32_768L && !injectedZeroOnce) {
                        injectedZeroOnce = true
                        callsAtZeroOffset++
                        return 0
                    }
                    if (offset == 32_768L) {
                        callsAtZeroOffset++
                    }
                    val available = minOf(payload.size - offset.toInt(), length, 32_768)
                    System.arraycopy(payload, offset.toInt(), buffer, 0, available)
                    return available
                }

                override fun close() = Unit
            }
        }

        val handle = server.register("conn-flaky", "flaky.mkv", flakySource)
        val res = request(handle.url)
        assertEquals(200, res.status)
        assertContentEquals(payload, res.body)
        assertEquals(2, callsAtZeroOffset, "Should retry once after transient 0-byte read")
    }

    private data class HttpResult(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun request(
        url: String,
        method: String = "GET",
        range: String? = null,
    ): HttpResult {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        if (range != null) conn.setRequestProperty("Range", range)
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.use { it.readBytes() } ?: ByteArray(0)
        val headers = conn.headerFields
            .filterKeys { it != null }
            .mapValues { it.value.firstOrNull().orEmpty() }
        conn.disconnect()
        return HttpResult(status, headers, body)
    }

    private class ByteArraySource(private val bytes: ByteArray) : SmbRandomAccessSource {
        override fun sizeBytes(): Long = bytes.size.toLong()

        override fun openReader(): SmbByteReader = object : SmbByteReader {
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                if (offset >= bytes.size) return -1
                val available = (bytes.size - offset.toInt()).coerceAtMost(length)
                System.arraycopy(bytes, offset.toInt(), buffer, 0, available)
                return available
            }

            override fun close() = Unit
        }
    }
}
