package com.nuvio.app.features.servers.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.NamedPipe
import com.hierynomus.smbj.share.PipeShare
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet

private const val DCERPC_PTYPE_REQUEST: Byte = 0
private const val DCERPC_PTYPE_RESPONSE: Byte = 2
private const val DCERPC_PTYPE_FAULT: Byte = 3
private const val DCERPC_PTYPE_BIND: Byte = 11
private const val DCERPC_PTYPE_BIND_ACK: Byte = 12
private const val DCERPC_FLAG_FIRST_FRAG = 0x01
private const val DCERPC_FLAG_LAST_FRAG = 0x02
private const val DCERPC_HEADER_SIZE = 16
private const val DCERPC_RESPONSE_HEADER_SIZE = 24
private const val NETR_SHARE_ENUM_OPNUM = 15
private const val STYPE_TYPE_MASK = 0xFF
private const val STYPE_SPECIAL = 0x80000000.toInt()
private const val STYPE_DISKTREE = 0
private const val ERROR_ACCESS_DENIED = 5
private const val MAX_RPC_FRAGMENTS = 64
private const val PIPE_READ_BUFFER_SIZE = 64 * 1024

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

internal data class ShareEnumParseResult(
    val shares: List<SmbDiscoveredShare>,
    val statusCode: Int? = null,
)

