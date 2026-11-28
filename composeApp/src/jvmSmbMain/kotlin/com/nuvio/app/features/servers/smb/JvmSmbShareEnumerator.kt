package com.nuvio.app.features.servers.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.PipeShare
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet

private const val DCERPC_PTYPE_REQUEST: Byte = 0
private const val DCERPC_PTYPE_RESPONSE: Byte = 2
private const val DCERPC_PTYPE_BIND: Byte = 11
private const val DCERPC_PTYPE_BIND_ACK: Byte = 12
private const val DCERPC_FLAG_FIRST_FRAG = 0x01
private const val DCERPC_FLAG_LAST_FRAG = 0x02
private const val DCERPC_RESPONSE_HEADER_SIZE = 24
private const val NETR_SHARE_ENUM_OPNUM = 15
private const val STYPE_MASK = 0x0FFFFFFF
private const val STYPE_DISKTREE = 0

// srvsvc UUID 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0 (little-endian mixed)
private val SRVSVC_UUID_BYTES = byteArrayOf(
    0xC8.toByte(), 0x4F, 0x32, 0x4B,
    0x70, 0x16,
    0xD3.toByte(), 0x01,
    0x12, 0x78,
    0x5A, 0x47, 0xBF.toByte(), 0x6E, 0xE1.toByte(), 0x88.toByte(),
)

// NDR 32-bit UUID 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0 (little-endian mixed)
private val NDR_UUID_BYTES = byteArrayOf(
    0x04, 0x5D, 0x88.toByte(), 0x8A.toByte(),
    0xEB.toByte(), 0x1C,
    0xC9.toByte(), 0x11,
    0x9F.toByte(), 0xE8.toByte(),
    0x08, 0x00, 0x2B, 0x10, 0x48, 0x60,
)

internal fun enumerateSharesOverSession(
    session: Session,
    host: String,
): List<SmbDiscoveredShare> {
    val rawShare = session.connectShare("IPC$")
    val pipeShare = rawShare as? PipeShare ?: run {
        runCatching { rawShare.close() }
        return emptyList()
    }
    return pipeShare.use { ipc ->
        val pipe = ipc.open(
            "srvsvc",
            SMB2ImpersonationLevel.Impersonation,
            EnumSet.of(AccessMask.MAXIMUM_ALLOWED),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        pipe.use { srvsvc ->
            val bindAck = srvsvc.transact(buildSrvsvcBindPdu(callId = 1))
            if (!isSrvsvcBindAck(bindAck)) return emptyList()

            val firstResponse = srvsvc.transact(buildNetrShareEnumLevel1Pdu(serverHost = host, callId = 2))
            if (firstResponse.size < DCERPC_RESPONSE_HEADER_SIZE) return emptyList()
            val fragments = mutableListOf(firstResponse)
            var currentFlags = firstResponse[3].toInt() and 0xFF
            val readBuf = ByteArray(16 * 1024)
            while ((currentFlags and DCERPC_FLAG_LAST_FRAG) == 0) {
                val read = srvsvc.read(readBuf)
                if (read <= 0) break
                val frag = readBuf.copyOf(read)
                fragments += frag
                if (frag.size >= 4) {
                    currentFlags = frag[3].toInt() and 0xFF
                } else {
                    break
                }
            }
            parseNetrShareEnumLevel1Responses(fragments)
        }
    }
}

internal fun buildSrvsvcBindPdu(callId: Int = 1): ByteArray {
    val buf = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
    // DCE/RPC header (16 bytes)
    buf.put(5) // rpc_vers
    buf.put(0) // rpc_vers_minor
    buf.put(DCERPC_PTYPE_BIND)
    buf.put((DCERPC_FLAG_FIRST_FRAG or DCERPC_FLAG_LAST_FRAG).toByte())
    buf.putInt(0x00000010) // little-endian NDR data representation
    buf.putShort(72) // frag_length
    buf.putShort(0) // auth_length
    buf.putInt(callId)
    // Bind body (12 bytes)
    buf.putShort(4280) // max_xmit_frag
    buf.putShort(4280) // max_recv_frag
    buf.putInt(0) // assoc_group_id
    buf.put(1) // p_context_elem.n_context_elem
    buf.put(0); buf.put(0); buf.put(0)
    // Context item (44 bytes)
    buf.putShort(0) // p_cont_id
    buf.put(1) // n_transfer_syn
    buf.put(0)
    buf.put(SRVSVC_UUID_BYTES)
    buf.putShort(3) // srvsvc v3.0 major
    buf.putShort(0) // minor
    buf.put(NDR_UUID_BYTES)
    buf.putShort(2) // NDR v2.0 major
    buf.putShort(0)
    return buf.array()
}

internal fun isSrvsvcBindAck(pdu: ByteArray): Boolean {
    if (pdu.size < 28) return false
    if (pdu[0].toInt() != 5 || pdu[2] != DCERPC_PTYPE_BIND_ACK) return false
    val buf = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN)
    val secAddrLen = buf.getShort(24).toInt() and 0xFFFF
    val paddedSecAddrLen = 2 + secAddrLen
    val alignedOffset = ((24 + paddedSecAddrLen + 3) / 4) * 4
    if (alignedOffset + 8 > pdu.size) return false
    val resultCount = pdu[alignedOffset].toInt() and 0xFF
    if (resultCount < 1) return false
    val firstResult = buf.getShort(alignedOffset + 4).toInt() and 0xFFFF
    return firstResult == 0
}

