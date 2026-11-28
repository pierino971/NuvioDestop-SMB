package com.nuvio.app.features.servers.smb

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

    private fun writeDnsName(out: ByteArrayOutputStream, labels: List<String>) {
        for (label in labels) {
            val bytes = label.encodeToByteArray()
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }
}
