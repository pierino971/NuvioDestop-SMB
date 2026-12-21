package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.tailscale.isTailscaleHost
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

class TailscaleAwareSocketFactoryTest {
    @Test
    fun routesTailscaleHostsViaAuthenticatedSocks5AndDirectHostsDirectly() {
        val proxyAccepted = mutableListOf<String>()
        val proxyServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val proxyThread = thread(isDaemon = true) {
            while (!proxyServer.isClosed) {
                val client = runCatching { proxyServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val inp = sock.getInputStream()
                        val out = sock.getOutputStream()
                        // Greeting: ver + nmethods + methods
                        val greet = readExact(inp, 3)
                        assertEquals(0x05, greet[0].toInt() and 0xFF)
                        assertEquals(0x02, greet[2].toInt() and 0xFF)
                        out.write(byteArrayOf(0x05, 0x02))
                        out.flush()

                        // User/Pass auth
                        val authHdr = readExact(inp, 2)
                        val uLen = authHdr[1].toInt() and 0xFF
                        val user = readExact(inp, uLen).decodeToString()
                        val pLen = inp.read()
                        val pass = readExact(inp, pLen).decodeToString()
                        assertEquals("nuvio", user)
                        assertEquals("tok-secret", pass)
                        out.write(byteArrayOf(0x01, 0x00))
                        out.flush()

                        // CONNECT ATYP=0x03
                        val reqHdr = readExact(inp, 4)
                        assertEquals(0x01, reqHdr[1].toInt() and 0xFF)
                        assertEquals(0x03, reqHdr[3].toInt() and 0xFF)
                        val hostLen = inp.read()
                        val host = readExact(inp, hostLen).decodeToString()
                        val portBytes = readExact(inp, 2)
                        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                        synchronized(proxyAccepted) { proxyAccepted += "$host:$port" }

                        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                        out.write("PROXY".encodeToByteArray())
                        out.flush()
                    }
                }
            }
        }

        val directServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val directThread = thread(isDaemon = true) {
            while (!directServer.isClosed) {
                val client = runCatching { directServer.accept() }.getOrNull() ?: break
                client.use {
                    it.getOutputStream().write("DIRECT".encodeToByteArray())
                    it.getOutputStream().flush()
                }
            }
        }

