package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.tailscale.TailscaleRepository
import kotlinx.coroutines.runBlocking
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * [SocketFactory] that routes Tailscale addresses (`100.64.0.0/10`, `.ts.net`, known Tailscale
 * peers) through Nuvio's local authenticated SOCKS5 proxy, and transparently falls back to
 * Tailscale when a direct LAN connection fails (e.g., via a Tailscale subnet router).
 */
internal class TailscaleAwareSocketFactory(
    private val socksEndpointProvider: () -> Pair<Int, String>? = { TailscaleRepository.activeSocksEndpoint() },
    private val isTailscaleHost: (String) -> Boolean = { TailscaleRepository.isTailscaleHost(it) },
    private val directConnectTimeoutMs: Int = 10_000,
    private val socksConnectTimeoutMs: Int = 15_000,
    private val awaitSocksEndpoint: ((String, Long) -> Pair<Int, String>?)? = { host, timeoutMs ->
        runBlocking { TailscaleRepository.awaitSocksEndpoint(host, timeoutMs) }
    },
    private val peerIpResolver: (String) -> String? = { TailscaleRepository.resolvePeerIp(it) },
    private val startupWaitTimeoutMs: Long = 8_000L,
    private val isOverlayHost: (String) -> Boolean = { TailscaleRepository.isTailscaleOverlayHost(it) },
) : SocketFactory() {

    override fun createSocket(): Socket = Socket().apply { tcpNoDelay = true }

    override fun createSocket(host: String, port: Int): Socket =
        connectWithRouting(host, port)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectWithRouting(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        connectWithRouting(host.hostAddress ?: host.hostName, port)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = connectWithRouting(address.hostAddress ?: address.hostName, port)

    internal fun connectSocket(host: String, port: Int): Socket = connectWithRouting(host, port)

    private fun connectWithRouting(host: String, port: Int): Socket {
        var socks = socksEndpointProvider()
        if (isOverlayHost(host)) {
            if (socks == null && awaitSocksEndpoint != null) {
                socks = awaitSocksEndpoint.invoke(host, startupWaitTimeoutMs)
            }
            val effectiveHost = peerIpResolver(host) ?: host
            if (socks != null) {
                return connectViaSocks5(socks.first, socks.second, effectiveHost, port, socksConnectTimeoutMs)
            }
            val directSocket = Socket().apply { tcpNoDelay = true }
            return try {
                directSocket.connect(InetSocketAddress(effectiveHost, port), directConnectTimeoutMs)
                directSocket
            } catch (err: IOException) {
                runCatching { directSocket.close() }
                throw err
            }
        }

        // Non-overlay target (e.g. LAN RFC1918 IP, even if covered by an advertised Tailscale subnet route):
        // probe direct LAN TCP first so LAN SMB never stalls on Tailscale startup or hairpins over SOCKS5.
        // Only use a shorter probe timeout when Tailscale is actually active (socks != null) or the host
        // is a known Tailscale subnet target; plain LAN hosts keep the full directConnectTimeoutMs so
        // sleeping NAS disks have time to spin up and answer TCP SYN.
        val tailscaleTarget = isTailscaleHost(host)
        val effectiveHost = if (tailscaleTarget) peerIpResolver(host) ?: host else host
        val probeTimeoutMs = effectiveDirectProbeTimeoutMs(
            tailscaleTarget = tailscaleTarget,
            socksAvailable = socks != null,
        )
        var directSocket: Socket? = null
        val directErr: IOException = try {
            directSocket = Socket().apply { tcpNoDelay = true }
            directSocket.connect(InetSocketAddress(effectiveHost, port), probeTimeoutMs)
            return directSocket
        } catch (err: IOException) {
            runCatching { directSocket?.close() }
            err
        }

        if (socks == null && awaitSocksEndpoint != null) {
            socks = awaitSocksEndpoint.invoke(host, startupWaitTimeoutMs)
        }
        if (socks != null) {
            val resolvedHost = peerIpResolver(host) ?: effectiveHost
            return try {
                connectViaSocks5(socks.first, socks.second, resolvedHost, port, socksConnectTimeoutMs)
            } catch (socksErr: IOException) {
                socksErr.addSuppressed(directErr)
                throw socksErr
            }
        }
        throw directErr
    }

    internal fun effectiveDirectProbeTimeoutMs(
        tailscaleTarget: Boolean,
        socksAvailable: Boolean,
    ): Int = if (socksAvailable || tailscaleTarget) {
        minOf(directConnectTimeoutMs, 2_500)
    } else {
        directConnectTimeoutMs
    }

    internal companion object {
        fun connectViaSocks5(
            proxyPort: Int,
            authToken: String,
            targetHost: String,
            targetPort: Int,
            connectTimeoutMs: Int = 10_000,
        ): Socket {
            val hostBytes = targetHost.trim().encodeToByteArray()
            require(hostBytes.size in 1..255) { "Invalid SOCKS5 target host length" }
            val tokenBytes = authToken.encodeToByteArray()
            val userBytes = "nuvio".encodeToByteArray()
            require(tokenBytes.size in 1..255) { "Invalid SOCKS5 auth token length" }

            val socket = Socket().apply { tcpNoDelay = true }
            try {
                socket.connect(InetSocketAddress("127.0.0.1", proxyPort), connectTimeoutMs)
                socket.soTimeout = connectTimeoutMs
                val out = socket.getOutputStream()
                val input = socket.getInputStream()

                // 1. SOCKS5 Greeting: offer Username/Password auth (0x02)
                out.write(byteArrayOf(0x05, 0x01, 0x02))
                out.flush()
                val greetingResp = readExact(input, 2)
                if (greetingResp[0] != 0x05.toByte() || greetingResp[1] != 0x02.toByte()) {
                    throw IOException("SOCKS5 proxy rejected authentication method")
                }

                // 2. RFC 1929 Username/Password subnegotiation
                val authBuf = ByteArray(3 + userBytes.size + tokenBytes.size)
                authBuf[0] = 0x01
                authBuf[1] = userBytes.size.toByte()
                userBytes.copyInto(authBuf, 2)
                authBuf[2 + userBytes.size] = tokenBytes.size.toByte()
                tokenBytes.copyInto(authBuf, 3 + userBytes.size)
                out.write(authBuf)
                out.flush()
                val authResp = readExact(input, 2)
                if (authResp[1] != 0x00.toByte()) {
                    throw IOException("SOCKS5 proxy authentication failed")
                }

                // 3. CONNECT request with ATYP = DOMAINNAME (0x03)
                val connectReq = ByteArray(7 + hostBytes.size)
                connectReq[0] = 0x05
                connectReq[1] = 0x01 // CONNECT
                connectReq[2] = 0x00 // RSV
                connectReq[3] = 0x03 // DOMAINNAME
                connectReq[4] = hostBytes.size.toByte()
                hostBytes.copyInto(connectReq, 5)
                connectReq[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
                connectReq[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
                out.write(connectReq)
                out.flush()

                val replyHeader = readExact(input, 4)
                if (replyHeader[0] != 0x05.toByte() || replyHeader[1] != 0x00.toByte()) {
                    throw IOException("SOCKS5 CONNECT failed with status ${replyHeader[1].toInt() and 0xFF}")
                }
                when (replyHeader[3].toInt() and 0xFF) {
                    0x01 -> readExact(input, 4 + 2)
                    0x04 -> readExact(input, 16 + 2)
                    0x03 -> {
                        val len = readExact(input, 1)[0].toInt() and 0xFF
                        readExact(input, len + 2)
                    }
                    else -> throw IOException("Unsupported SOCKS5 reply ATYP")
                }
                socket.soTimeout = 0
                return socket
            } catch (error: Throwable) {
                runCatching { socket.close() }
                if (error is IOException) throw error
                throw IOException(error.message ?: "SOCKS5 connection error", error)
            }
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(buf, offset, count - offset)
                if (read < 0) throw EOFException("Unexpected EOF from SOCKS5 proxy")
                offset += read
            }
            return buf
        }
    }
}
