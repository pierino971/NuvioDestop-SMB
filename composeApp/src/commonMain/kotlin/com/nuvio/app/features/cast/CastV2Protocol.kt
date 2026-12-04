package com.nuvio.app.features.cast

import io.ktor.utils.io.errors.IOException

/**
 * Pure-Kotlin protobuf wire codec for Google CastV2 `extensions.api.cast_channel.CastMessage`.
 *
 * Wire layout matches the official CastV2 schema:
 *  1: protocol_version (varint enum; 0 = CASTV2_1_0)
 *  2: source_id (length-delimited UTF-8)
 *  3: destination_id (length-delimited UTF-8)
 *  4: namespace (length-delimited UTF-8)
 *  5: payload_type (varint enum; 0 = STRING, 1 = BINARY)
 *  6: payload_utf8 (length-delimited UTF-8)
 *  7: payload_binary (length-delimited bytes)
 */
internal object CastV2Protocol {
    const val PROTOCOL_VERSION_CASTV2_1_0 = 0
    const val PAYLOAD_TYPE_STRING = 0
    const val PAYLOAD_TYPE_BINARY = 1

    const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
    const val DEFAULT_MEDIA_RECEIVER_APP_ID = "CC1AD845"

    private const val WIRE_VARINT = 0
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val MAX_FRAME_SIZE_BYTES = 2 * 1024 * 1024