        try {
            val factory = TailscaleAwareSocketFactory(
                socksEndpointProvider = { proxyServer.localPort to "tok-secret" },
                isTailscaleHost = { isTailscaleHost(it) },
                directConnectTimeoutMs = 500,
            )

            // 1. Tailscale IP must route through SOCKS5 with TCP_NODELAY enabled (eliminates 40ms Nagle stalls)
            factory.createSocket("100.64.10.2", 445).use { sock ->
                assertEquals(true, sock.tcpNoDelay, "SOCKS5 socket must enable tcpNoDelay")
                val banner = sock.getInputStream().readAllBytes().decodeToString()
                assertEquals("PROXY", banner)
            }

            // 2. Reachable direct LAN socket connects directly with TCP_NODELAY enabled
            factory.createSocket("127.0.0.1", directServer.localPort).use { sock ->
                assertEquals(true, sock.tcpNoDelay, "Direct LAN socket must enable tcpNoDelay")
                val banner = sock.getInputStream().readAllBytes().decodeToString()
                assertEquals("DIRECT", banner)
            }

            // 3. Unreachable non-Tailscale address falls back through SOCKS5 (subnet router support)
            val unusedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            factory.createSocket("127.0.0.1", unusedPort).use { sock ->
                val banner = sock.getInputStream().readAllBytes().decodeToString()
                assertEquals("PROXY", banner)
            }

            assertEquals(listOf("100.64.10.2:445", "127.0.0.1:$unusedPort"), proxyAccepted)
        } finally {
            runCatching { proxyServer.close() }
            runCatching { directServer.close() }
            proxyThread.join(1_000)
            directThread.join(1_000)
        }
    }

    @Test
    fun subnetRouteLanTargetProbesDirectFirstWithoutAwaitingTailscaleAndFallsBackToSocksOnFailure() {
        val proxyAccepted = mutableListOf<String>()
        val proxyServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val proxyThread = thread(isDaemon = true) {
            while (!proxyServer.isClosed) {
                val client = runCatching { proxyServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val inp = sock.getInputStream()
                        val out = sock.getOutputStream()
                        readExact(inp, 3)
                        out.write(byteArrayOf(0x05, 0x02))
                        out.flush()
                        val authHdr = readExact(inp, 2)
                        readExact(inp, authHdr[1].toInt() and 0xFF)
                        val pLen = inp.read()
                        readExact(inp, pLen)
                        out.write(byteArrayOf(0x01, 0x00))
                        out.flush()
                        readExact(inp, 4)
                        val hostLen = inp.read()
                        val host = readExact(inp, hostLen).decodeToString()
                        val portBytes = readExact(inp, 2)
                        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                        synchronized(proxyAccepted) { proxyAccepted += "$host:$port" }
                        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                        out.write("PROXY".encodeToByteArray())
                        out.flush()
                    }
                }
            }
        }

        val directServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val directThread = thread(isDaemon = true) {
            while (!directServer.isClosed) {
                val client = runCatching { directServer.accept() }.getOrNull() ?: break
                client.use {
                    it.getOutputStream().write("DIRECT".encodeToByteArray())
                    it.getOutputStream().flush()
                }
            }
        }

        try {
            var awaitCalls = 0
            // Simulate a Tailscale subnet route matching 127.0.0.1 (isTailscaleHost = true, isOverlayHost = false)
            // while Tailscale SOCKS5 is NOT yet started (socksEndpointProvider returns null).
            val factory = TailscaleAwareSocketFactory(
                socksEndpointProvider = { null },
                isTailscaleHost = { it == "127.0.0.1" || isTailscaleHost(it) },
                isOverlayHost = { it.startsWith("100.") },
                awaitSocksEndpoint = { _, _ ->
                    awaitCalls++
                    proxyServer.localPort to "tok-secret"
                },
                directConnectTimeoutMs = 500,
            )

            // 1. Reachable LAN/subnet-route host connects directly WITHOUT calling awaitSocksEndpoint or hairpinning!
            factory.createSocket("127.0.0.1", directServer.localPort).use { sock ->
                val banner = sock.getInputStream().readAllBytes().decodeToString()
                assertEquals("DIRECT", banner)
            }
            assertEquals(0, awaitCalls)
            assertEquals(emptyList(), proxyAccepted)

            // 2. Unreachable subnet-route host falls back to awaitSocksEndpoint + SOCKS5
            val unusedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            factory.createSocket("127.0.0.1", unusedPort).use { sock ->
                val banner = sock.getInputStream().readAllBytes().decodeToString()
                assertEquals("PROXY", banner)
            }
            assertEquals(1, awaitCalls)

            // 3. Overlay host (100.x) calls awaitSocksEndpoint upfront and connects straight via SOCKS5
            factory.createSocket("100.64.10.2", 445).use { sock ->
                val banner = sock.getInputStream().readAllBytes().decodeToString()
                assertEquals("PROXY", banner)
            }
            assertEquals(2, awaitCalls)
            assertEquals(listOf("127.0.0.1:$unusedPort", "100.64.10.2:445"), proxyAccepted)
        } finally {
            runCatching { proxyServer.close() }
            runCatching { directServer.close() }
            proxyThread.join(1_000)
            directThread.join(1_000)
        }
    }

    @Test
    fun directLanConnectIsNotClampedWhenTailscaleIsDisconnectedEvenWithAwaitCallback() {
        val factory = TailscaleAwareSocketFactory(
            socksEndpointProvider = { null },
            isTailscaleHost = { false },
            awaitSocksEndpoint = { _, _ -> null },
        )

        // Default direct connect timeout allows sleeping NAS disks to spin up (10s, NOT clamped to 1.5s)
        assertEquals(10_000, factory.effectiveDirectProbeTimeoutMs(tailscaleTarget = false, socksAvailable = false))

        // Active Tailscale SOCKS or known Tailscale subnet target keeps a short LAN probe before SOCKS fallback
        assertEquals(2_500, factory.effectiveDirectProbeTimeoutMs(tailscaleTarget = false, socksAvailable = true))
        assertEquals(2_500, factory.effectiveDirectProbeTimeoutMs(tailscaleTarget = true, socksAvailable = false))
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            check(read >= 0) { "Unexpected EOF" }
            offset += read
        }
        return buf
    }
}
