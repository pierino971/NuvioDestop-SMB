package com.nuvio.app.features.servers.smb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmSmbDiscoveryAndShareEnumTest {
    @Test
    fun parsesHostOnlySmbAddressesAndRejectsFullShareAddresses() {
        val plain = SmbLocation.parseHostOnly("smb://192.168.1.50")
        assertEquals("192.168.1.50", plain?.host)
        assertEquals(445, plain?.port)
        assertEquals("smb://192.168.1.50", plain?.baseAddress)

        val unc = SmbLocation.parseHostOnly("\\\\nas.local\\")
        assertEquals("nas.local", unc?.host)
        assertEquals("smb://nas.local", unc?.baseAddress)

        val withCreds = SmbLocation.parseHostOnly("smb://WORKGROUP%5Calice:pass@10.0.0.4:1445/")
        assertEquals("10.0.0.4", withCreds?.host)
        assertEquals(1445, withCreds?.port)
        assertEquals("WORKGROUP", withCreds?.embeddedDomain)
        assertEquals("alice", withCreds?.embeddedUsername)
        assertEquals("pass", withCreds?.embeddedPassword)
        assertEquals("smb://10.0.0.4:1445", withCreds?.baseAddress)

        assertNull(SmbLocation.parseHostOnly("smb://192.168.1.50/Media"))
        assertNull(SmbLocation.parseHostOnly(""))
    }

    @Test
    fun parsesMdnsResponseWithCompressedLabelsSrvAndARecords() {
        val query = buildMdnsPtrQuery(unicastResponse = true)
        assertEquals(0x80, query[query.size - 2].toInt() and 0xFF)
        assertEquals(0x01, query[query.size - 1].toInt() and 0xFF)

        val out = ByteArrayOutputStream()
        // Header: ID=0, Flags=0x8400 (response + AA), QD=0, AN=1, NS=0, AR=2
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 2))
        // PTR owner: _smb._tcp.local. (offset 12)
        val ptrOwnerOffset = out.size()
        writeDnsName(out, listOf("_smb", "_tcp", "local"))
        out.write(byteArrayOf(0, 12, 0, 1, 0, 0, 0, 120)) // PTR, IN, TTL=120
        val instanceOffset = out.size() + 2
        val instanceName = byteArrayOf(8, 'H'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 'e'.code.toByte(), ' '.code.toByte(), 'N'.code.toByte(), 'A'.code.toByte(), 'S'.code.toByte(), 0xC0.toByte(), ptrOwnerOffset.toByte())
        out.write(byteArrayOf(0, instanceName.size.toByte()))
        out.write(instanceName)

        // Additional SRV: instance pointer -> target nas.local port 445
        out.write(byteArrayOf(0xC0.toByte(), instanceOffset.toByte()))
        out.write(byteArrayOf(0, 33, 0, 1, 0, 0, 0, 120)) // SRV
        val targetOffset = out.size() + 2 + 6
        val srvRdata = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0, 0x01, 0xBD.toByte())) // prio=0, weight=0, port=445
            writeDnsName(this, listOf("nas", "local"))
        }.toByteArray()
        out.write(byteArrayOf(0, srvRdata.size.toByte()))
        out.write(srvRdata)

        // Additional A: nas.local -> 192.168.1.77
        out.write(byteArrayOf(0xC0.toByte(), targetOffset.toByte()))
        out.write(byteArrayOf(0, 1, 0, 1, 0, 0, 0, 120, 0, 4)) // A, len=4
        out.write(byteArrayOf(192.toByte(), 168.toByte(), 1, 77))

        val parsed = parseMdnsResponse(out.toByteArray())
        assertEquals(1, parsed.size)
        assertEquals("192.168.1.77", parsed[0].host)
        assertEquals(445, parsed[0].port)
        assertEquals("Home NAS", parsed[0].name)
        assertEquals(setOf(SmbDiscoverySource.MDNS), parsed[0].sources)
    }

    @Test
    fun parsesNetbiosNodeStatusResponsePickingUniqueFileServerName() {
        val query = buildNbstatQuery(0x1234)
        assertEquals(50, query.size)

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x12, 0x34, 0x84.toByte(), 0x00, 0, 0, 0, 1, 0, 0, 0, 0))
        // Answer name "*" compressed/explicit
        out.write(32); out.write('C'.code); out.write('K'.code); repeat(30) { out.write('A'.code) }; out.write(0)
        // TYPE=0x0021, CLASS=1, TTL=0, RDLENGTH = 1 + 2*18 = 37
        out.write(byteArrayOf(0, 0x21, 0, 1, 0, 0, 0, 0, 0, 37))
        out.write(2) // num names
        // Entry 1: WORKGROUP (group flag 0x8000)
        out.write("WORKGROUP      ".toByteArray(Charsets.US_ASCII))
        out.write(0x00)
        out.write(byteArrayOf(0x84.toByte(), 0x00))
        // Entry 2: MEDIASERVER (unique file server 0x20, flags 0x0400)
        out.write("MEDIASERVER    ".toByteArray(Charsets.US_ASCII))
        out.write(0x20)
        out.write(byteArrayOf(0x04, 0x00))

        assertEquals("MEDIASERVER", parseNbstatResponse(out.toByteArray()))
    }

    @Test
    fun mergesDiscoveredServerPreferringFriendlyName() {
        val raw = DiscoveredSmbServer("192.168.1.20", 445, "192.168.1.20", setOf(SmbDiscoverySource.LAN_SCAN))
        val named = DiscoveredSmbServer("192.168.1.20", 445, "SYNOLOGY", setOf(SmbDiscoverySource.NETBIOS))
        val merged = mergeDiscoveredServer(raw, named)
        assertEquals("SYNOLOGY", merged.name)
        assertEquals(setOf(SmbDiscoverySource.LAN_SCAN, SmbDiscoverySource.NETBIOS), merged.sources)
    }

    @Test
    fun buildsSrvsvcBindAndParsesNetrShareEnumLevel1Response() {
        val bindPdu = buildSrvsvcBindPdu(callId = 1)
        assertEquals(72, bindPdu.size)

        val ack = ByteArray(68).also {
            it[0] = 5
            it[2] = 12 // BIND_ACK
            it[24] = 13 // sec addr len ("\\pipe\\srvsvc\0")
            // aligned offset = ((24 + 2 + 13 + 3) / 4) * 4 = 40 -> result count = 1, first result = 0 (acceptance)
            it[40] = 1
        }
        assertTrue(isSrvsvcBindAck(ack))
        assertFalse(isSrvsvcBindAck(byteArrayOf(5, 0, 13, 0)))

        val req = buildNetrShareEnumLevel1Pdu("192.168.1.50", callId = 2)
        assertEquals(0, req[2].toInt())
        assertEquals(15, ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN).getShort(22).toInt())

        // Build synthetic NetrShareEnum level 1 response with 3 shares: IPC$ (IPC), Media (disk), Movies (disk)
        val stub = ByteArrayOutputStream()
        fun u32(v: Int) {
            stub.write(v and 0xFF); stub.write((v ushr 8) and 0xFF)
            stub.write((v ushr 16) and 0xFF); stub.write((v ushr 24) and 0xFF)
        }
        fun ndrUtf16(s: String) {
            val withNull = "$s\u0000"
            val len = withNull.length
            u32(len); u32(0); u32(len)
            for (c in withNull) {
                stub.write(c.code and 0xFF); stub.write((c.code ushr 8) and 0xFF)
            }
            repeat((4 - (len * 2) % 4) % 4) { stub.write(0) }
        }
        u32(1) // level
        u32(1) // switch
        u32(0x00020000) // container ptr
        u32(3) // entries_read
        u32(0x00020004) // buffer ptr
        u32(3) // max_count
        // Entry 1: IPC$ type = 3 (STYPE_IPC) + 0x80000000 (special)
        u32(0x00020008); u32(0x80000003.toInt()); u32(0x0002000C)
        // Entry 2: Media (disk = 0, no remark)
        u32(0x00020010); u32(0); u32(0)
        // Entry 3: Movies (disk = 0, with remark)
        u32(0x00020014); u32(0); u32(0x00020018)
        // Deferred strings in struct order:
        ndrUtf16("IPC$")
        ndrUtf16("Remote IPC")
        ndrUtf16("Media")
        ndrUtf16("Movies")
        ndrUtf16("Film Library")
        u32(3) // TotalEntries
        u32(0) // ResumeHandle
        u32(0) // NERR_Success

        val stubBytes = stub.toByteArray()
        val respPdu = ByteBuffer.allocate(24 + stubBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(5); put(0); put(2); put(3)
            putInt(0x00000010)
            putShort((24 + stubBytes.size).toShort())
            putShort(0)
            putInt(2)
            putInt(stubBytes.size)
            putShort(0); putShort(0)
            put(stubBytes)
        }.array()

        val shares = parseNetrShareEnumLevel1Response(respPdu)
        assertEquals(listOf(SmbDiscoveredShare("Media", ""), SmbDiscoveredShare("Movies", "Film Library")), shares)
    }

    @Test
    fun parsesNetrShareEnumLevel0AndAccessDeniedAndClusterDiskShares() {
        val level0Req = buildNetrShareEnumLevel0Pdu(serverHost = null, callId = 3)
        assertEquals(0, level0Req[2].toInt())
        assertEquals(15, ByteBuffer.wrap(level0Req).order(ByteOrder.LITTLE_ENDIAN).getShort(22).toInt())

        val stub0 = ByteArrayOutputStream()
        fun u32(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
        }
        fun ndrUtf16(out: ByteArrayOutputStream, s: String) {
            val withNull = "$s\u0000"
            val len = withNull.length
            u32(out, len); u32(out, 0); u32(out, len)
            for (c in withNull) {
                out.write(c.code and 0xFF); out.write((c.code ushr 8) and 0xFF)
            }
            repeat((4 - (len * 2) % 4) % 4) { out.write(0) }
        }
        u32(stub0, 0) // level 0
        u32(stub0, 0) // switch 0
        u32(stub0, 0x00020000) // container ptr
        u32(stub0, 2) // entries_read
        u32(stub0, 0x00020004) // buffer ptr
        u32(stub0, 2) // max_count
        u32(stub0, 0x00020008) // IPC$
        u32(stub0, 0x0002000C) // Series
        ndrUtf16(stub0, "IPC$")
        ndrUtf16(stub0, "Series")
        u32(stub0, 2) // TotalEntries
        u32(stub0, 0) // ResumeHandle
        u32(stub0, 0) // NERR_Success

        val stub0Bytes = stub0.toByteArray()
        val resp0Pdu = ByteBuffer.allocate(24 + stub0Bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(5); put(0); put(2); put(3)
            putInt(0x00000010)
            putShort((24 + stub0Bytes.size).toShort())
            putShort(0)
            putInt(3)
            putInt(stub0Bytes.size)
            putShort(0); putShort(0)
            put(stub0Bytes)
        }.array()
        assertEquals(listOf(SmbDiscoveredShare("Series", "")), parseNetrShareEnumLevel0Response(resp0Pdu))

        // Level 1 ERROR_ACCESS_DENIED (status = 5) with 0 entries
        val deniedStub = ByteArrayOutputStream()
        u32(deniedStub, 1) // level
        u32(deniedStub, 1) // switch
        u32(deniedStub, 0x00020000) // container ptr
        u32(deniedStub, 0) // entries_read
        u32(deniedStub, 0) // buffer ptr = null
        u32(deniedStub, 0) // TotalEntries
        u32(deniedStub, 0) // ResumeHandle
        u32(deniedStub, 5) // ERROR_ACCESS_DENIED
        val deniedBytes = deniedStub.toByteArray()
        val deniedPdu = ByteBuffer.allocate(24 + deniedBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(5); put(0); put(2); put(3)
            putInt(0x00000010)
            putShort((24 + deniedBytes.size).toShort())
            putShort(0)
            putInt(4)
            putInt(deniedBytes.size)
            putShort(0); putShort(0)
            put(deniedBytes)
        }.array()
        val deniedResult = parseNetrShareEnumLevel1ResponsesDetailed(listOf(deniedPdu))
        assertTrue(deniedResult.shares.isEmpty())
        assertEquals(5, deniedResult.statusCode)
    }

    @Test
    fun parsesManualSmbAddressesWithMixedSlashesQuotesAndBackslashSchemes() {
        val mixed = SmbLocation.parse("smb://192.168.1.50\\Media\\Movies")
        assertEquals("192.168.1.50", mixed.location.host)
        assertEquals("Media", mixed.location.share)
        assertEquals("Movies", mixed.location.basePath)

        val quoted = SmbLocation.parse("\"\\\\192.168.1.50\\My Share\\TV\"")
        assertEquals("192.168.1.50", quoted.location.host)
        assertEquals("My Share", quoted.location.share)
        assertEquals("TV", quoted.location.basePath)

        val credMixed = SmbLocation.parse("smb://WORKGROUP\\alice:secret@10.0.0.5\\Media\\4K")
        assertEquals("WORKGROUP", credMixed.embeddedDomain)
        assertEquals("alice", credMixed.embeddedUsername)
        assertEquals("secret", credMixed.embeddedPassword)
        assertEquals("10.0.0.5", credMixed.location.host)
        assertEquals("Media", credMixed.location.share)
        assertEquals("4K", credMixed.location.basePath)

        val backslashScheme = SmbLocation.parse("smb:\\\\192.168.1.50\\Videos")
        assertEquals("192.168.1.50", backslashScheme.location.host)
        assertEquals("Videos", backslashScheme.location.share)

        val uncWithAt = SmbLocation.parse("\\\\192.168.1.50\\Media\\user@home")
        assertEquals("192.168.1.50", uncWithAt.location.host)
        assertEquals("Media", uncWithAt.location.share)
        assertEquals("user@home", uncWithAt.location.basePath)
        assertEquals("", uncWithAt.embeddedUsername)
        assertEquals("", uncWithAt.embeddedDomain)

        val uncShareWithAt = SmbLocation.parse("\\\\nas\\share@1")
        assertEquals("nas", uncShareWithAt.location.host)
        assertEquals("share@1", uncShareWithAt.location.share)
        assertEquals("", uncShareWithAt.embeddedUsername)

        val mixedWithAtInPath = SmbLocation.parse("smb://192.168.1.50\\Media\\user@home")
        assertEquals("192.168.1.50", mixedWithAtInPath.location.host)
        assertEquals("Media", mixedWithAtInPath.location.share)
        assertEquals("user@home", mixedWithAtInPath.location.basePath)
        assertEquals("", mixedWithAtInPath.embeddedUsername)

        val bareIpv6Host = SmbLocation.parseHostOnly("fd00::10")
        assertEquals("fd00::10", bareIpv6Host?.host)
        assertEquals(445, bareIpv6Host?.port)
        assertEquals("smb://[fd00::10]", bareIpv6Host?.baseAddress)

        val bareIpv6Share = SmbLocation.parse("smb://fd00::10/Media")
        assertEquals("fd00::10", bareIpv6Share.location.host)
        assertEquals(445, bareIpv6Share.location.port)
        assertEquals("Media", bareIpv6Share.location.share)
    }

    @Test
    fun cancellingTestConnectionClosesIsolatedClientImmediately() {
        val connectEntered = java.util.concurrent.CountDownLatch(1)
        val clientClosed = java.util.concurrent.CountDownLatch(1)
        val clientFactory: () -> com.hierynomus.smbj.SMBClient = {
            object : com.hierynomus.smbj.SMBClient() {
                override fun connect(hostname: String, port: Int): com.hierynomus.smbj.connection.Connection {
                    connectEntered.countDown()
                    clientClosed.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    throw java.io.IOException("Socket closed on cancel")
                }

                override fun close() {
                    clientClosed.countDown()
                    super.close()
                }
            }
        }
        val transport = JvmSmbTransport(clientFactory = clientFactory)
        val location = SmbLocation.parse("smb://192.168.1.250/HungDisk").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)

        runBlocking {
            val job = launch(Dispatchers.Default) {
                transport.testConnection(location, creds)
            }
            assertTrue(connectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
            job.join()
            assertTrue(clientClosed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test
    fun preservesSharedHandleOnTimeoutOnlyWhenOtherUsersAreActiveAndHandleIsAlive() {
        val wrappedTimeout = com.hierynomus.protocol.transport.TransportException(
            java.util.concurrent.TimeoutException("SMB2 request timed out"),
        )
        val nonTimeoutIo = java.io.IOException("Connection reset by peer")

        // Shared live handle with another active user -> preserve to avoid evicting live walk/stream readers
        assertTrue(
            JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(
                error = wrappedTimeout,
                activeUsers = 2,
                evicted = false,
                handleAlive = true,
            ),
        )
        // Solo user -> evict and retry on fresh connection
        assertFalse(
            JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(
                error = wrappedTimeout,
                activeUsers = 1,
                evicted = false,
                handleAlive = true,
            ),
        )
        // Underlying TCP/share dead -> must NOT preserve
        assertFalse(
            JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(
                error = wrappedTimeout,
                activeUsers = 2,
                evicted = false,
                handleAlive = false,
            ),
        )
        // Already evicted -> must NOT preserve
        assertFalse(
            JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(
                error = wrappedTimeout,
                activeUsers = 2,
                evicted = true,
                handleAlive = true,
            ),
        )
        // Non-timeout IO error -> must NOT preserve even when shared & alive
        assertFalse(
            JvmSmbTransport.shouldPreserveSharedHandleOnTimeout(
                error = nonTimeoutIo,
                activeUsers = 2,
                evicted = false,
                handleAlive = true,
            ),
        )
    }

    @Test
    fun shareEnumeratorPropagatesTimeoutExceptionWhenDeadlineExpiredInsteadOfReturningEmptyList() {
        assertTrue(JvmSmbTransport.isTimeoutError(java.net.SocketTimeoutException("Read timed out")))
        assertTrue(JvmSmbTransport.isTimeoutError(java.util.concurrent.TimeoutException("Timed out")))

        // Verify enumerateSharesOverSession throws TimeoutException when deadlineMs is in the past
        // instead of silently returning emptyList() ("no shares detected").
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val stubSession = unsafe.allocateInstance(com.hierynomus.smbj.session.Session::class.java) as com.hierynomus.smbj.session.Session
        var threwTimeout = false
        try {
            enumerateSharesOverSession(
                session = stubSession,
                host = "192.168.1.99",
                deadlineMs = System.currentTimeMillis() - 1_000L,
            )
        } catch (_: java.util.concurrent.TimeoutException) {
            threwTimeout = true
        }
        assertTrue(threwTimeout, "Expired share enumeration deadline must throw TimeoutException instead of emptyList()")
    }

    @Test
    fun mapSmbExceptionPreservesTimeoutCauseAndRetriesInitialSleepingDiskTimeout() = runBlocking {
        // 1. mapSmbException MUST preserve the underlying timeout cause so withShare/listShares retry logic detects it
        val mappedSockTimeout = JvmSmbTransport.mapSmbException(java.net.SocketTimeoutException("disk spinning up"))
        assertEquals(com.nuvio.app.features.servers.ServerFailure.UNREACHABLE, mappedSockTimeout.failure)
        assertTrue(
            JvmSmbTransport.isTimeoutError(mappedSockTimeout),
            "mapSmbException must preserve SocketTimeoutException in cause chain",
        )
        val mappedTimeout = JvmSmbTransport.mapSmbException(java.util.concurrent.TimeoutException("SMB2 timeout"))
        assertEquals(com.nuvio.app.features.servers.ServerFailure.UNREACHABLE, mappedTimeout.failure)
        assertTrue(
            JvmSmbTransport.isTimeoutError(mappedTimeout),
            "mapSmbException must preserve TimeoutException in cause chain",
        )

        // 2. withShare (via testConnection) must retry ONCE when initial connect throws SocketTimeoutException
        var pooledConnectAttempts = 0
        val pooledFactory = {
            object : com.hierynomus.smbj.SMBClient() {
                override fun connect(hostname: String, port: Int): com.hierynomus.smbj.connection.Connection {
                    pooledConnectAttempts++
                    if (pooledConnectAttempts == 1) {
                        throw java.net.SocketTimeoutException("Sleeping NAS initial connect timeout")
                    }
                    throw com.nuvio.app.features.servers.ServerException(
                        com.nuvio.app.features.servers.ServerFailure.FORBIDDEN,
                        "Reached second attempt cleanly",
                    )
                }
            }
        }
        var discoveryConnectAttempts = 0
        val discoveryFactory = {
            object : com.hierynomus.smbj.SMBClient() {
                override fun connect(hostname: String, port: Int): com.hierynomus.smbj.connection.Connection {
                    discoveryConnectAttempts++
                    if (discoveryConnectAttempts == 1) {
                        throw java.net.SocketTimeoutException("Sleeping NAS share enum timeout")
                    }
                    throw com.nuvio.app.features.servers.ServerException(
                        com.nuvio.app.features.servers.ServerFailure.FORBIDDEN,
                        "Reached second discovery attempt cleanly",
                    )
                }
            }
        }
        val transport = JvmSmbTransport(
            clientFactory = pooledFactory,
            discoveryClientFactory = discoveryFactory,
        )
        try {
            val location = SmbLocation.parse("smb://192.168.1.50/Media").location
            val creds = SmbCredentials.fromInputs("user", "pass", "", guest = false)
            var testConnErr: com.nuvio.app.features.servers.ServerException? = null
            try {
                transport.testConnection(location, creds)
            } catch (err: com.nuvio.app.features.servers.ServerException) {
                testConnErr = err
            }
            assertEquals(2, pooledConnectAttempts, "withShare must retry once after initial SocketTimeoutException")
            assertEquals(com.nuvio.app.features.servers.ServerFailure.FORBIDDEN, testConnErr?.failure)

            var listSharesErr: com.nuvio.app.features.servers.ServerException? = null
            try {
                transport.listShares("192.168.1.50", 445, creds)
            } catch (err: com.nuvio.app.features.servers.ServerException) {
                listSharesErr = err
            }
            assertEquals(2, discoveryConnectAttempts, "listShares must retry once after initial SocketTimeoutException while budget remains")
            assertEquals(com.nuvio.app.features.servers.ServerFailure.FORBIDDEN, listSharesErr?.failure)
        } finally {
            transport.shutdown()
        }
    }

    private fun writeDnsName(out: ByteArrayOutputStream, labels: List<String>) {
        for (label in labels) {
            val bytes = label.encodeToByteArray()
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }
}
