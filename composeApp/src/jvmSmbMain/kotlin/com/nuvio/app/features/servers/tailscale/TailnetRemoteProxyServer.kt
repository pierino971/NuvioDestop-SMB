package com.nuvio.app.features.servers.tailscale

import co.touchlab.kermit.Logger
import com.nuvio.app.features.servers.smb.TailscaleAwareSocketFactory
import com.nuvio.app.isLowRamDevice
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class TailnetRemoteProxyServer(
    private val socketFactoryProvider: () -> TailscaleAwareSocketFactory = { TailscaleAwareSocketFactory() },
) {
    private val log = Logger.withTag("TailnetRemoteProxy")
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Synchronized
    fun ensureStarted(): Int {
        if (closed.get()) {
            closed.set(false)
            started.set(false)
        }
        val current = serverSocket
        if (started.get() && current != null && !current.isClosed) {
            return current.localPort
        }

        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val workerCount = if (isLowRamDevice) LOW_RAM_WORKER_THREADS else MAX_WORKER_THREADS
        val pool = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "nuvio-tailnet-proxy-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        val acceptor = Thread(
            {
                while (!socket.isClosed && !closed.get()) {
                    try {
                        val client = socket.accept()
                        pool.execute { handleProxyClient(client) }
                    } catch (_: SocketException) {
                        break
                    } catch (error: Throwable) {
                        if (!socket.isClosed && !closed.get()) {
                            log.w(error) { "Tailnet local proxy accept error" }
                        }
                    }
                }
            },
            "nuvio-tailnet-proxy-accept",
        ).apply {
            isDaemon = true
            start()
        }

        serverSocket = socket
        executor = pool
        acceptThread = acceptor
        started.set(true)
        log.i { "Tailnet local proxy listening on 127.0.0.1:${socket.localPort}" }
        return socket.localPort
    }

    @Synchronized
    fun shutdown() {
        closed.set(true)
        started.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        runCatching { executor?.shutdownNow() }
        executor = null
    }

    fun buildPeerProxyUrl(
        peerHost: String,
        servicePort: Int,
        upstreamPathAndQuery: String,
    ): String {
        val localPort = ensureStarted()
        val encodedPeer = urlEncode("${peerHost.trim()}:$servicePort")
        val normalizedPath = if (upstreamPathAndQuery.startsWith('/')) upstreamPathAndQuery else "/$upstreamPathAndQuery"
        return "http://127.0.0.1:$localPort/peer/$encodedPeer$normalizedPath"
    }

    fun httpGet(
        peerHost: String,
        servicePort: Int = TAILNET_SERVICE_PORT,
        pathAndQuery: String,
        timeoutMs: Int = 8_000,
    ): Pair<Int, String> {
        val factory = socketFactoryProvider()
        val upstream = factory.connectSocket(peerHost, servicePort)
        return upstream.use { sock ->
            sock.soTimeout = timeoutMs
            sock.tcpNoDelay = true
            val normalizedPath = if (pathAndQuery.startsWith('/')) pathAndQuery else "/$pathAndQuery"
            val req = buildString {
                append("GET ").append(normalizedPath).append(" HTTP/1.1\r\n")
                append("Host: ").append(peerHost).append(':').append(servicePort).append("\r\n")
                append("Accept: application/json\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = sock.getOutputStream()
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()

            val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
            val statusLine = readAsciiLine(input) ?: throw EOFException("Empty response from Tailnet peer $peerHost")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 502

            var contentLength = -1L
            var headerCount = 0
            while (headerCount < MAX_HEADER_COUNT) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("content-length", ignoreCase = true)) {
                    contentLength = line.substring(colon + 1).trim().toLongOrNull() ?: -1L
                }
            }

            val bodyOut = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            if (contentLength >= 0L) {
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(remaining, buf.size.toLong()).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read <= 0) break
                    bodyOut.write(buf, 0, read)
                    remaining -= read
                }
            } else {
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    bodyOut.write(buf, 0, read)
                }
            }
            statusCode to bodyOut.toByteArray().decodeToString()
        }
    }

    private fun handleProxyClient(clientSocket: Socket) {
        clientSocket.use { client ->
            client.soTimeout = 30_000
            client.tcpNoDelay = true
            val clientIn = BufferedInputStream(client.getInputStream(), 8192)
            val clientOut = BufferedOutputStream(client.getOutputStream(), SOCKET_BUFFER_SIZE)

            val requestLine = readAsciiLine(clientIn) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeError(clientOut, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1]
            if (method != "GET" && method != "HEAD") {
                writeError(clientOut, 405, "Method Not Allowed")
                return
            }

            val clientHeaders = linkedMapOf<String, String>()
            var headerCount = 0
            while (headerCount < MAX_HEADER_COUNT) {
                val line = readAsciiLine(clientIn) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    clientHeaders[key] = value
                }
            }

            val parsedTarget = parseProxyTarget(rawTarget)
            if (parsedTarget == null) {
                writeError(clientOut, 404, "Not Found")
                return
            }
            val (peerHost, peerPort, upstreamPathAndQuery) = parsedTarget

            val upstream = try {
                socketFactoryProvider().connectSocket(peerHost, peerPort)
            } catch (error: Throwable) {
                log.w(error) { "Failed connecting Tailnet proxy to $peerHost:$peerPort" }
                writeError(clientOut, 502, "Bad Gateway")
                return
            }

            upstream.use { peerSock ->
                peerSock.soTimeout = 30_000
                peerSock.tcpNoDelay = true
                val upstreamReq = buildString {
                    append(method).append(' ').append(upstreamPathAndQuery).append(" HTTP/1.1\r\n")
                    append("Host: ").append(peerHost).append(':').append(peerPort).append("\r\n")
                    clientHeaders["range"]?.let { range ->
                        append("Range: ").append(range).append("\r\n")
                    }
                    append("Accept-Encoding: identity\r\n")
                    append("Connection: close\r\n\r\n")
                }
                val peerOut = peerSock.getOutputStream()
                peerOut.write(upstreamReq.toByteArray(Charsets.US_ASCII))
                peerOut.flush()

                val peerIn = BufferedInputStream(peerSock.getInputStream(), SOCKET_BUFFER_SIZE)
                val statusLine = readAsciiLine(peerIn)
                if (statusLine == null) {
                    writeError(clientOut, 502, "Bad Gateway")
                    return
                }
                val respHeaders = mutableListOf<String>()
                var respHeaderCount = 0
                while (respHeaderCount < MAX_HEADER_COUNT) {
                    val line = readAsciiLine(peerIn) ?: break
                    if (line.isEmpty()) break
                    respHeaderCount++
                    if (!line.startsWith("connection:", ignoreCase = true)) {
                        respHeaders += line
                    }
                }

                val headerBlock = buildString {
                    append(statusLine).append("\r\n")
                    respHeaders.forEach { append(it).append("\r\n") }
                    append("Connection: close\r\n\r\n")
                }
                clientOut.write(headerBlock.toByteArray(Charsets.US_ASCII))
                clientOut.flush()

                if (method == "HEAD") return

                val buffer = ByteArray(STREAM_CHUNK_SIZE)
                try {
                    while (true) {
                        val read = peerIn.read(buffer)
                        if (read <= 0) break
                        clientOut.write(buffer, 0, read)
                        clientOut.flush()
                    }
                } catch (_: SocketException) {
                } catch (_: EOFException) {
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun parseProxyTarget(rawTarget: String): Triple<String, Int, String>? {
        val trimmed = rawTarget.trimStart('/')
        if (!trimmed.startsWith("peer/")) return null
        val rest = trimmed.removePrefix("peer/")
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val encodedAuthority = rest.substring(0, slash)
        val authority = runCatching {
            URLDecoder.decode(encodedAuthority, StandardCharsets.UTF_8.name())
        }.getOrDefault(encodedAuthority)
        val colon = authority.lastIndexOf(':')
        val host = if (colon > 0) authority.substring(0, colon) else authority
        val port = if (colon > 0) authority.substring(colon + 1).toIntOrNull() ?: TAILNET_SERVICE_PORT else TAILNET_SERVICE_PORT
        if (host.isBlank()) return null
        val pathAndQuery = rest.substring(slash)
        return Triple(host, port, pathAndQuery)
    }

    private fun writeError(output: BufferedOutputStream, code: Int, reason: String) {
        runCatching {
            val header = buildString {
                append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length >= MAX_HEADER_LINE_LENGTH) return sb.toString()
            sb.append(b.toChar())
        }
    }

    companion object {
        private const val MAX_WORKER_THREADS = 12
        private const val LOW_RAM_WORKER_THREADS = 6
        private const val SOCKET_BUFFER_SIZE = 16 * 1024
        private const val STREAM_CHUNK_SIZE = 64 * 1024
        private const val MAX_HEADER_LINE_LENGTH = 8192
        private const val MAX_HEADER_COUNT = 100

        val shared: TailnetRemoteProxyServer by lazy { TailnetRemoteProxyServer() }

        internal fun urlEncode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    }
}
