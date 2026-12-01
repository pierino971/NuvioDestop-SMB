package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.smb.SmbCredentials
import com.nuvio.app.features.servers.smb.SmbDiscoveredShare
import com.nuvio.app.features.servers.smb.SmbFileEntry
import com.nuvio.app.features.servers.smb.SmbLocation
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TailscaleModelsAndBridgeTest {
    private val endpoint = TailscaleBridgeEndpoint(
        controlBaseUrl = "http://127.0.0.1:41234",
        socksPort = 41235,
        authToken = "secret-token-123",
        stateDir = "/tmp/ts",
    )

    @Test
    fun detectsTailscaleCgnatMagicDnsUlaAndKnownPeers() {
        val peers = listOf(
            TailscalePeer(
                hostName = "home-nas",
                dnsName = "home-nas.tail1234.ts.net.",
                tailscaleIp = "100.100.10.5",
                online = true,
            ),
        )

        assertTrue(isTailscaleHost("100.64.0.1"))
        assertTrue(isTailscaleHost("100.127.255.254"))
        assertTrue(isTailscaleHost("fd7a:115c:a1e0::42"))
        assertTrue(isTailscaleHost("[fd7a:115c:a1e0::42]"))
        assertTrue(isTailscaleHost("nas.tail1234.ts.net"))
        assertTrue(isTailscaleHost("home-nas", peers))
        assertTrue(isTailscaleHost("home-nas.tail1234.ts.net", peers))

        assertFalse(isTailscaleHost("192.168.1.10", peers))
        assertFalse(isTailscaleHost("100.63.255.254", peers))
        assertFalse(isTailscaleHost("100.128.0.1", peers))
        assertFalse(isTailscaleHost("example.com", peers))
    }

    @Test
    fun bridgeClientSendsAuthHeaderAndParsesControlResponses() = runTest {
        val paths = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { req ->
                assertEquals("secret-token-123", req.headers["X-Nuvio-Bridge-Token"])
                paths += req.url.encodedPath
                val body = when (req.url.encodedPath) {
                    "/v1/start" -> """{"state":"needs_login","authUrl":"https://login.tailscale.com/a/xyz","socksPort":41235,"peers":[]}"""
                    "/v1/status" -> """{"state":"connected","selfIp":"100.77.1.2","hostname":"nuvio-mac","tailnetName":"example.ts.net","socksPort":41235,"peers":[{"hostName":"nas","dnsName":"nas.example.ts.net","tailscaleIp":"100.77.1.10","online":true,"os":"linux"}]}"""
                    else -> """{"state":"stopped","socksPort":41235,"peers":[]}"""
                }
                respond(
                    content = body,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )
        val bridge = TailscaleBridgeClient(endpoint, client)

        val started = bridge.start("nuvio-mac")
        assertEquals("needs_login", started.state)
        assertEquals("https://login.tailscale.com/a/xyz", started.authUrl)

        val status = bridge.status()
        assertEquals("connected", status.state)
        assertEquals("100.77.1.2", status.selfIp)
        assertEquals(1, status.peers.size)
        assertEquals("nas", status.peers[0].displayName)

        val stopped = bridge.stop()
        assertEquals("stopped", stopped.state)
        assertEquals(listOf("/v1/start", "/v1/status", "/v1/stop"), paths)
    }

    @Test
    fun bridgeSmbTransportDelegatesOperationsAndMapsAuthFailure() = runTest {
        val mockHttp = HttpClient(
            MockEngine { req ->
                assertEquals("secret-token-123", req.headers["X-Nuvio-Bridge-Token"])
                when (req.url.encodedPath) {
                    "/v1/smb/test" -> respondJson("""{"serverName":"100.77.1.10"}""")
                    "/v1/smb/list" -> respondJson("""[{"relativePath":"Movies","name":"Movies","isDirectory":true,"sizeBytes":0,"lastModifiedEpochMs":1000}]""")
                    "/v1/smb/read-text" -> respondJson("""{"found":true,"content":"<movie><title>Matrix</title></movie>"}""")
                    "/v1/smb/list-shares" -> respondJson("""[{"name":"Media","comment":""}]""")
                    "/v1/smb/open-stream" -> respondJson("""{"token":"tok-1","url":"http://127.0.0.1:41234/v1/smb/stream/tok-1/movie.mkv"}""")
                    else -> respond(
                        content = """{"failure":"AUTH_REQUIRED","message":"bad password"}""",
                        status = HttpStatusCode.BadGateway,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            },
        )
        val transport = BridgeSmbTransport(endpointProvider = { endpoint }, httpClient = mockHttp)
        val loc = SmbLocation(host = "100.77.1.10", share = "Media")
        val creds = SmbCredentials.fromInputs(username = "alice", password = "secret")

        assertEquals("100.77.1.10", transport.testConnection(loc, creds).serverName)
        assertEquals(
            listOf(SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 1000L)),
            transport.listDirectory(loc, creds, ""),
        )
        assertEquals("<movie><title>Matrix</title></movie>", transport.readTextFile(loc, creds, "Movies/movie.nfo"))
        assertEquals(listOf(SmbDiscoveredShare("Media", "")), transport.listShares("100.77.1.10", 445, creds))
        val stream = transport.openStreamUrl("c1", loc, creds, "Movies/movie.mkv", "movie.mkv", 1234L)
        assertEquals("tok-1", stream.token)
        assertTrue(stream.url.contains("/v1/smb/stream/tok-1/movie.mkv"))

        val authFailClient = TailscaleBridgeClient(
            endpoint,
            HttpClient(
                MockEngine {
                    respond(
                        content = """{"failure":"AUTH_REQUIRED","message":"STATUS_LOGON_FAILURE"}""",
                        status = HttpStatusCode.BadGateway,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                },
            ),
        )
        val ex = assertFailsWith<ServerException> { authFailClient.smbTest(loc, creds) }
        assertEquals(ServerFailure.AUTH_REQUIRED, ex.failure)

        val notFoundClient = TailscaleBridgeClient(
            endpoint,
            HttpClient(
                MockEngine {
                    respond(
                        content = """{"found":false,"content":""}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                },
            ),
        )
        assertNull(notFoundClient.smbReadText(loc, creds, "missing.nfo", 1024))
    }

    @Test
    fun parsesPeerSubnetRoutesFromBridgeStatus() = runTest {
        val client = HttpClient(
            MockEngine {
                respondJson(
                    """{"state":"connected","selfIp":"100.77.1.2","hostname":"nuvio-win","tailnetName":"alice@example.com","socksPort":41235,"peers":[{"hostName":"home-router","dnsName":"home-router.tail.ts.net","tailscaleIp":"100.77.1.10","online":true,"os":"linux","routes":["192.168.1.0/24","10.0.0.0/24"]}]}""",
                )
            },
        )
        val status = TailscaleBridgeClient(endpoint, client).status()
        assertEquals("alice@example.com", status.tailnetName)
        assertEquals(1, status.peers.size)
        assertEquals(listOf("192.168.1.0/24", "10.0.0.0/24"), status.peers.single().routes)
        assertTrue(isTailscaleHost("192.168.1.50", status.peers))
        assertTrue(isTailscaleHost("10.0.0.12", status.peers))
        assertFalse(isTailscaleHost("172.16.0.5", status.peers))
        assertFalse(isTailscaleOverlayHost("192.168.1.50", status.peers))
        assertTrue(isTailscaleOverlayHost("100.77.1.10", status.peers))
    }

    @Test
    fun parsesRecentLogsFromBridgeStatusAndMatchesIpv6Cidr() = runTest {
        val peers = listOf(
            TailscalePeer(
                hostName = "nas",
                tailscaleIp = "100.77.1.10",
                online = true,
                routes = listOf("fd00:42::/64"),
            ),
        )
        assertTrue(isTailscaleHost("fd00:42::10", peers))
        assertFalse(isTailscaleHost("fd00:43::10", peers))

        val exitNodePeers = listOf(
            TailscalePeer(
                hostName = "exit-node",
                tailscaleIp = "100.77.1.20",
                online = true,
                routes = listOf("0.0.0.0/0", "::/0"),
            ),
        )
        assertFalse(isTailscaleHost("192.168.1.1", exitNodePeers))
        assertFalse(isTailscaleHost("fd00:42::10", exitNodePeers))

        val client = HttpClient(
            MockEngine {
                respondJson(
                    """{"state":"error","error":"netmon failed","socksPort":41235,"peers":[],"recentLogs":["12:00:00 tsnet starting","12:00:01 netmon failed"]}""",
                )
            },
        )
        val status = TailscaleBridgeClient(endpoint, client).status()
        assertEquals("error", status.state)
        assertEquals(listOf("12:00:00 tsnet starting", "12:00:01 netmon failed"), status.recentLogs)
    }

    @Test
    fun resolvesTailscalePeerIpAndRegistersTailnetHost() = runTest {
        val peers = listOf(
            TailscalePeer(
                hostName = "home-pc",
                dnsName = "home-pc.tail1234.ts.net.",
                tailscaleIp = "100.77.1.10",
                online = false,
            ),
            TailscalePeer(
                hostName = "home-pc",
                dnsName = "home-pc.tail1234.ts.net.",
                tailscaleIp = "100.77.1.11",
                online = true,
            ),
        )
        assertEquals("100.77.1.11", resolveTailscalePeerIp("home-pc", peers))
        assertEquals("100.77.1.11", resolveTailscalePeerIp("home-pc.tail1234.ts.net", peers))
        assertNull(resolveTailscalePeerIp("100.77.1.11", peers))
        assertNull(resolveTailscalePeerIp("unknown-host", peers))

        var recordedBody = ""
        val client = TailscaleBridgeClient(
            endpoint = endpoint,
            http = HttpClient(
                MockEngine { req ->
                    assertEquals("/v1/tailnet-host/register", req.url.encodedPath)
                    recordedBody = (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    respondJson("""{"ok":true,"libraryServicePort":7842,"smbRelayPort":445}""")
                },
            ),
        )
        val res = client.registerTailnetHost(libraryPort = 54321, smbTarget = "192.168.1.50:445")
        assertTrue(res.ok)
        assertEquals(7842, res.libraryServicePort)
        assertEquals(445, res.smbRelayPort)
        assertTrue(recordedBody.contains("54321"))
        assertTrue(recordedBody.contains("192.168.1.50:445"))
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.respondJson(json: String) =
        respond(
            content = json,
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
}