internal fun enumerateSharesOverSession(
    session: Session,
    host: String,
    deadlineMs: Long = System.currentTimeMillis() + DEFAULT_ENUM_DEADLINE_MS,
): List<SmbDiscoveredShare> {
    if (Thread.currentThread().isInterrupted) {
        throw InterruptedException("SMB share enumeration interrupted for $host")
    }
    if (System.currentTimeMillis() >= deadlineMs) {
        throw java.util.concurrent.TimeoutException("Timed out enumerating SMB shares on $host")
    }
    val rawShare = session.connectShare("IPC$")
    val pipeShare = rawShare as? PipeShare ?: run {
        runCatching { rawShare.close() }
        return emptyList()
    }
    return pipeShare.use { ipc ->
        var activePipe: NamedPipe? = null
        var useTransactOnly = false
        var callId = 1

        fun checkNotExpired() {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("SMB share enumeration interrupted for $host")
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                throw java.util.concurrent.TimeoutException("Timed out enumerating SMB shares on $host")
            }
        }

        fun isExpired(): Boolean =
            System.currentTimeMillis() >= deadlineMs || Thread.currentThread().isInterrupted

        fun closeActivePipe() {
            runCatching { activePipe?.close() }
            activePipe = null
        }

        fun ensureBoundPipe(): NamedPipe? {
            checkNotExpired()
            activePipe?.let { return it }
            val opened = openSrvsvcPipe(ipc, host, deadlineMs)
            val bindPdu = buildSrvsvcBindPdu(callId = callId++)
            val bindAck = if (!useTransactOnly) {
                try {
                    exchangeWriteRead(opened, bindPdu, host, deadlineMs).firstOrNull()
                } catch (error: Throwable) {
                    if (isAuthOrAccessError(error) || isTimeoutOrInterruptError(error)) {
                        runCatching { opened.close() }
                        throw error
                    }
                    // Write+read failed; close dirty pipe and retry bind using transact on a fresh pipe.
                    runCatching { opened.close() }
                    checkNotExpired()
                    useTransactOnly = true
                    val fresh = openSrvsvcPipe(ipc, host, deadlineMs)
                    try {
                        val ack = exchangeTransact(fresh, bindPdu, host, deadlineMs).firstOrNull()
                        if (ack == null || !isSrvsvcBindAck(ack)) {
                            runCatching { fresh.close() }
                            return null
                        }
                        activePipe = fresh
                        return fresh
                    } catch (transactErr: Throwable) {
                        runCatching { fresh.close() }
                        throw transactErr
                    }
                }
            } else {
                try {
                    exchangeTransact(opened, bindPdu, host, deadlineMs).firstOrNull()
                } catch (error: Throwable) {
                    runCatching { opened.close() }
                    throw error
                }
            }
            if (bindAck == null || !isSrvsvcBindAck(bindAck)) {
                runCatching { opened.close() }
                return null
            }
            activePipe = opened
            return opened
        }

        try {
            var sawAccessDenied = false

            // Try Level 1 (names + comments + share types) first with \\host, then Level 0 (names only),
            // and finally NULL server name fallbacks for servers that reject IP-based UNC names or Level 1 for guests.
            val attempts = listOf(
                Pair(1, host),
                Pair(0, host),
                Pair(1, null),
                Pair(0, null),
            )

            for ((level, targetHost) in attempts) {
                checkNotExpired()
                val pipe = try {
                    ensureBoundPipe()
                } catch (error: Throwable) {
                    if (isAccessDeniedError(error)) {
                        sawAccessDenied = true
                        break
                    }
                    if (isAuthSessionError(error) || isTimeoutOrInterruptError(error)) throw error
                    closeActivePipe()
                    continue
                } ?: return emptyList()

                val requestPdu = if (level == 1) {
                    buildNetrShareEnumLevel1Pdu(serverHost = targetHost, callId = callId++)
                } else {
                    buildNetrShareEnumLevel0Pdu(serverHost = targetHost, callId = callId++)
                }

                val fragments = try {
                    if (useTransactOnly) {
                        exchangeTransact(pipe, requestPdu, host, deadlineMs)
                    } else {
                        exchangeWriteRead(pipe, requestPdu, host, deadlineMs)
                    }
                } catch (error: Throwable) {
                    closeActivePipe()
                    if (isAccessDeniedError(error)) {
                        sawAccessDenied = true
                        continue
                    }
                    if (isAuthSessionError(error) || isTimeoutOrInterruptError(error)) throw error
                    // If write+read failed mid-request, retry this attempt via transact on a fresh pipe.
                    if (!useTransactOnly && !isExpired()) {
                        useTransactOnly = true
                        val retryPipe = try {
                            ensureBoundPipe()
                        } catch (retryBindErr: Throwable) {
                            if (isTimeoutOrInterruptError(retryBindErr) || isAuthSessionError(retryBindErr)) {
                                throw retryBindErr
                            }
                            if (isAccessDeniedError(retryBindErr)) sawAccessDenied = true
                            null
                        }
                        if (retryPipe != null) {
                            val retryFrags = try {
                                exchangeTransact(retryPipe, requestPdu, host, deadlineMs)
                            } catch (retryErr: Throwable) {
                                closeActivePipe()
                                if (isAccessDeniedError(retryErr)) sawAccessDenied = true
                                if (isAuthSessionError(retryErr) || isTimeoutOrInterruptError(retryErr)) throw retryErr
                                emptyList()
                            }
                            if (retryFrags.isNotEmpty()) {
                                val retryParsed = if (level == 1) {
                                    parseNetrShareEnumLevel1ResponsesDetailed(retryFrags)
                                } else {
                                    parseNetrShareEnumLevel0ResponsesDetailed(retryFrags)
                                }
                                if (retryParsed.shares.isNotEmpty()) return retryParsed.shares
                                if (retryParsed.statusCode == ERROR_ACCESS_DENIED) sawAccessDenied = true
                            }
                        }
                    }
                    continue
                }

                if (fragments.isEmpty() || fragments.any { it.size >= 3 && it[2] == DCERPC_PTYPE_FAULT }) {
                    closeActivePipe()
                    continue
                }

                val parsed = if (level == 1) {
                    parseNetrShareEnumLevel1ResponsesDetailed(fragments)
                } else {
                    parseNetrShareEnumLevel0ResponsesDetailed(fragments)
                }
                if (parsed.shares.isNotEmpty()) {
                    return parsed.shares
                }
                if (parsed.statusCode == ERROR_ACCESS_DENIED) {
                    sawAccessDenied = true
                }
            }

            if (sawAccessDenied) {
                throw ServerException(ServerFailure.FORBIDDEN, "Access denied enumerating SMB shares on $host")
            }
            emptyList()
        } finally {
            closeActivePipe()
        }
    }
}

internal const val DEFAULT_ENUM_DEADLINE_MS = 40_000L

