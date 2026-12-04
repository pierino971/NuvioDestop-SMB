package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals

class CastHlsRewriterTest {
    @Test
    fun rewritesRelativeSegmentsKeysMapsAndNestedMedia() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",URI="audio/en.m3u8"
            #EXT-X-KEY:METHOD=AES-128,URI="/keys/key.bin"
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.0,
            seg_001.ts
            #EXTINF:4.0,
            https://cdn.other.test/seg_002.ts?tok=1
        """.trimIndent()

        val rewritten = CastHlsRewriter.rewritePlaylist(
            playlist = playlist,
            playlistUrl = "https://cdn.example.com/v/1080/index.m3u8?auth=abc",
        ) { resolved ->
            "http://192.168.1.10:9000/cast/tok/hls?u=$resolved"
        }

        val expected = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",URI="http://192.168.1.10:9000/cast/tok/hls?u=https://cdn.example.com/v/1080/audio/en.m3u8"
            #EXT-X-KEY:METHOD=AES-128,URI="http://192.168.1.10:9000/cast/tok/hls?u=https://cdn.example.com/keys/key.bin"
            #EXT-X-MAP:URI="http://192.168.1.10:9000/cast/tok/hls?u=https://cdn.example.com/v/1080/init.mp4"
            #EXTINF:4.0,
            http://192.168.1.10:9000/cast/tok/hls?u=https://cdn.example.com/v/1080/seg_001.ts
            #EXTINF:4.0,
            http://192.168.1.10:9000/cast/tok/hls?u=https://cdn.other.test/seg_002.ts?tok=1
        """.trimIndent()

        assertEquals(expected, rewritten)
    }
}
