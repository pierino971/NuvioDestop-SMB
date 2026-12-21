package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.isDesktop
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal interface SmbByteReader : Closeable {
    fun readAt(offset: Long, buffer: ByteArray, length: Int): Int
}

internal interface SmbRandomAccessSource {
    fun sizeBytes(): Long
    fun openReader(): SmbByteReader
}

internal data class SmbRegisteredStream(
    val token: String,
    val connectionId: String,
    val fileName: String,
    val mimeType: String,
    val source: SmbRandomAccessSource,
)

internal data class HttpByteRange(
    val start: Long,
    val end: Long,
) {
    val length: Long get() = end - start + 1L
}

internal class SmbHttpStreamServer(
    private val artSourceResolver: ((connectionId: String, relativePath: String) -> Pair<String, SmbRandomAccessSource>?)? = null,
) {
    private val log = Logger.withTag("SmbHttpStreamServer")
    private val random = SecureRandom()
    private val streams = ConcurrentHashMap<String, SmbRegisteredStream>()
    private val artSessionToken: String = generateToken()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var prefetchExecutor: ExecutorService? = null

    val port: Int
        get() {
            ensureStarted()
            return serverSocket?.localPort ?: error("SMB HTTP stream server is not running")
        }

    fun buildArtUrl(connectionId: String, relativePath: String): String {
        ensureStarted()
        return SmbArtworkLink.buildUrl(
            port = port,
            connectionId = connectionId,
            relativePath = relativePath,
            sessionToken = artSessionToken,
        )
    }

    fun register(
        connectionId: String,
        fileName: String,
        source: SmbRandomAccessSource,
    ): SmbStreamHandle {
        ensureStarted()
        val token = generateToken()
        val entry = SmbRegisteredStream(
            token = token,
            connectionId = connectionId,
            fileName = fileName,
            mimeType = mimeTypeFor(fileName),
            source = source,
        )
        streams[token] = entry
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return SmbStreamHandle(
            token = token,
            url = "http://127.0.0.1:$port/smb/$token/$encodedName",
        )
    }

    fun unregister(token: String) {
        streams.remove(token)
    }

    fun unregisterConnection(connectionId: String) {
        streams.entries.removeIf { it.value.connectionId == connectionId }
    }

    fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        streams.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        runCatching { executor?.shutdownNow() }
        executor = null
        runCatching { prefetchExecutor?.shutdownNow() }
        prefetchExecutor = null
    }

    @Synchronized
    private fun ensureStarted() {
        if (closed.get()) {
            closed.set(false)
            started.set(false)
        }
        if (started.get() && serverSocket?.isClosed == false) return

        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(MAX_WORKER_THREADS) { runnable ->
            Thread(runnable, "nuvio-smb-http-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        val prefetchPool = Executors.newFixedThreadPool(MAX_PREFETCH_THREADS) { runnable ->
            Thread(runnable, "nuvio-smb-prefetch-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        val acceptor = Thread(
            {
                while (!socket.isClosed && !closed.get()) {
                    try {
                        val client = socket.accept()
                        pool.execute { handleClient(client) }
                    } catch (_: SocketException) {
                        break
                    } catch (error: Throwable) {
                        if (!socket.isClosed && !closed.get()) {
                            log.w(error) { "SMB HTTP accept error" }
                        }
                    }
                }
            },
            "nuvio-smb-http-accept",
        ).apply {
            isDaemon = true
            start()
        }

        serverSocket = socket
        executor = pool
        prefetchExecutor = prefetchPool
        acceptThread = acceptor
        started.set(true)
        log.i { "SMB loopback streaming proxy listening on 127.0.0.1:${socket.localPort}" }
    }

    private fun handleClient(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 30_000
            conn.tcpNoDelay = true
            val input = BufferedInputStream(conn.getInputStream(), 8192)
            val output = BufferedOutputStream(conn.getOutputStream(), OUTPUT_BUFFER_SIZE)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeError(output, 400, "Bad Request")
                return
            }

            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1]
            val rawPath = rawTarget.substringBefore('?')

            val headers = mutableMapOf<String, String>()
            var headerCount = 0
            while (headerCount < MAX_HEADER_COUNT) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeError(output, 405, "Method Not Allowed", extraHeaders = mapOf("Allow" to "GET, HEAD"))
                return
            }

            val stream = if (rawPath.startsWith(SmbArtworkLink.PATH_PREFIX)) {
                val reqToken = SmbArtworkLink.extractQueryParam(rawTarget, "t")
                if (reqToken != artSessionToken) {
                    writeError(output, 403, "Forbidden")
                    return
                }
                val parsedArt = SmbArtworkLink.parsePath(rawPath)
                if (parsedArt == null || !SmbArtworkLink.isArtworkExtension(parsedArt.second)) {
                    writeError(output, 404, "Not Found")
                    return
                }
                val resolved = artSourceResolver?.invoke(parsedArt.first, parsedArt.second)
                if (resolved == null) {
                    writeError(output, 404, "Not Found")
                    return
                }
                val (fileName, source) = resolved
                SmbRegisteredStream(
                    token = "",
                    connectionId = parsedArt.first,
                    fileName = fileName,
                    mimeType = mimeTypeFor(fileName),
                    source = source,
                )
            } else {
                val token = extractToken(rawPath)
                token?.let(streams::get)
            }
            if (stream == null) {
                writeError(output, 404, "Not Found")
                return
            }

            val totalSize = try {
                stream.source.sizeBytes()
            } catch (error: Throwable) {
                log.w(error) { "Failed to query SMB size for ${stream.fileName}" }
                writeError(output, 502, "Bad Gateway")
                return
            }

            val rangeHeader = headers["range"]
            if (rangeHeader != null) {
                val parsedRange = parseByteRange(rangeHeader, totalSize)
                if (parsedRange == null) {
                    writeError(
                        output,
                        416,
                        "Range Not Satisfiable",
                        extraHeaders = mapOf("Content-Range" to "bytes */$totalSize"),
                    )
                    return
                }
                serveContent(
                    output = output,
                    stream = stream,
                    statusCode = 206,
                    statusText = "Partial Content",
                    totalSize = totalSize,
                    range = parsedRange,
                    headOnly = method == "HEAD",
                )
            } else {
                val fullRange = if (totalSize > 0L) HttpByteRange(0L, totalSize - 1L) else null
                serveContent(
                    output = output,
                    stream = stream,
                    statusCode = 200,
                    statusText = "OK",
                    totalSize = totalSize,
                    range = fullRange,
                    headOnly = method == "HEAD",
                )
            }
        }
    }

    private fun serveContent(
        output: BufferedOutputStream,
        stream: SmbRegisteredStream,
        statusCode: Int,
        statusText: String,
        totalSize: Long,
        range: HttpByteRange?,
        headOnly: Boolean,
    ) {
        val contentLength = range?.length ?: 0L
        val responseHeaders = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(stream.mimeType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(contentLength).append("\r\n")
            if (statusCode == 206 && range != null) {
                append("Content-Range: bytes ").append(range.start).append('-').append(range.end)
                    .append('/').append(totalSize).append("\r\n")
            }
            val cacheControl = if (stream.mimeType.startsWith("image/")) {
                "public, max-age=86400"
            } else {
                "no-store"
            }
            append("Cache-Control: ").append(cacheControl).append("\r\n")
            append("Connection: close\r\n\r\n")
        }

        if (headOnly || range == null || contentLength <= 0L) {
            output.write(responseHeaders.toByteArray(Charsets.US_ASCII))
            output.flush()
            return
        }

        val reader = try {
            stream.source.openReader()
        } catch (error: Throwable) {
            log.w(error) { "Failed to open SMB reader for ${stream.fileName}" }
            writeError(output, 502, "Bad Gateway")
            return
        }

        reader.use { byteReader ->
            output.write(responseHeaders.toByteArray(Charsets.US_ASCII))
            output.flush()

            val isSmallOrAsset = contentLength <= SMALL_ASSET_THRESHOLD_BYTES ||
                stream.mimeType.startsWith("image/") ||
                stream.mimeType.startsWith("text/") ||
                stream.mimeType.startsWith("application/x-subrip")
            val maxChunk = if (isSmallOrAsset) {
                SMALL_STREAM_CHUNK_SIZE
            } else if (isDesktop) {
                DESKTOP_STREAM_CHUNK_SIZE
            } else {
                ANDROID_STREAM_CHUNK_SIZE
            }
            val bufferSize = minOf(contentLength, maxChunk.toLong()).toInt().coerceAtLeast(1)
            val readAheadPool = prefetchExecutor?.takeIf { pool ->
                !isSmallOrAsset &&
                    contentLength > maxChunk.toLong() &&
                    !pool.isShutdown
            }
            try {
                if (readAheadPool != null) {
                    SmbSequentialReadAhead(
                        reader = byteReader,
                        startOffset = range.start,
                        length = contentLength,
                        totalSize = totalSize,
                        chunkSize = bufferSize,
                        readAheadSlots = READ_AHEAD_SLOTS,
                        executor = readAheadPool,
                    ).use { readAhead ->
                        while (true) {
                            val chunk = readAhead.takeNext()
                            chunk.error?.let { throw it }
                            if (chunk.length <= 0) break
                            try {
                                output.write(chunk.buffer, 0, chunk.length)
                            } finally {
                                readAhead.recycle(chunk.buffer)
                            }
                        }
                    }
                } else {
                    val buffer = ByteArray(bufferSize)
                    var offset = range.start
                    var remaining = contentLength
                    while (remaining > 0L) {
                        if (offset >= totalSize) break
                        val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                        var read = byteReader.readAt(offset, buffer, toRead)
                        if (read == 0 && offset < totalSize) {
                            // Distinguish transient 0-byte reads from true EOF (read < 0 or offset >= totalSize):
                            // retry once before aborting so a transient 0-byte read doesn't truncate the response.
                            read = byteReader.readAt(offset, buffer, toRead)
                        }
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        if (read < toRead) {
                            output.flush()
                        }
                        offset += read
                        remaining -= read
                    }
                }
                output.flush()
            } catch (_: SocketException) {
                // Client disconnected mid-stream (normal during seeking or stopping playback).
            } catch (_: EOFException) {
                // Client closed socket.
            } catch (error: IOException) {
                val msg = error.message.orEmpty().lowercase(Locale.ROOT)
                if ("broken pipe" !in msg && "connection reset" !in msg && "socket closed" !in msg) {
                    log.w(error) { "SMB HTTP stream error for ${stream.fileName}" }
                }
            } catch (error: Throwable) {
                if (error is Error) throw error
                log.w(error) { "SMB HTTP unexpected stream failure for ${stream.fileName}" }
            }
        }
    }

    private fun writeError(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        runCatching {
            val header = buildString {
                append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                append("Content-Length: 0\r\n")
                extraHeaders.forEach { (k, v) ->
                    append(k).append(": ").append(v).append("\r\n")
                }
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

    private fun extractToken(path: String): String? {
        val segments = path.trimStart('/').split('/')
        if (segments.size < 2 || segments[0] != "smb") return null
        return segments[1].takeIf { it.isNotEmpty() }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { b ->
            val v = b.toInt() and 0xFF
            "${HEX_CHARS[v ushr 4]}${HEX_CHARS[v and 0x0F]}"
        }
    }

    companion object {
        private const val MAX_WORKER_THREADS = 8
        private const val MAX_PREFETCH_THREADS = MAX_WORKER_THREADS
        private const val OUTPUT_BUFFER_SIZE = 64 * 1024
        private const val SMALL_STREAM_CHUNK_SIZE = 64 * 1024
        private const val SMALL_ASSET_THRESHOLD_BYTES = 1024L * 1024L
        private const val DESKTOP_STREAM_CHUNK_SIZE = 1024 * 1024
        internal const val ANDROID_STREAM_CHUNK_SIZE = 512 * 1024
        internal const val READ_AHEAD_SLOTS = 2
        private const val MAX_HEADER_LINE_LENGTH = 8192
        private const val MAX_HEADER_COUNT = 100
        private const val HEX_CHARS = "0123456789abcdef"

        internal fun parseByteRange(header: String, totalSize: Long): HttpByteRange? {
            if (totalSize <= 0L) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null

            val startPart = spec.substring(0, dash).trim()
            val endPart = spec.substring(dash + 1).trim()

            return when {
                startPart.isEmpty() && endPart.isEmpty() -> null
                startPart.isEmpty() -> {
                    // Suffix byte range: bytes=-500
                    val suffix = endPart.toLongOrNull()?.takeIf { it > 0L } ?: return null
                    val start = (totalSize - suffix).coerceAtLeast(0L)
                    HttpByteRange(start, totalSize - 1L)
                }
                endPart.isEmpty() -> {
                    // Open-ended range: bytes=1000-
                    val start = startPart.toLongOrNull() ?: return null
                    if (start < 0L || start >= totalSize) return null
                    HttpByteRange(start, totalSize - 1L)
                }
                else -> {
                    val start = startPart.toLongOrNull() ?: return null
                    val end = endPart.toLongOrNull() ?: return null
                    if (start < 0L || start >= totalSize || end < start) return null
                    HttpByteRange(start, end.coerceAtMost(totalSize - 1L))
                }
            }
        }

        internal fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "wmv" -> "video/x-ms-wmv"
            "ts", "m2ts" -> "video/mp2t"
            "mpg", "mpeg" -> "video/mpeg"
            "flv" -> "video/x-flv"
            "ogm" -> "video/ogg"
            "srt" -> "application/x-subrip; charset=utf-8"
            "vtt" -> "text/vtt; charset=utf-8"
            "ass", "ssa" -> "text/x-ssa; charset=utf-8"
            "sub", "smi" -> "text/plain; charset=utf-8"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
    }
}

/**
 * Bounded single-producer / single-consumer async sequential read-ahead pipeline over an
 * [SmbByteReader]. Keeps at most [readAheadSlots] prefetched chunks queued ahead of the HTTP
 * writer using a fixed ring of `[readAheadSlots] + 1` reusable buffers (zero per-chunk GC churn),
 * and cancels cleanly on seek or client disconnect.
 */
internal class SmbSequentialReadAhead(
    private val reader: SmbByteReader,
    startOffset: Long,
    length: Long,
    totalSize: Long,
    private val chunkSize: Int,
    readAheadSlots: Int,
    executor: ExecutorService,
) : Closeable {
    internal class PrefetchChunk(
        val buffer: ByteArray,
        val length: Int,
        val error: Throwable?,
    )

    private val slots = readAheadSlots.coerceAtLeast(1)
    private val bufferCount = slots + 1
    private val freeBuffers = ArrayBlockingQueue<ByteArray>(bufferCount).apply {
        repeat(bufferCount) { offer(ByteArray(chunkSize)) }
    }
    // Capacity slots + 2 holds all bufferCount data chunks plus the terminal EOF/error sentinel without blocking.
    private val readyChunks = ArrayBlockingQueue<PrefetchChunk>(bufferCount + 1)
    private val cancelled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val producerStarted = AtomicBoolean(false)
    private val producerDone = CountDownLatch(1)
    private val producerFuture: Future<*>

    init {
        producerFuture = executor.submit {
            if (cancelled.get()) {
                producerDone.countDown()
                return@submit
            }
            producerStarted.set(true)
            var offset = startOffset
            var remaining = length
            var failure: Throwable? = null
            try {
                while (!cancelled.get() && remaining > 0L && offset < totalSize) {
                    val buf = freeBuffers.take()
                    if (buf.isEmpty() || cancelled.get()) {
                        if (buf.isNotEmpty()) freeBuffers.offer(buf)
                        break
                    }
                    val toRead = minOf(remaining, chunkSize.toLong(), totalSize - offset).toInt()
                    var read = reader.readAt(offset, buf, toRead)
                    if (read == 0 && offset < totalSize && !cancelled.get()) {
                        read = reader.readAt(offset, buf, toRead)
                    }
                    if (read <= 0 || cancelled.get()) {
                        freeBuffers.offer(buf)
                        break
                    }
                    offset += read
                    remaining -= read
                    if (cancelled.get()) {
                        freeBuffers.offer(buf)
                        break
                    }
                    readyChunks.put(PrefetchChunk(buf, read, null))
                }
            } catch (_: InterruptedException) {
                // Cancelled during seek or socket disconnect.
            } catch (error: Throwable) {
                if (!cancelled.get()) {
                    failure = error
                }
            } finally {
                readyChunks.offer(PrefetchChunk(EMPTY_BYTES, -1, failure))
                producerDone.countDown()
            }
        }
    }

    fun takeNext(): PrefetchChunk = readyChunks.take()

    fun recycle(buffer: ByteArray) {
        if (buffer.isNotEmpty() && !cancelled.get()) {
            freeBuffers.offer(buffer)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancelled.set(true)
        val drained = mutableListOf<PrefetchChunk>()
        readyChunks.drainTo(drained)
        for (chunk in drained) {
            if (chunk.buffer.isNotEmpty()) {
                freeBuffers.offer(chunk.buffer)
            }
        }
        // Wake a producer blocked on freeBuffers.take() even if all buffers were checked out.
        freeBuffers.offer(EMPTY_BYTES)
        producerFuture.cancel(true)
        // Await producerDone directly: calling producerFuture.get() after cancel(true) throws
        // CancellationException immediately without waiting for the producer thread to unwind.
        if (producerStarted.get()) {
            runCatching { producerDone.await(CANCEL_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private const val CANCEL_JOIN_TIMEOUT_MS = 500L
    }
}