private fun isTimeoutOrInterruptError(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.any { cause ->
        cause is java.util.concurrent.TimeoutException ||
            cause is java.net.SocketTimeoutException ||
            cause is InterruptedException
    }

private fun isAccessDeniedError(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.any { cause ->
        (cause is SMBApiException && cause.status == NtStatus.STATUS_ACCESS_DENIED) ||
            (cause is ServerException && cause.failure == ServerFailure.FORBIDDEN)
    }

private fun isAuthSessionError(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.any { cause ->
        (cause is SMBApiException && (
            cause.status == NtStatus.STATUS_LOGON_FAILURE ||
                cause.status == NtStatus.STATUS_USER_SESSION_DELETED ||
                cause.status == NtStatus.STATUS_NETWORK_SESSION_EXPIRED ||
                cause.status == NtStatus.STATUS_ACCOUNT_DISABLED
            )) ||
            (cause is ServerException && cause.failure == ServerFailure.AUTH_REQUIRED)
    }

private fun isAuthOrAccessError(error: Throwable): Boolean =
    isAccessDeniedError(error) || isAuthSessionError(error)

private fun openSrvsvcPipe(ipc: PipeShare, host: String, deadlineMs: Long): NamedPipe {
    val accessModes = listOf(
        EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
        EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_WRITE_DATA),
        EnumSet.of(AccessMask.MAXIMUM_ALLOWED),
    )
    var lastError: Throwable? = null
    for (mask in accessModes) {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("SMB share enumeration interrupted opening srvsvc on $host")
        }
        if (System.currentTimeMillis() >= deadlineMs) {
            throw java.util.concurrent.TimeoutException("Timed out opening srvsvc pipe on $host")
        }
        try {
            return ipc.open(
                "srvsvc",
                SMB2ImpersonationLevel.Impersonation,
                mask,
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
        } catch (error: Throwable) {
            if (isTimeoutOrInterruptError(error)) throw error
            lastError = error
        }
    }
    throw lastError ?: IllegalStateException("Unable to open srvsvc pipe")
}

private fun exchangeWriteRead(
    srvsvc: NamedPipe,
    requestPdu: ByteArray,
    host: String,
    deadlineMs: Long,
): List<ByteArray> {
    srvsvc.write(requestPdu)
    return readDceRpcFragments(srvsvc, host, deadlineMs)
}

private fun exchangeTransact(
    srvsvc: NamedPipe,
    requestPdu: ByteArray,
    host: String,
    deadlineMs: Long,
): List<ByteArray> {
    val first = srvsvc.transact(requestPdu)
    if (first.size < DCERPC_HEADER_SIZE) return emptyList()
    val fragments = mutableListOf(first)
    val currentFlags = first[3].toInt() and 0xFF
    val ptype = first[2]
    if (ptype != DCERPC_PTYPE_BIND_ACK && ptype != DCERPC_PTYPE_FAULT && (currentFlags and DCERPC_FLAG_LAST_FRAG) == 0) {
        fragments += readDceRpcFragments(srvsvc, host, deadlineMs)
    }
    return fragments
}

private fun readDceRpcFragments(srvsvc: NamedPipe, host: String, deadlineMs: Long): List<ByteArray> {
    val fragments = mutableListOf<ByteArray>()
    val pending = ByteArrayOutputStream()
    val readBuf = ByteArray(PIPE_READ_BUFFER_SIZE)
    var buffered = ByteArray(0)
    var offset = 0

    fun available(): Int = buffered.size - offset

    fun ensureBytes(needed: Int): Boolean {
        while (available() < needed) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("SMB share enumeration interrupted reading from $host")
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                throw java.util.concurrent.TimeoutException("Timed out reading SMB share list from $host")
            }
            val read = srvsvc.read(readBuf)
            if (read <= 0) return false
            if (available() == 0) {
                buffered = readBuf.copyOf(read)
                offset = 0
            } else {
                pending.reset()
                pending.write(buffered, offset, available())
                pending.write(readBuf, 0, read)
                buffered = pending.toByteArray()
                offset = 0
            }
        }
        return true
    }

    repeat(MAX_RPC_FRAGMENTS) {
        if (!ensureBytes(DCERPC_HEADER_SIZE)) return fragments
        val fragLen = ((buffered[offset + 8].toInt() and 0xFF) or
            ((buffered[offset + 9].toInt() and 0xFF) shl 8))
        if (fragLen < DCERPC_HEADER_SIZE || fragLen > 1024 * 1024) return fragments
        if (!ensureBytes(fragLen)) return fragments
        val frag = buffered.copyOfRange(offset, offset + fragLen)
        offset += fragLen
        fragments += frag
        val ptype = frag[2]
        val flags = frag[3].toInt() and 0xFF
        if (ptype == DCERPC_PTYPE_BIND_ACK || ptype == DCERPC_PTYPE_FAULT || (flags and DCERPC_FLAG_LAST_FRAG) != 0) {
            return fragments
        }
    }
    return fragments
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
    serverHost: String?,
    callId: Int = 2,
): ByteArray = buildNetrShareEnumPdu(level = 1, serverHost = serverHost, callId = callId)

