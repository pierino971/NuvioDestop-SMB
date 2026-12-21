package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackTarget
import com.nuvio.app.features.servers.ServerPlayerCapabilities
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.smb.SmbByteReader
import com.nuvio.app.features.servers.smb.SmbConnectionIndex
import com.nuvio.app.features.servers.smb.SmbExternalIds
import com.nuvio.app.features.servers.smb.SmbIndexedEpisode
import com.nuvio.app.features.servers.smb.SmbIndexedLibrary
import com.nuvio.app.features.servers.smb.SmbIndexedMovie
import com.nuvio.app.features.servers.smb.SmbIndexedSeries
import com.nuvio.app.features.servers.smb.SmbMediaFile
import com.nuvio.app.features.servers.smb.SmbRandomAccessSource
import com.nuvio.app.features.servers.smb.SmbRichMetadata
import com.nuvio.app.features.servers.smb.SmbSubtitleFile
import com.nuvio.app.features.servers.smb.TailscaleAwareSocketFactory
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TailnetPeerServiceTest {

    @Test
    fun tailnetHostAndProxyServeBundledSeriesArtAndHttpRangeStreamsEndToEnd() = runTest {
        val samplePayload = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".encodeToByteArray()
        val samplePoster = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val connId = "smb-home-1"
        val hostConn = ServerConnection(
            id = connId,
            providerId = "smb",
            name = "Home NAS",
            address = "smb://192.168.1.50/Media",
            remoteServerId = "192.168.1.50:445/Media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k-home",
            libraries = listOf(
                ServerLibrary(id = "", name = "Media", kind = ServerMediaKind.MIXED, selected = true),
            ),
            enabled = true,
        )
        val hostIndex = SmbConnectionIndex(
            indexedAtEpochMs = 42_000L,
            libraries = mapOf(
                "" to SmbIndexedLibrary(
                    libraryId = "",
                    name = "Media",
                    kind = ServerMediaKind.MIXED,
                    movies = listOf(
                        SmbIndexedMovie(
                            id = "m:matrix",
                            libraryId = "",
                            parsedTitle = "The Matrix",
                            parsedYear = 1999,
                            externalIds = SmbExternalIds(imdb = "tt0133093", tmdb = 603),
                            metadata = SmbRichMetadata(title = "The Matrix", year = 1999),
                            files = listOf(
                                SmbMediaFile(
                                    relativePath = "Movies/Matrix.mkv",
                                    fileName = "Matrix.mkv",
                                    sizeBytes = samplePayload.size.toLong(),
                                    lastModifiedEpochMs = 0L,
                                    container = "mkv",
                                ),
                            ),
                            localPosterPath = "Movies/poster.png",
                        ),
                    ),
                    series = listOf(
                        SmbIndexedSeries(
                            id = "s:severance",
                            libraryId = "",
                            parsedTitle = "Severance",
                            parsedYear = 2022,
                            externalIds = SmbExternalIds(tmdb = 95396),
                            metadata = SmbRichMetadata(title = "Severance", year = 2022),
                            episodes = listOf(
                                SmbIndexedEpisode(
                                    id = "e:sev-s1e1",
                                    seriesId = "s:severance",
                                    season = 1,
                                    episode = 1,
                                    title = "Good News About Hell",
                                    files = listOf(
                                        SmbMediaFile(
                                            relativePath = "TV/Severance Season 1/S01E01.mkv",
                                            fileName = "S01E01.mkv",
                                            sizeBytes = samplePayload.size.toLong(),
                                            lastModifiedEpochMs = 0L,
                                            container = "mkv",
                                            subtitles = listOf(
                                                SmbSubtitleFile(
                                                    relativePath = "TV/Severance Season 1/S01E01.srt",
                                                    fileName = "S01E01.srt",
                                                    language = "eng",
                                                    label = "English",
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                                SmbIndexedEpisode(
                                    id = "e:sev-s2e1",
                                    seriesId = "s:severance",
                                    season = 2,
                                    episode = 1,
                                    title = "Hello, Ms. Cobel",
                                    files = listOf(
                                        SmbMediaFile(
                                            relativePath = "TV/Severance Season 2/S02E01.mkv",
                                            fileName = "S02E01.mkv",
                                            sizeBytes = samplePayload.size.toLong(),
                                            lastModifiedEpochMs = 0L,
                                            container = "mkv",
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val hostServer = NuvioTailnetHostServer(
            localHostnameProvider = { "home-mac" },
            localNodeIdProvider = { "100.77.0.10" },
            enabledSmbConnectionsProvider = { listOf(hostConn) },
            smbIndexProvider = { id -> if (id == connId) hostIndex else null },
            smbEnsureLibraryIndexed = { _, _ -> hostIndex },
            artBytesProvider = { _, path ->
                when {
                    path.endsWith(".png") -> samplePoster
                    path.endsWith(".srt") -> "1\n00:00:01,000 --> 00:00:02,000\nHello".encodeToByteArray()
                    else -> null
                }
            },
            streamSourceProvider = { _, _, _ ->
                "S01E01.mkv" to ByteArrayRandomAccessSource(samplePayload)
            },
        )
        val hostPort = hostServer.ensureStarted()

        // Start a real authenticated SOCKS5 proxy forwarding loopback traffic to hostServer's port
        val socksAuthToken = "tailnet-test-token"
        val socksProxy = startLocalSocks5Relay(authToken = socksAuthToken)
        val proxyServer = TailnetRemoteProxyServer(
            socketFactoryProvider = {
                TailscaleAwareSocketFactory(
                    socksEndpointProvider = { socksProxy.localPort to socksAuthToken },
                    isTailscaleHost = { it == "127.0.0.1" || it == "home-mac.tail.ts.net" },
                    awaitSocksEndpoint = null,
                    peerIpResolver = { if (it == "home-mac.tail.ts.net") "127.0.0.1" else null },
                )
            },
        )
        proxyServer.ensureStarted()

        try {
            val provider = TailnetPeerProvider(proxyServer = proxyServer)
            val remoteToken = Json.encodeToString(
                TailnetPeerTokenDto(
                    peerHost = "home-mac.tail.ts.net",
                    servicePort = hostPort,
                    hostname = "home-mac",
                    nodeId = "100.77.0.10",
                    catalogVersion = 42_000L,
                ),
            )
            val remoteConn = ServerConnection(
                id = "tailnet-conn-1",
                providerId = TAILNET_PEER_PROVIDER_ID,
                name = "Tailscale · home-mac",
                address = "tailnet://100.77.0.10:$hostPort",
                remoteServerId = "tailnet:100.77.0.10",
                remoteUserId = "tailnet",
                userName = "home-mac",
                credentialRef = "k-remote",
                libraries = emptyList(),
                enabled = true,
            )
            val session = ServerSession(remoteConn, remoteToken)

            // 1. Manifest -> libraries
            val libs = provider.libraries(session)
            assertEquals(1, libs.size)
            assertEquals("Media", libs.single().name)

            // 2. Library page -> movie & bundled series + proxied art
            val page = provider.libraryPage(session, libs.single(), 0, 100)
            assertEquals(2, page.totalCount)
            val matrixTitle = page.items.first { it.preview.name == "The Matrix" }
            val sevTitle = page.items.first { it.preview.name == "Severance" }
            assertTrue(matrixTitle.preview.poster!!.contains("/v1/tailnet/art"))

            val artConn = URL(matrixTitle.preview.poster!!).openConnection() as HttpURLConnection
            assertEquals(200, artConn.responseCode)
            assertContentEquals(samplePoster, artConn.inputStream.use { it.readBytes() })

            // 3. Series details -> bundled episodes from Season 1 AND Season 2
            val sevItemId = ServerItemRef.parse(sevTitle.preview.id)!!.itemId
            val details = provider.details(session, sevItemId)
            assertEquals(listOf(1, 2), details.meta.videos.map { it.season })

            // 4. Playback URL -> real HTTP 206 Partial Content byte range stream over proxy + SOCKS5
            val ep1Ref = ServerItemRef.parse(details.meta.videos.first().id)!!
            val playback = provider.preparePlayback(
                session = session,
                request = ServerPlaybackRequest(
                    target = ServerPlaybackTarget(item = ep1Ref, mediaSourceId = null),
                    capabilities = ServerPlayerCapabilities(directPlayAll = true),
                ),
            )
            assertEquals(1, playback.subtitles.size)

            val streamConn = (URL(playback.url).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=10-25")
            }
            assertEquals(206, streamConn.responseCode)
            assertEquals("bytes 10-25/${samplePayload.size}", streamConn.getHeaderField("Content-Range"))
            val slice = streamConn.inputStream.use { it.readBytes() }
            assertContentEquals(samplePayload.copyOfRange(10, 26), slice)
        } finally {
            proxyServer.shutdown()
            hostServer.shutdown()
            runCatching { socksProxy.close() }
        }
    }

    @Test
    fun socketFactoryWaitsForStartingTailscaleAndSurfacesSocksError() {
        val attempts = AtomicInteger(0)
        val socksProxy = startLocalSocks5Relay(authToken = "tok-ready")
        try {
            val factory = TailscaleAwareSocketFactory(
                socksEndpointProvider = { null },
                awaitSocksEndpoint = { _, _ ->
                    attempts.incrementAndGet()
                    socksProxy.localPort to "tok-ready"
                },
                isTailscaleHost = { it == "nas.tail.ts.net" },
                peerIpResolver = { "127.0.0.1" },
            )
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { echoTarget ->
                val acceptThread = thread {
                    runCatching { echoTarget.accept().close() }
                }
                val sock = factory.createSocket("nas.tail.ts.net", echoTarget.localPort)
                sock.close()
                acceptThread.join(1_000)
                assertEquals(1, attempts.get())
            }

            // When both direct and SOCKS5 fail, SOCKS5 error is surfaced instead of silently swallowed.
            val failingFactory = TailscaleAwareSocketFactory(
                socksEndpointProvider = { 1 to "bad-token" },
                awaitSocksEndpoint = null,
                isTailscaleHost = { false },
                directConnectTimeoutMs = 200,
                socksConnectTimeoutMs = 200,
            )
            val err = assertFailsWith<IOException> {
                failingFactory.createSocket("192.0.2.1", 65432)
            }
            assertTrue(err.suppressedExceptions.isNotEmpty())
        } finally {
            runCatching { socksProxy.close() }
        }
    }

    @Test
    fun syncSavedPreservesExistingItemsOnTransientPeerFailure() = runTest {
        val syncedCalls = AtomicInteger(0)
        val removedCalls = AtomicInteger(0)
        val unreachableProxy = TailnetRemoteProxyServer(
            socketFactoryProvider = {
                TailscaleAwareSocketFactory(
                    socksEndpointProvider = { 1 to "bad" },
                    awaitSocksEndpoint = null,
                    isTailscaleHost = { true },
                    directConnectTimeoutMs = 150,
                    socksConnectTimeoutMs = 150,
                )
            },
        )
        val token = Json.encodeToString(
            TailnetPeerTokenDto(
                peerHost = "192.0.2.1",
                servicePort = 7842,
                hostname = "home-mac",
                nodeId = "100.77.0.10",
                catalogVersion = 1L,
            ),
        )
        val conn = ServerConnection(
            id = "tailnet-conn-transient",
            providerId = TAILNET_PEER_PROVIDER_ID,
            name = "Tailscale · home-mac",
            address = "tailnet://192.0.2.1:7842",
            remoteServerId = "tailnet:100.77.0.10",
            remoteUserId = "tailnet",
            userName = "home-mac",
            credentialRef = "k-transient",
            libraries = listOf(
                ServerLibrary(
                    id = TailnetPeerProvider.encodeCompound("smb-1", "Movies"),
                    name = "Movies",
                    kind = ServerMediaKind.MOVIE,
                    selected = true,
                ),
            ),
            enabled = true,
        )
        val provider = TailnetPeerProvider(
            proxyServer = unreachableProxy,
            sessionLookup = { if (it == conn.id) ServerSession(conn, token) else null },
            syncSavedItems = { _, _ -> syncedCalls.incrementAndGet() },
            removeSavedItems = { _ -> removedCalls.incrementAndGet() },
        )
        provider.syncSavedForConnection(conn.id)
        assertEquals(0, syncedCalls.get())
        assertEquals(0, removedCalls.get())
    }

    @Test
    fun tailnetHostSearchDeduplicatesMultiSeasonSeriesAndProxyHandlesHeadAndInvalidRange() = runTest {
        val samplePayload = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".encodeToByteArray()
        val connId = "smb-multi-lib"
        val hostConn = ServerConnection(
            id = connId,
            providerId = "smb",
            name = "NAS",
            address = "smb://192.168.1.50/Media",
            remoteServerId = "192.168.1.50:445/Media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k-multi",
            libraries = listOf(
                ServerLibrary(id = "Lib1", name = "Lib1", kind = ServerMediaKind.SERIES, selected = true),
                ServerLibrary(id = "Lib2", name = "Lib2", kind = ServerMediaKind.SERIES, selected = true),
            ),
            enabled = true,
        )
        val hostIndex = SmbConnectionIndex(
            indexedAtEpochMs = 100L,
            libraries = mapOf(
                "Lib1" to SmbIndexedLibrary(
                    libraryId = "Lib1",
                    name = "Lib1",
                    kind = ServerMediaKind.SERIES,
                    series = listOf(
                        SmbIndexedSeries(
                            id = "s:sev-1",
                            libraryId = "Lib1",
                            parsedTitle = "Severance",
                            parsedYear = 2022,
                            externalIds = SmbExternalIds(tmdb = 95396),
                            metadata = SmbRichMetadata(title = "Severance", year = 2022),
                            episodes = listOf(
                                SmbIndexedEpisode(
                                    id = "e:sev-s1e1",
                                    seriesId = "s:sev-1",
                                    season = 1,
                                    episode = 1,
                                    files = listOf(
                                        SmbMediaFile("Lib1/S01E01.mkv", "S01E01.mkv", samplePayload.size.toLong(), 0L, "mkv"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
                "Lib2" to SmbIndexedLibrary(
                    libraryId = "Lib2",
                    name = "Lib2",
                    kind = ServerMediaKind.SERIES,
                    series = listOf(
                        SmbIndexedSeries(
                            id = "s:sev-2",
                            libraryId = "Lib2",
                            parsedTitle = "Severance",
                            parsedYear = 2022,
                            externalIds = SmbExternalIds(tmdb = 95396),
                            metadata = SmbRichMetadata(title = "Severance", year = 2022),
                            episodes = listOf(
                                SmbIndexedEpisode(
                                    id = "e:sev-s2e1",
                                    seriesId = "s:sev-2",
                                    season = 2,
                                    episode = 1,
                                    files = listOf(
                                        SmbMediaFile("Lib2/S02E01.mkv", "S02E01.mkv", samplePayload.size.toLong(), 0L, "mkv"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val hostServer = NuvioTailnetHostServer(
            localHostnameProvider = { "home-mac" },
            localNodeIdProvider = { "100.77.0.10" },
            enabledSmbConnectionsProvider = { listOf(hostConn) },
            smbIndexProvider = { id -> if (id == connId) hostIndex else null },
            smbEnsureLibraryIndexed = { _, _ -> hostIndex },
            streamSourceProvider = { _, _, _ -> "S01E01.mkv" to ByteArrayRandomAccessSource(samplePayload) },
        )
        val hostPort = hostServer.ensureStarted()
        val socksAuthToken = "tok-range"
        val socksProxy = startLocalSocks5Relay(authToken = socksAuthToken)
        val proxyServer = TailnetRemoteProxyServer(
            socketFactoryProvider = {
                TailscaleAwareSocketFactory(
                    socksEndpointProvider = { socksProxy.localPort to socksAuthToken },
                    isTailscaleHost = { it == "127.0.0.1" || it == "home-mac.tail.ts.net" },
                    awaitSocksEndpoint = null,
                    peerIpResolver = { if (it == "home-mac.tail.ts.net") "127.0.0.1" else null },
                )
            },
        )
        proxyServer.ensureStarted()

        try {
            val provider = TailnetPeerProvider(proxyServer = proxyServer)
            val remoteToken = Json.encodeToString(
                TailnetPeerTokenDto(
                    peerHost = "home-mac.tail.ts.net",
                    servicePort = hostPort,
                    hostname = "home-mac",
                    nodeId = "100.77.0.10",
                    catalogVersion = 100L,
                ),
            )
            val remoteConn = ServerConnection(
                id = "tailnet-conn-search",
                providerId = TAILNET_PEER_PROVIDER_ID,
                name = "Tailscale · home-mac",
                address = "tailnet://100.77.0.10:$hostPort",
                remoteServerId = "tailnet:100.77.0.10",
                remoteUserId = "tailnet",
                userName = "home-mac",
                credentialRef = "k-search",
                libraries = listOf(
                    ServerLibrary("smb-multi-lib::Lib1", "Lib1", ServerMediaKind.SERIES, selected = true),
                    ServerLibrary("smb-multi-lib::Lib2", "Lib2", ServerMediaKind.SERIES, selected = true),
                ),
                enabled = true,
            )
            val session = ServerSession(remoteConn, remoteToken)

            // Search deduplicates Severance across Lib1 and Lib2 into a single result!
            val hits = provider.search(session, ServerMediaKind.SERIES, remoteConn.libraries, "severance", 10)
            assertEquals(1, hits.size)
            assertEquals("Severance", hits.single().preview.name)

            // Proxy handles HEAD and 416 Range Not Satisfiable cleanly
            val streamUrl = proxyServer.buildPeerProxyUrl(
                peerHost = "home-mac.tail.ts.net",
                servicePort = hostPort,
                upstreamPathAndQuery = "/v1/tailnet/stream?connectionId=$connId&itemId=e:sev-s1e1",
            )
            val headConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
            }
            assertEquals(200, headConn.responseCode)
            assertEquals(samplePayload.size.toString(), headConn.getHeaderField("Content-Length"))

            val badRangeConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=999-1200")
            }
            assertEquals(416, badRangeConn.responseCode)
        } finally {
            proxyServer.shutdown()
            hostServer.shutdown()
            runCatching { socksProxy.close() }
        }
    }

    @Test
    fun socketFactoryFallsBackToDirectForSubnetRouteIpButFailsDirectlyForOverlayHost() {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { lanServer ->
            val acceptThread = thread {
                runCatching { lanServer.accept().close() }
            }
            // Subnet-routed IP (isTailscaleHost = true, isOverlayHost = false): falls back to direct when SOCKS5 fails
            val subnetFactory = TailscaleAwareSocketFactory(
                socksEndpointProvider = { 1 to "bad-token" },
                isTailscaleHost = { true },
                isOverlayHost = { false },
                awaitSocksEndpoint = null,
                directConnectTimeoutMs = 500,
                socksConnectTimeoutMs = 150,
            )
            val sock = subnetFactory.createSocket("127.0.0.1", lanServer.localPort)
            sock.close()
            acceptThread.join(1_000)
        }

        // Overlay host (isTailscaleHost = true, isOverlayHost = true): does NOT fall back to direct
        val overlayFactory = TailscaleAwareSocketFactory(
            socksEndpointProvider = { 1 to "bad-token" },
            isTailscaleHost = { true },
            isOverlayHost = { true },
            awaitSocksEndpoint = null,
            directConnectTimeoutMs = 500,
            socksConnectTimeoutMs = 150,
        )
        assertFailsWith<IOException> {
            overlayFactory.createSocket("100.77.1.10", 445)
        }
    }

    @Test
    fun socketFactoryReevaluatesTailscaleHostAfterAwaitingStartingBridge() {
        val socksProxy = startLocalSocks5Relay(authToken = "tok-after-wait")
        var peersPopulated = false
        try {
            val factory = TailscaleAwareSocketFactory(
                socksEndpointProvider = { null },
                awaitSocksEndpoint = { _, _ ->
                    peersPopulated = true
                    socksProxy.localPort to "tok-after-wait"
                },
                isTailscaleHost = { host -> peersPopulated && host == "my-nas" },
                peerIpResolver = { host -> if (peersPopulated && host == "my-nas") "127.0.0.1" else null },
            )
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { targetServer ->
                val acceptThread = thread {
                    runCatching { targetServer.accept().close() }
                }
                val sock = factory.createSocket("my-nas", targetServer.localPort)
                sock.close()
                acceptThread.join(1_000)
                assertTrue(peersPopulated)
            }
        } finally {
            runCatching { socksProxy.close() }
        }
    }

    @Test
    fun tailnetHostDetailsLazilyIndexesColdConnectionAndSyncSavedMergesEnrichedSeries() = runTest {
        val connId = "smb-cold-1"
        val hostConn = ServerConnection(
            id = connId,
            providerId = "smb",
            name = "Home NAS",
            address = "smb://192.168.1.50/Media",
            remoteServerId = "192.168.1.50:445/Media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k-cold",
            libraries = listOf(
                ServerLibrary(id = "lib-s1", name = "Season 1", kind = ServerMediaKind.SERIES, selected = true),
                ServerLibrary(id = "lib-s2", name = "Season 2", kind = ServerMediaKind.SERIES, selected = true),
            ),
            enabled = true,
        )
        val coldIndex = SmbConnectionIndex(
            indexedAtEpochMs = 99_000L,
            libraries = mapOf(
                "lib-s1" to SmbIndexedLibrary(
                    libraryId = "lib-s1",
                    name = "Season 1",
                    kind = ServerMediaKind.SERIES,
                    series = listOf(
                        SmbIndexedSeries(
                            id = "s:show-1",
                            libraryId = "lib-s1",
                            parsedTitle = "Dark",
                            episodes = listOf(
                                SmbIndexedEpisode(
                                    id = "e:dark-1",
                                    seriesId = "s:show-1",
                                    season = 1,
                                    episode = 1,
                                    files = listOf(SmbMediaFile("Dark S1/S01E01.mkv", "S01E01.mkv", 100L, 0L, "mkv")),
                                ),
                            ),
                        ),
                    ),
                ),
                "lib-s2" to SmbIndexedLibrary(
                    libraryId = "lib-s2",
                    name = "Season 2",
                    kind = ServerMediaKind.SERIES,
                    series = listOf(
                        SmbIndexedSeries(
                            id = "s:show-2",
                            libraryId = "lib-s2",
                            parsedTitle = "Dark",
                            externalIds = SmbExternalIds(tmdb = 70523, imdb = "tt5753856"),
                            metadata = SmbRichMetadata(
                                title = "Dark",
                                overview = "Windfall mystery",
                                posterUrl = "https://img.example/dark.jpg",
                                tmdbEnriched = true,
                            ),
                            episodes = listOf(
                                SmbIndexedEpisode(
                                    id = "e:dark-2",
                                    seriesId = "s:show-2",
                                    season = 2,
                                    episode = 1,
                                    files = listOf(SmbMediaFile("Dark S2/S02E01.mkv", "S02E01.mkv", 100L, 0L, "mkv")),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        var indexed = false
        val hostServer = NuvioTailnetHostServer(
            localHostnameProvider = { "home-mac" },
            localNodeIdProvider = { "100.77.0.10" },
            enabledSmbConnectionsProvider = { listOf(hostConn) },
            smbIndexProvider = { id -> if (id == connId && indexed) coldIndex else null },
            smbEnsureLibraryIndexed = { _, _ ->
                indexed = true
                coldIndex
            },
        )
        val hostPort = hostServer.ensureStarted()
        val socksProxy = startLocalSocks5Relay(authToken = "tok-cold")
        val proxyServer = TailnetRemoteProxyServer(
            socketFactoryProvider = {
                TailscaleAwareSocketFactory(
                    socksEndpointProvider = { socksProxy.localPort to "tok-cold" },
                    isTailscaleHost = { it == "home-mac.tail.ts.net" },
                    awaitSocksEndpoint = null,
                    peerIpResolver = { "127.0.0.1" },
                )
            },
        )
        try {
            val token = Json.encodeToString(
                TailnetPeerTokenDto(
                    peerHost = "home-mac.tail.ts.net",
                    servicePort = hostPort,
                    hostname = "home-mac",
                    nodeId = "100.77.0.10",
                    catalogVersion = 99_000L,
                ),
            )
            val remoteConn = ServerConnection(
                id = "tailnet-conn-cold",
                providerId = TAILNET_PEER_PROVIDER_ID,
                name = "Tailscale · home-mac",
                address = "tailnet://home-mac.tail.ts.net:$hostPort",
                remoteServerId = "tailnet:100.77.0.10",
                remoteUserId = "tailnet",
                userName = "home-mac",
                credentialRef = "k-cold-remote",
                libraries = listOf(
                    ServerLibrary(TailnetPeerProvider.encodeCompound(connId, "lib-s1"), "Season 1", ServerMediaKind.SERIES, true),
                    ServerLibrary(TailnetPeerProvider.encodeCompound(connId, "lib-s2"), "Season 2", ServerMediaKind.SERIES, true),
                ),
                enabled = true,
            )
            var syncedItems: List<LibraryItem> = emptyList()
            val provider = TailnetPeerProvider(
                proxyServer = proxyServer,
                sessionLookup = { if (it == remoteConn.id) ServerSession(remoteConn, token) else null },
                syncSavedItems = { _, items -> syncedItems = items },
                removeSavedItems = {},
            )
            val session = ServerSession(remoteConn, token)

            // Cold details request lazily triggers host indexing instead of failing 404.
            val details = provider.details(session, TailnetPeerProvider.encodeCompound(connId, "s:show-1"))
            assertEquals(listOf(1, 2), details.meta.videos.map { it.season })

            // syncSavedForConnection deduplicates Dark across lib-s1 (no TMDB) and lib-s2 (enriched) and keeps enriched metadata.
            provider.syncSavedForConnection(remoteConn.id)
            assertEquals(1, syncedItems.size)
            assertEquals("Dark", syncedItems.single().name)
            assertEquals("https://img.example/dark.jpg", syncedItems.single().poster)
            assertEquals(70523, syncedItems.single().tmdbId)

            // preparePlayback with allowDirectPlay = false MUST throw UNSUPPORTED (no transcode loop).
            val transcodeErr = assertFailsWith<ServerException> {
                provider.preparePlayback(
                    session,
                    ServerPlaybackRequest(
                        target = ServerPlaybackTarget(
                            item = ServerItemRef(remoteConn.id, TailnetPeerProvider.encodeCompound(connId, "e:dark-s1e1")),
                            mediaSourceId = "TV/Dark/S01E01.mkv",
                        ),
                        capabilities = ServerPlayerCapabilities(directPlayAll = true, allowDirectPlay = false),
                    ),
                )
            }
            assertEquals(ServerFailure.UNSUPPORTED, transcodeErr.failure)

            // fileDetails returns series & episode-scoped metadata over Tailnet.
            val seriesDetails = provider.fileDetails(session, TailnetPeerProvider.encodeCompound(connId, "s:show-1"))
            assertTrue(seriesDetails != null)
            assertEquals("Dark", seriesDetails.displayTitle)
            assertEquals(2, seriesDetails.files.size)

            val ep2Details = provider.fileDetails(
                session,
                TailnetPeerProvider.encodeCompound(connId, "s:show-1"),
                season = 2,
                episode = 1,
            )
            assertTrue(ep2Details != null)
            assertEquals(1, ep2Details.files.size)
            assertEquals(2, ep2Details.files.single().season)
            assertEquals(1, ep2Details.files.single().episode)
        } finally {
            proxyServer.shutdown()
            hostServer.shutdown()
            runCatching { socksProxy.close() }
        }
    }

    private class ByteArrayRandomAccessSource(private val data: ByteArray) : SmbRandomAccessSource {
        override fun sizeBytes(): Long = data.size.toLong()
        override fun openReader(): SmbByteReader = object : SmbByteReader {
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                if (offset >= data.size) return -1
                val count = minOf(length, data.size - offset.toInt())
                data.copyInto(buffer, 0, offset.toInt(), offset.toInt() + count)
                return count
            }

            override fun close() = Unit
        }
    }

    private fun startLocalSocks5Relay(authToken: String): ServerSocket {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    handleSocksClient(client, authToken)
                }
            }
        }
        return server
    }

    private fun handleSocksClient(client: Socket, expectedToken: String) {
        client.use { sock ->
            val input = sock.getInputStream()
            val out = sock.getOutputStream()
            val ver = input.read()
            val nMethods = input.read()
            if (ver != 0x05 || nMethods <= 0) return
            readExact(input, nMethods)
            out.write(byteArrayOf(0x05, 0x02))
            out.flush()

            val subVer = input.read()
            val uLen = input.read()
            if (subVer != 0x01 || uLen <= 0) return
            readExact(input, uLen)
            val pLen = input.read()
            val pass = readExact(input, pLen).decodeToString()
            if (pass != expectedToken) {
                out.write(byteArrayOf(0x01, 0x01))
                out.flush()
                return
            }
            out.write(byteArrayOf(0x01, 0x00))
            out.flush()

            val reqHead = readExact(input, 4)
            val atyp = reqHead[3].toInt() and 0xFF
            val host = when (atyp) {
                0x01 -> readExact(input, 4).joinToString(".") { (it.toInt() and 0xFF).toString() }
                0x03 -> readExact(input, input.read()).decodeToString()
                else -> return
            }
            val portBytes = readExact(input, 2)
            val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            val upstream = runCatching { Socket(host, port) }.getOrNull()
            if (upstream == null) {
                out.write(byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                return
            }
            out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
            out.flush()
            upstream.use { target ->
                val t = thread(isDaemon = true) {
                    runCatching { input.copyTo(target.getOutputStream()) }
                    runCatching { target.shutdownOutput() }
                }
                runCatching { target.getInputStream().copyTo(out) }
                runCatching { t.join(500) }
            }
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val read = input.read(buf, off, count - off)
            if (read < 0) throw IOException("EOF")
            off += read
        }
        return buf
    }
}
