package com.nuvio.app.features.cast

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CastMediaHttpServerTest {
    @Test
    fun servesRangeMediaAndConvertedWebVttWithTokenAuth() {
        val tempVideo = File.createTempFile("nuvio-cast-test-", ".mp4")
        val tempSub = File.createTempFile("nuvio-cast-sub-", ".srt")
        tempVideo.writeBytes(ByteArray(256) { (it and 0xFF).toByte() })
        tempSub.writeText(
            """
            1
            00:00:01,000 --> 00:00:02,500
            Cast test caption
            """.trimIndent(),
        )

        val relay = CastMediaHttpServer()
        try {
            relay.start("127.0.0.1")
            val mediaUrl = relay.registerPrimaryMedia(tempVideo.toURI().toString(), emptyMap(), "video/mp4")
            val subUrl = relay.registerSubtitle("en-1", tempSub.toURI().toString(), emptyMap())

            // Unauthorized path returns 403
            val unauthorizedConn = (URL("${relay.baseUrl.replace(relay.token, "wrongtoken")}/media").openConnection() as HttpURLConnection)
            assertEquals(403, unauthorizedConn.responseCode)
            unauthorizedConn.disconnect()

            // Byte range request returns 206 Partial Content
            val rangeConn = (URL(mediaUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=10-19")
            }
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 10-19/256", rangeConn.getHeaderField("Content-Range"))
            assertEquals("*", rangeConn.getHeaderField("Access-Control-Allow-Origin"))
            val body = rangeConn.inputStream.readBytes()
            assertEquals(10, body.size)
            assertEquals(10.toByte(), body[0])
            assertEquals(19.toByte(), body[9])
            rangeConn.disconnect()

            // Subtitle served as text/vtt with CORS headers
            val subConn = URL(subUrl).openConnection() as HttpURLConnection
            assertEquals(200, subConn.responseCode)
            assertTrue(subConn.contentType.orEmpty().contains("text/vtt"))
            val vttText = subConn.inputStream.readBytes().decodeToString()
            assertTrue(vttText.startsWith("WEBVTT"))
            assertTrue(vttText.contains("00:00:01.000 --> 00:00:02.500"))
            assertTrue(vttText.contains("Cast test caption"))
            subConn.disconnect()
        } finally {
            relay.stop()
            tempVideo.delete()
            tempSub.delete()
        }
    }
}