    data class CastMessage(
        val protocolVersion: Int = PROTOCOL_VERSION_CASTV2_1_0,
        val sourceId: String = "sender-0",
        val destinationId: String = "receiver-0",
        val namespace: String,
        val payloadType: Int = PAYLOAD_TYPE_STRING,
        val payloadUtf8: String? = null,
        val payloadBinary: ByteArray? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CastMessage) return false
            return protocolVersion == other.protocolVersion &&
                sourceId == other.sourceId &&
                destinationId == other.destinationId &&
                namespace == other.namespace &&
                payloadType == other.payloadType &&
                payloadUtf8 == other.payloadUtf8 &&
                payloadBinary.contentEqualsNullable(other.payloadBinary)
        }

        override fun hashCode(): Int {
            var result = protocolVersion
            result = 31 * result + sourceId.hashCode()
            result = 31 * result + destinationId.hashCode()
            result = 31 * result + namespace.hashCode()
            result = 31 * result + payloadType
            result = 31 * result + (payloadUtf8?.hashCode() ?: 0)
            result = 31 * result + (payloadBinary?.contentHashCode() ?: 0)
            return result
        }
    }

    /** Encodes [message] to its unframed protobuf payload bytes. */
    fun encodeMessage(message: CastMessage): ByteArray {
        val out = ByteArrayBuilder()
        out.writeTag(1, WIRE_VARINT)
        out.writeVarint(message.protocolVersion)

        out.writeTag(2, WIRE_LENGTH_DELIMITED)
        out.writeLengthDelimited(message.sourceId.encodeToByteArray())

        out.writeTag(3, WIRE_LENGTH_DELIMITED)
        out.writeLengthDelimited(message.destinationId.encodeToByteArray())

        out.writeTag(4, WIRE_LENGTH_DELIMITED)
        out.writeLengthDelimited(message.namespace.encodeToByteArray())

        out.writeTag(5, WIRE_VARINT)
        out.writeVarint(message.payloadType)

        message.payloadUtf8?.let { text ->
            out.writeTag(6, WIRE_LENGTH_DELIMITED)
            out.writeLengthDelimited(text.encodeToByteArray())
        }
        message.payloadBinary?.let { binary ->
            out.writeTag(7, WIRE_LENGTH_DELIMITED)
            out.writeLengthDelimited(binary)
        }
        return out.toByteArray()
    }

    /** Encodes [message] with its 4-byte big-endian CastV2 length prefix. */
    fun encodeFrame(message: CastMessage): ByteArray {
        val body = encodeMessage(message)
        val frame = ByteArray(4 + body.size)
        val len = body.size
        frame[0] = ((len ushr 24) and 0xFF).toByte()
        frame[1] = ((len ushr 16) and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = (len and 0xFF).toByte()
        body.copyInto(frame, 4)
        return frame
    }

    /** Parses the 4-byte big-endian frame length header. */
    fun parseFrameLength(header: ByteArray): Int {
        if (header.size < 4) throw IOException("Truncated CastV2 length header")
        val length = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (length <= 0 || length > MAX_FRAME_SIZE_BYTES) {
            throw IOException("Invalid CastV2 frame size: $length")
        }
        return length
    }

    /** Decodes a complete 4-byte length-prefixed frame. */
    fun decodeFrame(frame: ByteArray): CastMessage {
        val length = parseFrameLength(frame)
        if (frame.size - 4 < length) {
            throw IOException("Truncated CastV2 frame: expected $length bytes, got ${frame.size - 4}")
        }
        return decodeMessage(frame.copyOfRange(4, 4 + length))
    }

    /** Decodes an unframed CastMessage protobuf payload. */
    fun decodeMessage(bytes: ByteArray): CastMessage {
        val reader = ByteArrayReader(bytes)
        var protocolVersion = PROTOCOL_VERSION_CASTV2_1_0
        var sourceId = ""
        var destinationId = ""
        var namespace = ""
        var payloadType = PAYLOAD_TYPE_STRING
        var payloadUtf8: String? = null
        var payloadBinary: ByteArray? = null

        while (!reader.isAtEnd) {
            val tag = reader.readVarint()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            when (fieldNumber) {
                1 -> {
                    requireWireType(wireType, WIRE_VARINT, fieldNumber)
                    protocolVersion = reader.readVarint()
                }
                2 -> {
                    requireWireType(wireType, WIRE_LENGTH_DELIMITED, fieldNumber)
                    sourceId = reader.readBytes().decodeToString()
                }
                3 -> {
                    requireWireType(wireType, WIRE_LENGTH_DELIMITED, fieldNumber)
                    destinationId = reader.readBytes().decodeToString()
                }
                4 -> {
                    requireWireType(wireType, WIRE_LENGTH_DELIMITED, fieldNumber)
                    namespace = reader.readBytes().decodeToString()
                }
                5 -> {
                    requireWireType(wireType, WIRE_VARINT, fieldNumber)
                    payloadType = reader.readVarint()
                }
                6 -> {
                    requireWireType(wireType, WIRE_LENGTH_DELIMITED, fieldNumber)
                    payloadUtf8 = reader.readBytes().decodeToString()
                }
                7 -> {
                    requireWireType(wireType, WIRE_LENGTH_DELIMITED, fieldNumber)
                    payloadBinary = reader.readBytes()
                }
                else -> reader.skipField(wireType)
            }
        }
        if (namespace.isEmpty()) {
            throw IOException("Malformed CastV2 message: missing namespace")
        }
        return CastMessage(
            protocolVersion = protocolVersion,
            sourceId = sourceId,
            destinationId = destinationId,
            namespace = namespace,
            payloadType = payloadType,
            payloadUtf8 = payloadUtf8,
            payloadBinary = payloadBinary,
        )
    }

    private fun requireWireType(actual: Int, expected: Int, fieldNumber: Int) {
        if (actual != expected) {
            throw IOException("Unexpected wire type $actual for field $fieldNumber")
        }
    }

    private class ByteArrayBuilder {
        private var buffer = ByteArray(128)
        private var size = 0

        fun writeTag(fieldNumber: Int, wireType: Int) {
            writeVarint((fieldNumber shl 3) or wireType)
        }

        fun writeVarint(value: Int) {
            var v = value
            while ((v and 0x7F.inv()) != 0) {
                writeByte((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            writeByte(v and 0x7F)
        }

        fun writeLengthDelimited(bytes: ByteArray) {
            writeVarint(bytes.size)
            ensureCapacity(bytes.size)
            bytes.copyInto(buffer, size)
            size += bytes.size
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)

        private fun writeByte(value: Int) {
            ensureCapacity(1)
            buffer[size++] = value.toByte()
        }

        private fun ensureCapacity(extra: Int) {
            val needed = size + extra
            if (needed <= buffer.size) return
            buffer = buffer.copyOf(maxOf(buffer.size * 2, needed))
        }
    }

    private class ByteArrayReader(private val bytes: ByteArray) {
        private var pos = 0

        val isAtEnd: Boolean
            get() = pos >= bytes.size

        fun readVarint(): Int {
            var result = 0
            var shift = 0
            while (shift < 32) {
                if (pos >= bytes.size) throw IOException("Truncated varint in CastV2 frame")
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IOException("Malformed varint in CastV2 frame")
        }

        fun readBytes(): ByteArray {
            val len = readVarint()
            if (len < 0 || pos + len > bytes.size) {
                throw IOException("Invalid length-delimited field in CastV2 frame")
            }
            val slice = bytes.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> skipExact(8)
                2 -> skipExact(readVarint())
                5 -> skipExact(4)
                else -> throw IOException("Unsupported protobuf wire type $wireType")
            }
        }

        private fun skipExact(count: Int) {
            if (count < 0 || pos + count > bytes.size) {
                throw IOException("Truncated field in CastV2 frame")
            }
            pos += count
        }
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this === other -> true
    this == null || other == null -> false
    else -> contentEquals(other)
}
