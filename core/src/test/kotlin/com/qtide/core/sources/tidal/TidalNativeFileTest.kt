package com.qtide.core.sources.tidal

import com.qtide.core.audio.NativeAudio
import com.qtide.core.audio.testFlacInit
import com.qtide.core.audio.testFlacStreamInfo
import com.qtide.core.audio.testMp4Box
import com.qtide.core.model.AudioFormat
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceException
import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.StreamCall
import com.qtide.core.server.AudioCache
import com.qtide.core.server.DownloadJobs
import com.qtide.core.server.LoopbackHttpServer
import com.qtide.core.server.Router
import com.qtide.core.server.TestHttp
import com.qtide.core.server.TokenManager
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Tidal DASH → single-file conversion (FLAC / fMP4) through [TidalClient.cachedAudioFile] and the routes. */
class TidalNativeFileTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to "rt-secret"))

    /** API queue (JSON) plus a URL → bytes table for segment probes/streams. */
    private class MediaTidalHttp : HttpClient {
        private val api = FakeTidalHttp()
        private val media = ConcurrentHashMap<String, ByteArray>()
        val probes: MutableList<Pair<String, String>> = Collections.synchronizedList(ArrayList())
        val streams: MutableList<String> = Collections.synchronizedList(ArrayList())
        val requests get() = api.requests
        @Volatile
        var onOpenStream: ((String) -> Unit)? = null

        fun enqueueJson(status: Int, body: String) = api.enqueueJson(status, body)

        fun media(url: String, bytes: ByteArray) {
            media[url] = bytes
        }

        override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult {
            val bytes = media[url] ?: return api.get(url, headers, maxBytes)
            val range = headers.entries.firstOrNull { it.key.equals("Range", true) }?.value
                ?: return HttpResult(200, mapOf("content-length" to bytes.size.toString()), bytes)
            probes += url to range
            val match = Regex("bytes=(\\d+)-(\\d*)").find(range)
                ?: return HttpResult(416, emptyMap(), ByteArray(0))
            val start = match.groupValues[1].toInt()
            val requestedEnd = match.groupValues[2].toIntOrNull() ?: (bytes.size - 1)
            val end = minOf(requestedEnd, bytes.size - 1)
            if (start > end) return HttpResult(416, emptyMap(), ByteArray(0))
            val chunk = bytes.copyOfRange(start, end + 1)
            return HttpResult(
                206,
                mapOf(
                    "content-range" to "bytes $start-$end/${bytes.size}",
                    "content-length" to chunk.size.toString(),
                    "content-type" to "audio/mp4",
                ),
                chunk,
            )
        }

        override fun post(url: String, headers: Map<String, String>, body: ByteArray, maxBytes: Long): HttpResult =
            api.post(url, headers, body, maxBytes)

        override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall {
            val bytes = media[url] ?: error("unexpected stream: $url")
            streams += url
            onOpenStream?.invoke(url)
            return object : StreamCall {
                override val status: Int = 200
                override val headers: Map<String, String> = mapOf("content-length" to bytes.size.toString())
                override val body: InputStream = ByteArrayInputStream(bytes)
                override fun cancel() {}
                override fun close() {
                    body.close()
                }
            }
        }
    }

    private fun session(http: MediaTidalHttp) {
        http.enqueueJson(200, tokenJson("cd-access"))
        http.enqueueJson(200, tokenJson("hires-access"))
        http.enqueueJson(200, sessionsJson())
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private val flacXml = """<MPD><Period><AdaptationSet contentType="audio"><Representation id="FLAC_HIRES,96000,24" codecs="flac" audioSamplingRate="96000" bandwidth="4608000">""" +
        """<BaseURL>https://cdn.example/hires/</BaseURL><SegmentTemplate timescale="96000" initialization="init.mp4" media="seg-${'$'}Number$.m4s">""" +
        """<SegmentTimeline><S d="96000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    private val atmosXml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
        """<Representation id="atmos" codecs="ec-3" audioSamplingRate="48000" bandwidth="768000">""" +
        """<SegmentTemplate timescale="48000" initialization="https://audio.example/atmos/init.mp4" media="https://audio.example/atmos/${'$'}Number$.mp4" startNumber="1">""" +
        """<SegmentTimeline><S d="48000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    private val atmosTrackJson = """{"id":123,"audioModes":["DOLBY_ATMOS"],"audioQuality":"LOW"}"""

    @Test
    fun dashFlacInitAndSegmentsBecomeNativeFlacFile() {
        val http = MediaTidalHttp()
        session(http)
        http.enqueueJson(200, trackPlanJson("HIRES_LOSSLESS", "LOSSLESS", "STEREO"))
        http.enqueueJson(200, playbackDashJson(flacXml))

        val streamInfo = testFlacStreamInfo(rate = 96000, bitDepth = 24)
        val payload1 = ByteArray(40) { (0x10 + it).toByte() }
        val payload2 = ByteArray(24) { (0x30 + it).toByte() }
        http.media("https://cdn.example/hires/init.mp4", testFlacInit(streamInfo))
        http.media("https://cdn.example/hires/seg-1.m4s", testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", payload1))
        http.media("https://cdn.example/hires/seg-2.m4s", testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", payload2))

        val dir = Files.createTempDirectory("qtide-tidal-flac").toFile()
        try {
            val target = File(dir, "track.part")
            val client = TidalClient(secrets, http)
            val resolved = client.resolveStream("123", Quality.HIRES) as ResolvedStream.Cached
            val requestCount = http.requests.size
            val meta = client.cachedAudioFile("123", Quality.HIRES, target, false, false, resolved.cacheKey)!!
            assertEquals(requestCount, http.requests.size)

            assertEquals("audio/flac", meta.mime)
            assertEquals("flac", meta.codec)
            assertEquals(96000, meta.sampleRate)
            assertEquals(24, meta.bitDepth)
            assertEquals("96 kHz · FLAC", meta.label)

            val out = target.readBytes()
            val expectedInfo = NativeAudio.withFlacTotalSamples(streamInfo, 96_000L * 2)
            assertArrayEquals(NativeAudio.flacHeader(expectedInfo) + payload1 + payload2, out)
            assertEquals("flac", NativeAudio.sniff(out))
            assertEquals(96000, NativeAudio.flacSampleRate(out))
            assertEquals(24, NativeAudio.flacBitDepth(out))
            assertEquals(192_000L, NativeAudio.flacTotalSamples(out.copyOfRange(8, 42)))
            assertEquals(42 + payload1.size + payload2.size, out.size)

            // The growing-file marker is removed once the fill completes.
            assertFalse(File(target.path + ".ready").exists())
            // Streaming-friendly probes: each media segment was Range-probed for its layout.
            assertEquals(2, http.probes.size)
            assertTrue(http.probes.all { it.second == "bytes=0-65535" })
            assertEquals(
                setOf(
                    "https://cdn.example/hires/init.mp4",
                    "https://cdn.example/hires/seg-1.m4s",
                    "https://cdn.example/hires/seg-2.m4s",
                ),
                http.streams.toSet(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dashEac3SegmentsBecomeSeekableFmp4AtmosFileWithJocPreserved() {
        val http = MediaTidalHttp()
        session(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        // E-AC-3 JOC syncframes inside fMP4 media segments; the `dec3` box in `moov`
        // carries the Dolby Atmos (JOC) configuration.
        val dec3Payload = byteArrayOf(0x00, 0x0C, 0x00, 0x40, 0x0A, 0x0B, 0x77)
        val init = testMp4Box("ftyp", "iso6".toByteArray()) + testMp4Box("moov", testMp4Box("dec3", dec3Payload))
        val joc1 = byteArrayOf(0x0B, 0x77, 0x11, 0x22, 0x33, 0x44, 0x55)
        val joc2 = byteArrayOf(0x0B, 0x77, 0x66, 0x77, 0x88.toByte(), 0x99.toByte())
        val seg1 = testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", joc1)
        val seg2 = testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", joc2)
        http.media("https://audio.example/atmos/init.mp4", init)
        http.media("https://audio.example/atmos/1.mp4", seg1)
        http.media("https://audio.example/atmos/2.mp4", seg2)

        val dir = Files.createTempDirectory("qtide-tidal-eac3").toFile()
        try {
            val target = File(dir, "atmos.part")
            val ready = File(target.path + ".ready")
            // Like Apple's Hiro download, an fMP4 fill must not expose a growing `.part`:
            // Media3/Mochy cannot play a growing raw-fMP4 stream, so no ready marker may
            // appear while the init/segments are being fetched.
            http.onOpenStream = { url ->
                assertFalse("fMP4 fill published a growing-file marker at $url", ready.exists())
            }
            val meta = TidalClient(secrets, http).cachedAudioFile("123", Quality.HIRES, target, true)!!

            assertEquals("audio/mp4", meta.mime)
            assertEquals("eac3", meta.codec)
            assertTrue(meta.label.orEmpty().contains("Dolby Atmos"))
            assertTrue(meta.label.orEmpty().contains("E-AC-3 JOC"))

            val out = target.readBytes()
            val sidxSize = 32 + 12 * 2
            assertEquals(init.size + sidxSize + seg1.size + seg2.size, out.size)

            // fMP4 box order: init (ftyp + moov/dec3), synthesized sidx, then moof+mdat segments.
            val types = NativeAudio.topLevelBoxes(out).map { it.type }
            assertEquals(listOf("ftyp", "moov", "sidx", "moof", "mdat", "moof", "mdat"), types)
            assertArrayEquals(init, out.copyOfRange(0, init.size))
            assertArrayEquals(seg1, out.copyOfRange(init.size + sidxSize, init.size + sidxSize + seg1.size))
            assertArrayEquals(seg2, out.copyOfRange(init.size + sidxSize + seg1.size, out.size))
            assertEquals("ftyp", String(out, 4, 4, Charsets.ISO_8859_1))

            // `dec3`/JOC configuration and both JOC payloads survive byte-for-byte.
            val text = String(out, Charsets.ISO_8859_1)
            assertTrue("dec3 box must be preserved in moov", text.contains("dec3"))
            assertTrue(containsBytes(out, dec3Payload))
            assertTrue(containsBytes(out, joc1))
            assertTrue(containsBytes(out, joc2))

            // The inserted sidx indexes each media segment (byte size + ms duration).
            val sidxStart = init.size
            val sidx = out.copyOfRange(sidxStart, sidxStart + sidxSize)
            val buf = ByteBuffer.wrap(sidx)
            assertEquals(sidxSize, buf.getInt(0))
            assertEquals("sidx", String(sidx, 4, 4, Charsets.ISO_8859_1))
            assertEquals(0, buf.getInt(8)) // version 0, flags 0
            assertEquals(1, buf.getInt(12)) // reference_ID
            assertEquals(1000, buf.getInt(16)) // timescale
            assertEquals(0, buf.getInt(20)) // earliest_presentation_time
            assertEquals(0, buf.getInt(24)) // first_offset
            assertEquals(2, buf.getShort(30).toInt())
            assertEquals(seg1.size, buf.getInt(32) and 0x7fffffff)
            assertEquals(1000, buf.getInt(36))
            assertEquals(0x90000000.toInt(), buf.getInt(40))
            assertEquals(seg2.size, buf.getInt(44) and 0x7fffffff)
            assertEquals(1000, buf.getInt(48))
            assertEquals(0x90000000.toInt(), buf.getInt(52))

            // Init + both media segments are streamed; probes sized the segments.
            assertTrue(http.streams.contains("https://audio.example/atmos/init.mp4"))
            assertEquals(3, http.streams.size)
            assertEquals(2, http.probes.size)
            assertFalse(File(target.path + ".ready").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dashEac3PlaybackAndDownloadProduceTheSameFmp4() {
        val http = MediaTidalHttp()
        session(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val init = testMp4Box("ftyp", "iso6".toByteArray()) + testMp4Box("moov", testMp4Box("dec3", ByteArray(8)))
        val seg1 = testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", byteArrayOf(0x0B, 0x77, 0x01))
        val seg2 = testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", byteArrayOf(0x0B, 0x77, 0x02))
        http.media("https://audio.example/atmos/init.mp4", init)
        http.media("https://audio.example/atmos/1.mp4", seg1)
        http.media("https://audio.example/atmos/2.mp4", seg2)

        val dir = Files.createTempDirectory("qtide-tidal-eac3-paths").toFile()
        try {
            val client = TidalClient(secrets, http)
            val playback = client.resolveStream("123", Quality.HIRES, atmosWanted = true, nativeFile = false) as ResolvedStream.Cached
            val download = client.resolveStream("123", Quality.HIRES, atmosWanted = true, nativeFile = true) as ResolvedStream.Cached

            assertEquals(playback.cacheKey, download.cacheKey)
            assertEquals(playback.meta, download.meta)
            assertEquals("m4a", download.meta.fileExtension)
            assertEquals("mp4", download.meta.container)
            assertEquals("audio/mp4", download.meta.contentType)

            val playTarget = File(dir, "play.part")
            val downloadTarget = File(dir, "download.part")
            val playMeta = client.cachedAudioFile("123", Quality.HIRES, playTarget, true, false, playback.cacheKey)!!
            val downloadMeta = client.cachedAudioFile("123", Quality.HIRES, downloadTarget, true, true, download.cacheKey)!!
            assertEquals("audio/mp4", playMeta.mime)
            assertEquals("audio/mp4", downloadMeta.mime)
            assertEquals("eac3", playMeta.codec)
            assertEquals("eac3", downloadMeta.codec)

            val playBytes = playTarget.readBytes()
            val downloadBytes = downloadTarget.readBytes()
            assertArrayEquals(playBytes, downloadBytes)
            assertEquals("ftyp", String(downloadBytes, 4, 4, Charsets.ISO_8859_1))
            assertEquals(
                listOf("ftyp", "moov", "sidx", "moof", "mdat", "moof", "mdat"),
                NativeAudio.topLevelBoxes(downloadBytes).map { it.type },
            )
            assertEquals("m4a", AudioFormat.extensionFor(downloadMeta.codec, downloadMeta.mime))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyRawEac3CacheKeyIsRejected() {
        val http = MediaTidalHttp()
        session(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val dir = Files.createTempDirectory("qtide-tidal-eac3-old-key").toFile()
        try {
            val target = File(dir, "atmos.part")
            val oldKey = AudioCache.keyFor(Service.TIDAL, "123", Quality.HIRES) + "-dash-eac3-atmos"
            val error = assertThrows(ServiceException::class.java) {
                TidalClient(secrets, http).cachedAudioFile("123", Quality.HIRES, target, true, true, oldKey)
            }
            assertEquals("stream_unavailable", error.code)
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tidalAtmosStreamRouteServesSeekableFmp4ForPlaybackAndDownload() {
        val http = MediaTidalHttp()
        session(http)
        // Two /stream resolves (playback + download): track info + OpenAPI manifest each.
        repeat(2) {
            http.enqueueJson(200, atmosTrackJson)
            http.enqueueJson(200, openApiManifestJson(atmosXml))
        }
        val init = testMp4Box("ftyp", "iso6".toByteArray()) + testMp4Box("moov", testMp4Box("dec3", ByteArray(8)))
        val seg1 = testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", byteArrayOf(0x0B, 0x77, 0x11, 0x22))
        val seg2 = testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", byteArrayOf(0x0B, 0x77, 0x33, 0x44))
        http.media("https://audio.example/atmos/init.mp4", init)
        http.media("https://audio.example/atmos/1.mp4", seg1)
        http.media("https://audio.example/atmos/2.mp4", seg2)
        val sidx = NativeAudio.buildSidx(listOf(seg1.size.toLong(), seg2.size.toLong()), listOf(1000L, 1000L))!!
        val expected = init + sidx + seg1 + seg2

        val client = TidalClient(secrets, http)
        val dir = Files.createTempDirectory("qtide-tidal-route").toFile()
        val cache = AudioCache(File(dir, "cache"), maxBytes = 64L * 1024 * 1024, maxFiles = 10, protectRecentMs = 0)
        val jobs = DownloadJobs()
        val pathKey = "0123456789abcdef0123456789abcdef"
        lateinit var router: Router
        val server = LoopbackHttpServer(port = 0, handler = { req -> router.handle(req) })
        server.start()
        try {
            val port = server.actualPort
            router = Router(
                pathKey = pathKey,
                port = port,
                backends = { if (it == Service.TIDAL) client else null },
                tokens = TokenManager(),
                cache = cache,
                jobs = jobs,
                version = "0.1.0",
            )

            // Playback (no download intent) -> fMP4 `.m4a`.
            val playStream = TestHttp.request(port, "GET", "/$pathKey/tidal/stream/123?quality=hires&atmos=auto")
            assertEquals(200, playStream.status)
            val pj = QtideJson.parseToJsonElement(playStream.text()).jsonObject
            assertEquals("eac3-joc", pj["format"]!!.jsonPrimitive.content)
            assertEquals("eac3", pj["codec"]!!.jsonPrimitive.content)
            assertEquals("mp4", pj["container"]!!.jsonPrimitive.content)
            assertEquals("audio/mp4", pj["mimeType"]!!.jsonPrimitive.content)
            val playUrl = pj["url"]!!.jsonPrimitive.content
            assertTrue("Tidal Atmos playback URL must end in .m4a: $playUrl", playUrl.endsWith(".m4a"))
            val playPath = playUrl.removePrefix("http://127.0.0.1:$port")

            val full = TestHttp.request(port, "GET", playPath)
            assertEquals(200, full.status)
            assertEquals("audio/mp4", full.header("content-type"))
            assertEquals("attachment; filename=\"qtide-123.m4a\"", full.header("content-disposition"))
            assertEquals("bytes", full.header("accept-ranges"))
            assertEquals(expected.size.toString(), full.header("content-length"))
            assertArrayEquals(expected, full.body)
            assertEquals(
                listOf("ftyp", "moov", "sidx", "moof", "mdat", "moof", "mdat"),
                NativeAudio.topLevelBoxes(full.body).map { it.type },
            )

            val key = AudioCache.keyFor(Service.TIDAL, "123", Quality.HIRES)
            val cached = cache.get("$key-dash-mp4-eac3-atmos")
            assertTrue("cache must store the fMP4 file as .m4a", cached!!.filename.endsWith(".m4a"))
            assertEquals("audio/mp4", cached.mime)
            assertEquals("eac3", cached.codec)
            assertNull("old raw .eac3 cache key must not be used", cache.get("$key-dash-eac3-atmos"))

            // HEAD reports the assembled fMP4 size and MIME without a body.
            val head = TestHttp.request(port, "HEAD", playPath)
            assertEquals(200, head.status)
            assertEquals(expected.size.toString(), head.header("content-length"))
            assertEquals("audio/mp4", head.header("content-type"))
            assertEquals(0, head.body.size)

            // Range requests at several offsets (init, sidx, segment, tail) seek correctly.
            val ranges = listOf(
                0 to 15,
                20 to 99,
                init.size to init.size + sidx.size - 1,
                expected.size - 24 to expected.size - 1,
            )
            for ((start, end) in ranges) {
                val range = TestHttp.request(port, "GET", playPath, mapOf("Range" to "bytes=$start-$end"))
                assertEquals(206, range.status)
                assertEquals("bytes $start-$end/${expected.size}", range.header("content-range"))
                assertEquals((end - start + 1).toString(), range.header("content-length"))
                assertEquals("audio/mp4", range.header("content-type"))
                assertArrayEquals(expected.copyOfRange(start, end + 1), range.body)
            }

            // Explicit download intent gets the same fMP4 `.m4a` and shares the cache entry.
            val probesBefore = http.probes.size
            val streamsBefore = http.streams.size
            val downloadHeaders = mapOf("X-LW-Intent" to "download", "User-Agent" to "LastWave-Downloader/1.0")
            val downStream = TestHttp.request(
                port,
                "GET",
                "/$pathKey/tidal/stream/123?quality=hires&atmos=auto",
                downloadHeaders,
            )
            assertEquals(200, downStream.status)
            val dj = QtideJson.parseToJsonElement(downStream.text()).jsonObject
            assertEquals("mp4", dj["container"]!!.jsonPrimitive.content)
            assertEquals("audio/mp4", dj["mimeType"]!!.jsonPrimitive.content)
            val downUrl = dj["url"]!!.jsonPrimitive.content
            assertTrue("Tidal Atmos download URL must end in .m4a: $downUrl", downUrl.endsWith(".m4a"))
            val downAudio = TestHttp.request(port, "GET", downUrl.removePrefix("http://127.0.0.1:$port"))
            assertEquals(200, downAudio.status)
            assertEquals("audio/mp4", downAudio.header("content-type"))
            assertEquals("attachment; filename=\"qtide-123.m4a\"", downAudio.header("content-disposition"))
            assertArrayEquals(expected, downAudio.body)
            assertEquals("download must reuse the filled fMP4 cache entry", probesBefore, http.probes.size)
            assertEquals(streamsBefore, http.streams.size)
        } finally {
            server.stop()
            jobs.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
