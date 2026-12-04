package com.nuvio.app.features.cast

import com.nuvio.app.features.servers.smb.TailscaleAwareSocketFactory
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Ephemeral, session-scoped LAN HTTP relay for receivers that cannot directly access local files,
 * loopback servers, Tailscale nodes, authenticated URLs, or converted WebVTT subtitles.
 */
internal class CastMediaHttpServer : CastMediaRelay {
    private val random = SecureRandom()
    private val sessionToken: String = ByteArray(16).apply { random.nextBytes(this) }
        .joinToString("") { "%02x".format(it) }

    private val clientPool = Executors.newCachedThreadPool { r ->
        Thread(r, "NuvioCastRelayWorker").apply { isDaemon = true }
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .socketFactory(TailscaleAwareSocketFactory())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private data class RegisteredSource(
        val url: String,
        val headers: Map<String, String>,
        val contentType: String?,
    )

    private data class RegisteredSubtitle(
        val id: String,
        val sourceUrl: String,
        val headers: Map<String, String>,
    )

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var bindIp: String = "127.0.0.1"
    private var boundPort: Int = 0
    private var primarySource: RegisteredSource? = null
    private val subtitlesByKey = ConcurrentHashMap<String, RegisteredSubtitle>()
    private val convertedVttCache = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    private var running = false

    val baseUrl: String
        get() = "http://$bindIp:$boundPort/cast/$sessionToken"

    val token: String
        get() = sessionToken

    override fun start(targetDeviceHost: String) {
        if (running) return
        val address = selectBindAddress(targetDeviceHost)
        val socket = ServerSocket(0, 64, address)
        serverSocket = socket
        bindIp = address.hostAddress ?: "127.0.0.1"
        boundPort = socket.localPort
        running = true

        acceptThread = thread(name = "NuvioCastRelayAccept", isDaemon = true) {
            while (running && !socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                clientPool.execute { handleClient(client) }
            }
        }
    }

    override fun registerPrimaryMedia(
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
        contentType: String?,
    ): String {
        primarySource = RegisteredSource(sourceUrl, sourceHeaders, contentType)
        val isHls = sourceUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        return if (isHls) {
            "$baseUrl/hls?u=${urlEncode(sourceUrl)}"
        } else {
            "$baseUrl/media"
        }
    }

    override fun registerSubtitle(
        subtitleId: String,
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
    ): String {
        val safeKey = urlEncode(subtitleId)
        subtitlesByKey[safeKey] = RegisteredSubtitle(subtitleId, sourceUrl, sourceHeaders)
        convertedVttCache.remove(safeKey)
        return "$baseUrl/sub/$safeKey.vtt"
    }

    override fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        primarySource = null
        subtitlesByKey.clear()
        convertedVttCache.clear()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            runCatching {
                val requestLine = readHttpLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawTarget = parts[1]

                val reqHeaders = linkedMapOf<String, String>()
                while (true) {
                    val headerLine = readHttpLine(input) ?: break
                    if (headerLine.isEmpty()) break
                    val colon = headerLine.indexOf(':')
                    if (colon > 0) {
                        reqHeaders[headerLine.substring(0, colon).trim().lowercase()] =
                            headerLine.substring(colon + 1).trim()
                    }
                }

                if (method == "OPTIONS") {
                    writeEmptyResponse(output, 204, "No Content")
                    return
                }

                if (method != "GET" && method != "HEAD") {
                    writeEmptyResponse(output, 405, "Method Not Allowed")
                    return
                }

                val pathOnly = rawTarget.substringBefore('?')
                val query = rawTarget.substringAfter('?', "")
                val prefix = "/cast/$sessionToken"
                if (!pathOnly.startsWith(prefix)) {
                    writeEmptyResponse(output, 403, "Forbidden")
                    return
                }
                val subPath = pathOnly.removePrefix(prefix)

                when {
                    subPath == "/media" -> {
                        val primary = primarySource ?: return writeEmptyResponse(output, 404, "Not Found")
                        serveSource(method == "HEAD", primary.url, primary.headers, primary.contentType, reqHeaders, output)
                    }
                    subPath == "/hls" -> {
                        val primary = primarySource ?: return writeEmptyResponse(output, 404, "Not Found")
                        val encodedTarget = extractQueryParam(query, "u") ?: primary.url
                        val targetUrl = urlDecode(encodedTarget)
                        serveHlsOrSegment(method == "HEAD", targetUrl, primary.headers, reqHeaders, output)
                    }
                    subPath.startsWith("/sub/") && subPath.endsWith(".vtt") -> {
                        val key = subPath.removePrefix("/sub/").removeSuffix(".vtt")
                        val sub = subtitlesByKey[key] ?: return writeEmptyResponse(output, 404, "Not Found")
                        serveSubtitleVtt(method == "HEAD", key, sub, output)
                    }
                    else -> writeEmptyResponse(output, 404, "Not Found")
                }
            }.onFailure {
                writeEmptyResponse(output, 500, "Internal Relay Error")
            }
        }
    }

    private fun serveSubtitleVtt(
        headOnly: Boolean,
        cacheKey: String,
        sub: RegisteredSubtitle,
        output: OutputStream,
    ) {
        val vttBytes = convertedVttCache[cacheKey] ?: run {
            val rawBytes = readSubtitleBytes(sub.sourceUrl, sub.headers)
                ?: return writeEmptyResponse(output, 502, "Subtitle Fetch Failed")
            val converted = CastSubtitleConverter.toWebVtt(rawBytes, sub.sourceUrl).toByteArray(Charsets.UTF_8)
            convertedVttCache[cacheKey] = converted
            converted
        }
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            appendCommonCorsDlnaHeaders("text/vtt; charset=utf-8")
            append("Content-Length: ").append(vttBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(vttBytes)
        }
        output.flush()
    }

    private fun serveHlsOrSegment(
        headOnly: Boolean,
        targetUrl: String,
        sourceHeaders: Map<String, String>,
        reqHeaders: Map<String, String>,
        output: OutputStream,
    ) {
        if (!targetUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
            serveSource(headOnly, targetUrl, sourceHeaders, null, reqHeaders, output)
            return
        }
        val reqBuilder = Request.Builder().url(targetUrl).get()
        applyCustomHeaders(reqBuilder, sourceHeaders)
        val playlistText = runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull() ?: return writeEmptyResponse(output, 502, "Upstream HLS Error")

        val rewritten = CastHlsRewriter.rewritePlaylist(playlistText, targetUrl) { resolved ->
            "$baseUrl/hls?u=${urlEncode(resolved)}"
        }.toByteArray(Charsets.UTF_8)

        val respHeaders = buildString {
            append("HTTP/1.1 200 OK\r\n")
            appendCommonCorsDlnaHeaders("application/vnd.apple.mpegurl")
            append("Content-Length: ").append(rewritten.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(respHeaders.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(rewritten)
        }
        output.flush()
    }

    private fun serveSource(
        headOnly: Boolean,
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
        explicitMime: String?,
        reqHeaders: Map<String, String>,
        output: OutputStream,
    ) {
        if (sourceUrl.startsWith("file:", ignoreCase = true) || (!sourceUrl.contains("://") && File(sourceUrl).exists())) {
            val filePath = if (sourceUrl.startsWith("file:", ignoreCase = true)) {
                File(java.net.URI(sourceUrl))
            } else {
                File(sourceUrl)
            }
            serveLocalFile(headOnly, filePath, explicitMime, reqHeaders["range"], output)
            return
        }

        val reqBuilder = Request.Builder().url(sourceUrl)
        if (headOnly) reqBuilder.head() else reqBuilder.get()
        applyCustomHeaders(reqBuilder, sourceHeaders)
        reqHeaders["range"]?.let { reqBuilder.header("Range", it) }

        val response = runCatching { httpClient.newCall(reqBuilder.build()).execute() }.getOrElse {
            writeEmptyResponse(output, 502, "Upstream Error")
            return
        }
        response.use { upstream ->
            val mime = explicitMime
                ?: upstream.header("Content-Type")
                ?: guessMimeFromUrl(sourceUrl)
            val statusCode = upstream.code
            val statusMsg = upstream.message.ifBlank { "OK" }
            val respHeaders = buildString {
                append("HTTP/1.1 ").append(statusCode).append(' ').append(statusMsg).append("\r\n")
                appendCommonCorsDlnaHeaders(mime)
                upstream.header("Accept-Ranges")?.let { append("Accept-Ranges: ").append(it).append("\r\n") }
                    ?: append("Accept-Ranges: bytes\r\n")
                upstream.header("Content-Range")?.let { append("Content-Range: ").append(it).append("\r\n") }
                upstream.header("Content-Length")?.let { append("Content-Length: ").append(it).append("\r\n") }
                append("Connection: close\r\n\r\n")
            }
            output.write(respHeaders.toByteArray(Charsets.UTF_8))
            if (!headOnly) {
                upstream.body?.byteStream()?.use { bodyStream ->
                    copyStream(bodyStream, output)
                }
            }
            output.flush()
        }
    }

    private fun serveLocalFile(
        headOnly: Boolean,
        file: File,
        explicitMime: String?,
        rangeHeader: String?,
        output: OutputStream,
    ) {
        if (!file.exists() || !file.isFile) {
            writeEmptyResponse(output, 404, "File Not Found")
            return
        }
        val fileLen = file.length()
        val mime = explicitMime ?: guessMimeFromUrl(file.name)
        val parsedRange = parseByteRange(rangeHeader, fileLen)
        if (rangeHeader != null && parsedRange == null) {
            val headers = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                appendCommonCorsDlnaHeaders(mime)
                append("Content-Range: bytes */").append(fileLen).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.flush()
            return
        }

        val start = parsedRange?.first ?: 0L
        val end = parsedRange?.second ?: (fileLen - 1L).coerceAtLeast(0L)
        val contentLen = if (fileLen == 0L) 0L else (end - start + 1L)
        val statusLine = if (parsedRange != null) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"

        val headers = buildString {
            append(statusLine).append("\r\n")
            appendCommonCorsDlnaHeaders(mime)
            append("Accept-Ranges: bytes\r\n")
            if (parsedRange != null) {
                append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(fileLen).append("\r\n")
            }
            append("Content-Length: ").append(contentLen).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))

        if (!headOnly && contentLen > 0L) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = contentLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    remaining -= read
                }
            }
        }
        output.flush()
    }

    private fun readSubtitleBytes(sourceUrl: String, headers: Map<String, String>): ByteArray? {
        if (sourceUrl.startsWith("file:", ignoreCase = true)) {
            return runCatching { File(java.net.URI(sourceUrl)).readBytes() }.getOrNull()
        }
        val reqBuilder = Request.Builder().url(sourceUrl).get()
        applyCustomHeaders(reqBuilder, headers)
        return runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        }.getOrNull()
    }

    private fun StringBuilder.appendCommonCorsDlnaHeaders(contentType: String) {
        append("Content-Type: ").append(contentType).append("\r\n")
        append("Access-Control-Allow-Origin: *\r\n")
        append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        append("Access-Control-Allow-Headers: Range, Origin, Content-Type\r\n")
        append("transferMode.dlna.org: Streaming\r\n")
        append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
    }

    private fun writeEmptyResponse(output: OutputStream, code: Int, reason: String) {
        val msg = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        runCatching {
            output.write(msg.toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    private fun applyCustomHeaders(builder: Request.Builder, sourceHeaders: Map<String, String>) {
        val headerBuilder = Headers.Builder()
        sourceHeaders.forEach { (k, v) ->
            if (k.isNotBlank()) headerBuilder.add(k, v)
        }
        sourceHeaders.forEach { (k, v) ->
            if (k.isNotBlank()) builder.header(k, v)
        }
    }

    private fun parseByteRange(rangeHeader: String?, fileLength: Long): Pair<Long, Long>? {
        val raw = rangeHeader?.trim() ?: return null
        if (!raw.startsWith("bytes=", ignoreCase = true)) return null
        val spec = raw.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        if (fileLength <= 0L) return null

        val start: Long
        val end: Long
        if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            start = (fileLength - suffix).coerceAtLeast(0L)
            end = fileLength - 1L
        } else {
            start = startPart.toLongOrNull() ?: return null
            end = if (endPart.isEmpty()) fileLength - 1L else (endPart.toLongOrNull() ?: return null).coerceAtMost(fileLength - 1L)
        }
        if (start < 0L || start > end || start >= fileLength) return null
        return start to end
    }

    private fun selectBindAddress(targetDeviceHost: String): InetAddress {
        val cleanTarget = targetDeviceHost.trim()
        if (cleanTarget == "127.0.0.1" || cleanTarget.equals("localhost", ignoreCase = true)) {
            return InetAddress.getByName("127.0.0.1")
        }
        val targetParts = cleanTarget.split('.')
        val targetBytes = if (targetParts.size == 4) {
            targetParts.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
        } else emptyList()

        val candidates = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
        }.getOrDefault(emptyList())

        if (targetBytes.size == 4) {
            candidates.firstOrNull { addr ->
                val b = addr.address
                (b[0].toInt() and 0xFF) == targetBytes[0] &&
                    (b[1].toInt() and 0xFF) == targetBytes[1] &&
                    (b[2].toInt() and 0xFF) == targetBytes[2]
            }?.let { return it }

            candidates.firstOrNull { addr ->
                val b = addr.address
                (b[0].toInt() and 0xFF) == targetBytes[0] &&
                    (b[1].toInt() and 0xFF) == targetBytes[1]
            }?.let { return it }
        }
        return candidates.firstOrNull { it.isSiteLocalAddress }
            ?: candidates.firstOrNull()
            ?: InetAddress.getByName("127.0.0.1")
    }

    private fun readHttpLine(input: InputStream): String? {
        val bytes = ArrayList<Byte>(64)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) bytes.add(b.toByte())
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (running) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
        }
    }

    private fun extractQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        return query.split('&').firstNotNullOfOrNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == key) pair.substring(idx + 1) else null
        }
    }

    private fun guessMimeFromUrl(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            path.endsWith(".mkv") -> "video/x-matroska"
            path.endsWith(".webm") -> "video/webm"
            path.endsWith(".ts") -> "video/mp2t"
            path.endsWith(".avi") -> "video/x-msvideo"
            path.endsWith(".mov") -> "video/quicktime"
            else -> "video/mp4"
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun urlDecode(value: String): String = URLDecoder.decode(value, "UTF-8")
}