internal fun buildNetrShareEnumLevel1Pdu(
    serverHost: String,
    callId: Int = 2,
): ByteArray {
    val stub = ByteArrayOutputStream()
    // [in, unique, string] server_unc: "\\\\host\u0000"
    writeUniqueUtf16NdrString(stub, "\\\\$serverHost", pointerId = 0x00020000)
    // [in, out] LPSHARE_ENUM_STRUCT info_struct (Level=1, switch=1, Container ptr!=0, EntriesRead=0, Buffer=NULL)
    writeU32Le(stub, 1)
    writeU32Le(stub, 1)
    writeU32Le(stub, 0x00020004)
    writeU32Le(stub, 0)
    writeU32Le(stub, 0)
    // [in] PreferedMaximumLength = MAX_PREFERRED_LENGTH (-1)
    writeU32Le(stub, -1)
    // [in, out, unique] ResumeHandle = NULL pointer
    writeU32Le(stub, 0)

    val stubBytes = stub.toByteArray()
    val fragLen = 24 + stubBytes.size
    val pdu = ByteBuffer.allocate(fragLen).order(ByteOrder.LITTLE_ENDIAN)
    pdu.put(5) // rpc_vers
    pdu.put(0) // rpc_vers_minor
    pdu.put(DCERPC_PTYPE_REQUEST)
    pdu.put((DCERPC_FLAG_FIRST_FRAG or DCERPC_FLAG_LAST_FRAG).toByte())
    pdu.putInt(0x00000010)
    pdu.putShort(fragLen.toShort())
    pdu.putShort(0) // auth_length
    pdu.putInt(callId)
    pdu.putInt(stubBytes.size) // alloc_hint
    pdu.putShort(0) // p_cont_id
    pdu.putShort(NETR_SHARE_ENUM_OPNUM.toShort())
    pdu.put(stubBytes)
    return pdu.array()
}

internal fun parseNetrShareEnumLevel1Response(pdu: ByteArray): List<SmbDiscoveredShare> =
    parseNetrShareEnumLevel1Responses(listOf(pdu))

internal fun parseNetrShareEnumLevel1Responses(pdus: List<ByteArray>): List<SmbDiscoveredShare> {
    if (pdus.isEmpty()) return emptyList()
    val stubOut = ByteArrayOutputStream()
    for (pdu in pdus) {
        if (pdu.size < DCERPC_RESPONSE_HEADER_SIZE) return emptyList()
        if (pdu[0].toInt() != 5 || pdu[2] != DCERPC_PTYPE_RESPONSE) return emptyList()
        val buf = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN)
        val fragLen = (buf.getShort(8).toInt() and 0xFFFF).coerceAtMost(pdu.size)
        val authLen = buf.getShort(10).toInt() and 0xFFFF
        val stubEnd = (fragLen - authLen).coerceAtLeast(DCERPC_RESPONSE_HEADER_SIZE)
        stubOut.write(pdu, DCERPC_RESPONSE_HEADER_SIZE, stubEnd - DCERPC_RESPONSE_HEADER_SIZE)
    }
    return parseNetrShareEnumLevel1Stub(stubOut.toByteArray())
}

