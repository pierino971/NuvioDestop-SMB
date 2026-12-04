package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails

class CastV2ProtocolTest {
    @Test
    fun roundTripUtf8CastMessageWithLengthFrame() {
        val original = CastV2Protocol.CastMessage(
            sourceId = "sender-0",
            destinationId = "receiver-0",
            namespace = CastV2Protocol.NS_RECEIVER,
            payloadType = CastV2Protocol.PAYLOAD_TYPE_STRING,
            payloadUtf8 = """{"type":"LAUNCH","appId":"CC1AD845","requestId":7}""",
        )
        val frame = CastV2Protocol.encodeFrame(original)
        val length = CastV2Protocol.parseFrameLength(frame)
        assertEquals(frame.size - 4, length)
        val decoded = CastV2Protocol.decodeFrame(frame)
        assertEquals(original, decoded)
    }

    @Test
    fun roundTripBinaryCastMessage() {
        val payload = byteArrayOf(0x01, 0x7F, -128, 0x42, 0x00)
        val original = CastV2Protocol.CastMessage(
            sourceId = "sender-1",
            destinationId = "tr-99",
            namespace = CastV2Protocol.NS_MEDIA,
            payloadType = CastV2Protocol.PAYLOAD_TYPE_BINARY,
            payloadBinary = payload,
        )
        val decoded = CastV2Protocol.decodeFrame(CastV2Protocol.encodeFrame(original))
        assertEquals(original.sourceId, decoded.sourceId)
        assertEquals(original.destinationId, decoded.destinationId)
        assertEquals(original.namespace, decoded.namespace)
        assertEquals(CastV2Protocol.PAYLOAD_TYPE_BINARY, decoded.payloadType)
        assertContentEquals(payload, decoded.payloadBinary)
    }

    @Test
    fun rejectsMalformedOrTruncatedFrames() {
        assertFails {
            CastV2Protocol.parseFrameLength(byteArrayOf(0x00, 0x01))
        }
        assertFails {
            CastV2Protocol.decodeFrame(byteArrayOf(0x00, 0x00, 0x00, 0x10, 0x01, 0x02))
        }
        assertFails {
            CastV2Protocol.decodeMessage(byteArrayOf(0x08, 0x00)) // missing namespace
        }
    }
}