internal fun buildNetrShareEnumLevel0Pdu(
    serverHost: String?,
    callId: Int = 2,
): ByteArray = buildNetrShareEnumPdu(level = 0, serverHost = serverHost, callId = callId)

private fun buildNetrShareEnumPdu(
    level: Int,
    serverHost: String?,
    callId: Int,
): ByteArray {
    val stub = ByteArrayOutputStream()
    // [in, unique, string] server_unc: "\\\\host\u0000" or NULL
    if (serverHost.isNullOrBlank()) {
        writeU32Le(stub, 0)
    } else {
        writeUniqueUtf16NdrString(stub, "\\\\$serverHost", pointerId = 0x00020000)
    }
    // [in, out] LPSHARE_ENUM_STRUCT info_struct (Level, switch, Container ptr!=0, EntriesRead=0, Buffer=NULL)
    writeU32Le(stub, level)
    writeU32Le(stub, level)
    writeU32Le(stub, 0x00020004)
    writeU32Le(stub, 0)
    writeU32Le(stub, 0)
    // [in] PreferedMaximumLength = MAX_PREFERRED_LENGTH (-1)
    writeU32Le(stub, -1)
    // [in, out, unique] ResumeHandle = non-null pointer to 0
    writeU32Le(stub, 0x00020008)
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

internal fun parseNetrShareEnumLevel1Responses(pdus: List<ByteArray>): List<SmbDiscoveredShare> =
    parseNetrShareEnumLevel1ResponsesDetailed(pdus).shares

internal fun parseNetrShareEnumLevel0Response(pdu: ByteArray): List<SmbDiscoveredShare> =
    parseNetrShareEnumLevel0ResponsesDetailed(listOf(pdu)).shares

internal fun parseNetrShareEnumLevel1ResponsesDetailed(pdus: List<ByteArray>): ShareEnumParseResult {
    val stub = extractDceRpcStub(pdus) ?: return ShareEnumParseResult(emptyList())
    return parseNetrShareEnumLevel1Stub(stub)
}

internal fun parseNetrShareEnumLevel0ResponsesDetailed(pdus: List<ByteArray>): ShareEnumParseResult {
    val stub = extractDceRpcStub(pdus) ?: return ShareEnumParseResult(emptyList())
    return parseNetrShareEnumLevel0Stub(stub)
}

private fun extractDceRpcStub(pdus: List<ByteArray>): ByteArray? {
    if (pdus.isEmpty()) return null
    val stubOut = ByteArrayOutputStream()
    for (pdu in pdus) {
        if (pdu.size < DCERPC_RESPONSE_HEADER_SIZE) return null
        if (pdu[0].toInt() != 5 || pdu[2] != DCERPC_PTYPE_RESPONSE) return null
        val buf = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN)
        val fragLen = (buf.getShort(8).toInt() and 0xFFFF).coerceAtMost(pdu.size)
        val authLen = buf.getShort(10).toInt() and 0xFFFF
        val stubEnd = (fragLen - authLen).coerceAtLeast(DCERPC_RESPONSE_HEADER_SIZE)
        stubOut.write(pdu, DCERPC_RESPONSE_HEADER_SIZE, stubEnd - DCERPC_RESPONSE_HEADER_SIZE)
    }
    return stubOut.toByteArray()
}

