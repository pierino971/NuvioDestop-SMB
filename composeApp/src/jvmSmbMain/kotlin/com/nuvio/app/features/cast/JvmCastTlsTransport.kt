package com.nuvio.app.features.cast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * JVM/Android TLS socket transport for Google CastV2 (`port 8009`).
 * Chromecast receivers present self-signed ephemeral LAN certificates on port 8009.
 */
internal class JvmCastTlsConnection(
    private val socket: SSLSocket,
) : CastTlsConnection {
    private val input = DataInputStream(socket.inputStream)
    private val output = socket.outputStream
    private val writeLock = Any()

    override suspend fun writeFrame(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val len = bytes.size
        val header = byteArrayOf(
            ((len ushr 24) and 0xFF).toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        )
        synchronized(writeLock) {
            output.write(header)
            output.write(bytes)
            output.flush()
        }
    }

    override suspend fun readFrame(): ByteArray = withContext(Dispatchers.IO) {
        val header = ByteArray(4)
        try {
            input.readFully(header)
        } catch (e: EOFException) {
            throw IOException("Cast receiver closed connection", e)
        }
        val length = CastV2Protocol.parseFrameLength(header)
        val payload = ByteArray(length)
        try {
            input.readFully(payload)
        } catch (e: EOFException) {
            throw IOException("Truncated CastV2 payload", e)
        }
        payload
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        private val trustAllCerts = arrayOf<X509TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )

        private val castSslContext: SSLContext by lazy {
            SSLContext.getInstance("TLS").apply {
                init(null, trustAllCerts, SecureRandom())
            }
        }

        suspend fun connect(host: String, port: Int, timeoutMs: Int): CastTlsConnection =
            withContext(Dispatchers.IO) {
                val rawSocket = castSslContext.socketFactory.createSocket() as SSLSocket
                rawSocket.soTimeout = 15_000
                rawSocket.connect(InetSocketAddress(host, port), timeoutMs)
                rawSocket.startHandshake()
                JvmCastTlsConnection(rawSocket)
            }
    }
}