private fun parseNetrShareEnumLevel1Stub(stub: ByteArray): List<SmbDiscoveredShare> {
    val reader = NdrReader(stub)
    val level = reader.readU32() ?: return emptyList()
    if (level != 1) return emptyList()
    val switchLevel = reader.readU32() ?: return emptyList()
    if (switchLevel != 1) return emptyList()
    val containerPtr = reader.readU32() ?: return emptyList()
    if (containerPtr == 0) return emptyList()
    val entriesRead = reader.readU32() ?: return emptyList()
    if (entriesRead <= 0 || entriesRead > 4096) return emptyList()
    val bufferPtr = reader.readU32() ?: return emptyList()
    if (bufferPtr == 0) return emptyList()
    val maxCount = reader.readU32() ?: return emptyList()
    val entryCount = entriesRead.coerceAtMost(maxCount)

    data class RawShareEntry(val netNamePtr: Int, val type: Int, val remarkPtr: Int)

    val entries = ArrayList<RawShareEntry>(entryCount)
    repeat(entryCount) {
        val netNamePtr = reader.readU32() ?: return emptyList()
        val type = reader.readU32() ?: return emptyList()
        val remarkPtr = reader.readU32() ?: return emptyList()
        entries += RawShareEntry(netNamePtr, type, remarkPtr)
    }

    val seen = mutableSetOf<String>()
    val result = mutableListOf<SmbDiscoveredShare>()
    for (entry in entries) {
        val name = if (entry.netNamePtr != 0) reader.readConformantVaryingUtf16String().orEmpty() else ""
        val comment = if (entry.remarkPtr != 0) reader.readConformantVaryingUtf16String().orEmpty() else ""
        if (name.isBlank()) continue
        if ((entry.type and STYPE_MASK) != STYPE_DISKTREE) continue
        if (name.endsWith('$')) continue
        if (seen.add(name.lowercase())) {
            result += SmbDiscoveredShare(name = name, comment = comment)
        }
    }
    return result.sortedBy { it.name.lowercase() }
}

private fun writeU32Le(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 24) and 0xFF)
}

private fun writeUniqueUtf16NdrString(
    out: ByteArrayOutputStream,
    text: String,
    pointerId: Int,
) {
    val withNull = "$text\u0000"
    val count = withNull.length
    writeU32Le(out, pointerId)
    writeU32Le(out, count) // MaxCount
    writeU32Le(out, 0) // Offset
    writeU32Le(out, count) // ActualCount
    for (ch in withNull) {
        val code = ch.code
        out.write(code and 0xFF)
        out.write((code ushr 8) and 0xFF)
    }
    val padding = (4 - (count * 2) % 4) % 4
    repeat(padding) { out.write(0) }
}

private class NdrReader(private val data: ByteArray) {
    private var offset = 0

    fun readU32(): Int? {
        if (offset + 4 > data.size) return null
        val value = (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
        offset += 4
        return value
    }

    fun readConformantVaryingUtf16String(): String? {
        /* maxCount = */ readU32() ?: return null
        val strOffset = readU32() ?: return null
        val actualCount = readU32() ?: return null
        if (strOffset < 0 || actualCount < 0) return null
        val byteLen = actualCount * 2
        if (offset + byteLen > data.size) return null
        val chars = CharArray(actualCount)
        for (i in 0 until actualCount) {
            val lo = data[offset + i * 2].toInt() and 0xFF
            val hi = data[offset + i * 2 + 1].toInt() and 0xFF
            chars[i] = ((hi shl 8) or lo).toChar()
        }
        offset += byteLen
        val padding = (4 - (byteLen % 4)) % 4
        offset = (offset + padding).coerceAtMost(data.size)
        return String(chars).trimEnd('\u0000')
    }
}