private fun parseNetrShareEnumLevel1Stub(stub: ByteArray): ShareEnumParseResult {
    val reader = NdrReader(stub)
    val level = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (level != 1) return ShareEnumParseResult(emptyList())
    val switchLevel = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (switchLevel != 1) return ShareEnumParseResult(emptyList())
    val containerPtr = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (containerPtr == 0) {
        return ShareEnumParseResult(emptyList(), statusCode = reader.readTrailingStatus())
    }
    val entriesRead = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    val bufferPtr = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (entriesRead <= 0 || entriesRead > 4096 || bufferPtr == 0) {
        return ShareEnumParseResult(emptyList(), statusCode = reader.readTrailingStatus())
    }
    val maxCount = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    val entryCount = entriesRead.coerceAtMost(maxCount)

    data class RawShareEntry(val netNamePtr: Int, val type: Int, val remarkPtr: Int)

    val entries = ArrayList<RawShareEntry>(entryCount)
    repeat(entryCount) {
        val netNamePtr = reader.readU32() ?: return ShareEnumParseResult(emptyList())
        val type = reader.readU32() ?: return ShareEnumParseResult(emptyList())
        val remarkPtr = reader.readU32() ?: return ShareEnumParseResult(emptyList())
        entries += RawShareEntry(netNamePtr, type, remarkPtr)
    }

    val seen = mutableSetOf<String>()
    val result = mutableListOf<SmbDiscoveredShare>()
    for (entry in entries) {
        val name = if (entry.netNamePtr != 0) reader.readConformantVaryingUtf16String().orEmpty() else ""
        val comment = if (entry.remarkPtr != 0) reader.readConformantVaryingUtf16String().orEmpty() else ""
        if (name.isBlank()) continue
        if ((entry.type and STYPE_SPECIAL) != 0) continue
        if ((entry.type and STYPE_TYPE_MASK) != STYPE_DISKTREE) continue
        if (name.endsWith('$')) continue
        if (seen.add(name.lowercase())) {
            result += SmbDiscoveredShare(name = name, comment = comment)
        }
    }
    val statusCode = reader.readTrailingStatus()
    return ShareEnumParseResult(result.sortedBy { it.name.lowercase() }, statusCode = statusCode)
}

private fun parseNetrShareEnumLevel0Stub(stub: ByteArray): ShareEnumParseResult {
    val reader = NdrReader(stub)
    val level = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (level != 0) return ShareEnumParseResult(emptyList())
    val switchLevel = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (switchLevel != 0) return ShareEnumParseResult(emptyList())
    val containerPtr = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (containerPtr == 0) {
        return ShareEnumParseResult(emptyList(), statusCode = reader.readTrailingStatus())
    }
    val entriesRead = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    val bufferPtr = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    if (entriesRead <= 0 || entriesRead > 4096 || bufferPtr == 0) {
        return ShareEnumParseResult(emptyList(), statusCode = reader.readTrailingStatus())
    }
    val maxCount = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    val entryCount = entriesRead.coerceAtMost(maxCount)

    val netNamePtrs = IntArray(entryCount)
    for (i in 0 until entryCount) {
        netNamePtrs[i] = reader.readU32() ?: return ShareEnumParseResult(emptyList())
    }

    val seen = mutableSetOf<String>()
    val result = mutableListOf<SmbDiscoveredShare>()
    for (ptr in netNamePtrs) {
        val name = if (ptr != 0) reader.readConformantVaryingUtf16String().orEmpty() else ""
        if (name.isBlank()) continue
        if (name.endsWith('$')) continue
        if (seen.add(name.lowercase())) {
            result += SmbDiscoveredShare(name = name)
        }
    }
    val statusCode = reader.readTrailingStatus()
    return ShareEnumParseResult(result.sortedBy { it.name.lowercase() }, statusCode = statusCode)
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

    fun readTrailingStatus(): Int? {
        // TotalEntries (u32), ResumeHandle ptr (u32) + optional value (u32), then NET_API_STATUS (u32)
        if (data.size < 4) return null
        val statusOffset = data.size - 4
        if (statusOffset < offset) return null
        return (data[statusOffset].toInt() and 0xFF) or
            ((data[statusOffset + 1].toInt() and 0xFF) shl 8) or
            ((data[statusOffset + 2].toInt() and 0xFF) shl 16) or
            ((data[statusOffset + 3].toInt() and 0xFF) shl 24)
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
