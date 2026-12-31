package com.qtide.core.sources.tidal

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** OpenAPI `trackManifests`: Dolby Atmos (EAC3_JOC) and the Hi-Res FLAC fallback. */
class TidalAtmosTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to "rt-secret"))

    private fun client(http: FakeTidalHttp) = TidalClient(secrets, http)

    private val atmosXml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
        """<Representation id="atmos" codecs="ec-3" audioSamplingRate="48000" bandwidth="768000">""" +
        """<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="6"/>""" +
        """<SegmentTemplate timescale="48000" initialization="https://audio.example/atmos/init.mp4" media="https://audio.example/atmos/${'$'}Number$.mp4" startNumber="1">""" +
        """<SegmentTimeline><S d="48000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    private val flacXml = """<MPD><Period><AdaptationSet contentType="audio"><Representation id="FLAC_HIRES,96000,24" codecs="flac" audioSamplingRate="96000" bandwidth="4608000">""" +
        """<BaseURL>https://cdn.example/hires/</BaseURL><SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number$.m4s" /></Representation></AdaptationSet></Period></MPD>"""

    private val aacXml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
        """<Representation id="aac" codecs="mp4a.40.2" audioSamplingRate="44100" bandwidth="320000">""" +
        """<SegmentTemplate timescale="44100" initialization="https://audio.example/aac/init.mp4" media="https://audio.example/aac/${'$'}Number${'$'}.m4s" startNumber="1">""" +
        """<SegmentTimeline><S d="44100" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    private val atmosTrackJson = """{"id":123,"audioModes":["DOLBY_ATMOS"],"audioQuality":"LOW"}"""

    private val hiresTrackJson = """{"id":123,"audioModes":["DOLBY_ATMOS","HIRES_LOSSLESS","LOSSLESS","STEREO"],"audioQuality":"HI_RES_LOSSLESS"}"""

    private val hiresDashXml = """<MPD><Period><AdaptationSet><Representation id="a" audioSamplingRate="96000">""" +
        """<BaseURL>https://cdn.tidal.example/hires/</BaseURL>""" +
        """<SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number$.m4s" /></Representation></AdaptationSet></Period></MPD>"""

    private fun openApiRequests(http: FakeTidalHttp) =
        http.requests.filter { it.url.startsWith("https://openapi.tidal.com/v2/trackManifests/") }

    @Test
    fun atmosUsesOpenApiEac3JocManifestAndServesDashWithoutDataUri() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached

        assertEquals("eac3-joc", resolved.meta.format)
        assertEquals("eac3", resolved.meta.codec)
        assertEquals("mp4", resolved.meta.container)
        assertEquals("none", resolved.meta.manifest)
        assertEquals("audio/mp4", resolved.meta.contentType)
        assertEquals("m4a", resolved.meta.fileExtension)
        assertEquals(true, resolved.meta.atmos)
        assertEquals("DOLBY_ATMOS", resolved.meta.audioMode)
        assertEquals(listOf("DOLBY_ATMOS"), resolved.meta.audioModes)
        assertEquals("DOLBY_ATMOS", resolved.meta.audioQuality)
        assertEquals(48000, resolved.meta.sampleRate)
        assertTrue(resolved.meta.quality!!.contains("Dolby Atmos"))
        assertTrue(
            "DASH cache key must encode the MP4 container, codec and Atmos variant: ${resolved.cacheKey}",
            resolved.cacheKey.endsWith("-dash-mp4-eac3-atmos"),
        )
        assertFalse(resolved.meta.toString().contains("data:"))

        val open = openApiRequests(http).single()
        assertEquals(
            "https://openapi.tidal.com/v2/trackManifests/123?manifestType=MPEG_DASH&uriScheme=DATA&usage=DOWNLOAD&adaptive=false&formats=EAC3_JOC",
            open.url,
        )
        assertEquals("Bearer hires-access", open.headers["Authorization"])
        assertEquals("application/vnd.api+json", open.headers["Accept"])
        assertEquals(0, http.requests.count { it.url.contains("playbackinfopostpaywall") })
        assertEquals(5, http.requests.size)
    }

    @Test
    fun stereoAndAtmosCacheKeysStayApartForTheSameTrack() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))
        val tidal = client(http)
        val atmos = tidal.resolveStream("123", Quality.HIGH, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("mp4", atmos.meta.container)
        assertTrue(atmos.cacheKey.endsWith("-dash-mp4-eac3-atmos"))

        // Stereo AAC DASH on the same track/quality must use a different cache key.
        http.enqueueJson(200, """{"id":123,"audioModes":["DOLBY_ATMOS","STEREO"],"audioQuality":"HIGH"}""")
        http.enqueueJson(200, playbackDashJson(aacXml, audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")
        val stereo = tidal.resolveStream("123", Quality.HIGH, atmosWanted = false) as ResolvedStream.Cached
        assertEquals("aac", stereo.meta.codec)
        assertEquals("mp4", stereo.meta.container)
        assertEquals("audio/mp4", stereo.meta.contentType)
        assertTrue(stereo.cacheKey.endsWith("-dash-mp4-aac"))
        assertFalse("stereo and Atmos fills must never share a cache entry", stereo.cacheKey == atmos.cacheKey)
    }

    @Test
    fun atmosHintWithoutCatalogAtmosModeStillUsesOpenApiEac3Joc() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        // `/v1/tracks` can list only the stereo mix while OpenAPI still serves EAC3_JOC;
        // Mochy's lossless pick sends quality=lossless&atmos=auto and must still get Atmos.
        http.enqueueJson(200, """{"id":123,"audioModes":["STEREO"],"audioQuality":"HI_RES_LOSSLESS"}""")
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = client(http).resolveStream("123", Quality.LOSSLESS, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("eac3", resolved.meta.codec)
        assertEquals("eac3-joc", resolved.meta.format)
        assertEquals(true, resolved.meta.atmos)
        assertEquals("DOLBY_ATMOS", resolved.meta.audioMode)
        assertEquals(1, openApiRequests(http).size)
        assertEquals(0, http.requests.count { it.url.contains("playbackinfopostpaywall") })
    }

    @Test
    fun permanentAtmosRefusalFallsBackToStereoAndSkipsOpenApiOnReplay() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        val stereoOnlyTrack = """{"id":123,"audioModes":["STEREO"],"audioQuality":"HIGH"}"""
        http.enqueueJson(200, stereoOnlyTrack)
        http.enqueueJson(403, """{"errors":[{"code":"CLIENT_NOT_ENTITLED","detail":"not entitled"}]}""")
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/stereo.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")

        val httpClient = client(http)
        val first = httpClient.resolveStream("123", Quality.HIGH, atmosWanted = true) as ResolvedStream.Proxy
        assertEquals("aac", first.meta.codec)
        assertEquals(false, first.meta.atmos)
        assertEquals(1, openApiRequests(http).size)

        http.enqueueJson(200, stereoOnlyTrack)
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/stereo.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")

        val second = httpClient.resolveStream("123", Quality.HIGH, atmosWanted = true) as ResolvedStream.Proxy
        assertEquals("aac", second.meta.codec)
        assertEquals(false, second.meta.atmos)
        assertEquals(1, openApiRequests(http).size)
    }

    @Test
    fun atmosAttemptFallsBackToHiResWhenAtmosIsUnavailable() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, hiresTrackJson)
        http.enqueue(503, "unavailable")
        http.enqueueJson(200, playbackDashJson(hiresDashXml))

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.codec)
        assertEquals(96000, resolved.meta.sampleRate)
        assertEquals("HI_RES_LOSSLESS", resolved.meta.audioQuality)
        assertEquals(false, resolved.meta.atmos)
        assertEquals("STEREO", resolved.meta.audioMode)
        assertEquals(1, openApiRequests(http).size)
    }

    @Test
    fun atmosAttemptFallsBackToLosslessWhenHiResIsUnavailable() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, """{"id":123,"audioModes":["LOSSLESS","STEREO"],"audioQuality":"LOSSLESS"}""")
        http.enqueue(503, "unavailable")
        http.enqueue(404, """{"error":"notFound"}""")
        http.enqueueJson(
            200,
            playbackBtsJson("https://cdn.tidal.example/cd/track.flac", codecs = "flac", audioQuality = "LOSSLESS"),
        )
        http.enqueue(503, "unavailable")

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Proxy
        assertEquals("flac", resolved.meta.codec)
        assertEquals(44100, resolved.meta.sampleRate)
        assertEquals(16, resolved.meta.bitDepth)
        assertEquals("LOSSLESS", resolved.meta.audioQuality)
        assertEquals(false, resolved.meta.atmos)
        assertEquals("STEREO", resolved.meta.audioMode)
        val play = http.requests.filter { it.url.contains("playbackinfopostpaywall") }
        assertEquals(listOf("HI_RES_LOSSLESS", "LOSSLESS"), play.map { url ->
            Regex("audioquality=([A-Z_]+)").find(url.url)!!.groupValues[1]
        })
    }

    @Test
    fun rateLimitedAtmosAttemptIsNotCachedAsNoAtmos() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        val stereoOnlyTrack = """{"id":123,"audioModes":["STEREO"],"audioQuality":"HIGH"}"""
        http.enqueueJson(200, stereoOnlyTrack)
        http.enqueueJson(429, """{"error":"rate limited"}""")
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/stereo.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")

        val httpClient = client(http)
        httpClient.resolveStream("123", Quality.HIGH, atmosWanted = true)
        assertEquals(1, openApiRequests(http).size)

        http.enqueueJson(200, stereoOnlyTrack)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val second = httpClient.resolveStream("123", Quality.HIGH, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("eac3", second.meta.codec)
        assertEquals("eac3-joc", second.meta.format)
        assertEquals(2, openApiRequests(http).size)
    }

    @Test
    fun previewManifestIsRejectedAndRetriedWithPlaybackUsage() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml, presentation = "PREVIEW"))
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("eac3", resolved.meta.codec)

        val open = openApiRequests(http)
        assertEquals(2, open.size)
        assertTrue(open[0].url.contains("usage=DOWNLOAD"))
        assertTrue(open[1].url.contains("usage=PLAYBACK"))
    }

    @Test
    fun notEntitledAtmosFallsBackToTheStereoLadder() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(403, """{"errors":[{"code":"CLIENT_NOT_ENTITLED","detail":"not entitled"}]}""")
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/stereo.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Proxy
        assertEquals("aac", resolved.meta.codec)
        assertEquals("AAC 320", resolved.meta.quality)
        assertEquals(false, resolved.meta.atmos)
        assertEquals("STEREO", resolved.meta.audioMode)
        assertEquals(1, openApiRequests(http).size)
        assertTrue(http.requests.any { it.url.contains("playbackinfopostpaywall") && it.url.contains("audioquality=HIGH") })
    }

    // Tidal keeps the Dolby Atmos mix as a separate catalogue entry: stereo 100, Atmos twin 200
    // (different track ID and ISRC, same recording, same album, duration within a second).
    private val stereoBlindingLights =
        """{"id":100,"title":"Blinding Lights","version":"","duration":200,"explicit":false,"isrc":"USUG11904206",""" +
            """"audioModes":["STEREO"],"audioQuality":"HI_RES_LOSSLESS","artists":[{"name":"The Weeknd"}],"album":{"title":"After Hours"}}"""

    private val atmosTwinJson =
        """{"id":200,"title":"Blinding Lights","duration":200,"explicit":false,"isrc":"USUG11904251",""" +
            """"audioModes":["DOLBY_ATMOS"],"audioQuality":"LOW","artists":[{"name":"The Weeknd"}],"album":{"title":"After Hours"}}"""

    private val twinSearchJson = """{"items":[$stereoBlindingLights,$atmosTwinJson]}"""

    private fun openApiTrackIds(http: FakeTidalHttp) = openApiRequests(http).map { request ->
        Regex("/trackManifests/(\\d+)").find(request.url)!!.groupValues[1]
    }

    @Test
    fun stereoIdUpgradesToAtmosTwinViaSearchWhenAtmosIsWanted() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, stereoBlindingLights)
        http.enqueue(403, """{"errors":[{"code":"CLIENT_NOT_ENTITLED"}]}""")
        http.enqueueJson(200, twinSearchJson)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = client(http).resolveStream("100", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("eac3", resolved.meta.codec)
        assertEquals("eac3-joc", resolved.meta.format)
        assertEquals(true, resolved.meta.atmos)
        assertEquals(48000, resolved.meta.sampleRate)
        assertTrue(resolved.cacheKey.endsWith("-dash-mp4-eac3-atmos"))
        assertEquals(listOf("100", "200"), openApiTrackIds(http))
        val search = http.requests.filter { it.url.contains("/v1/search/tracks") }
        assertEquals(1, search.size)
        assertTrue(search.single().url.contains("query=Blinding%20Lights%20The%20Weeknd"))
        assertEquals(0, http.requests.count { it.url.contains("playbackinfopostpaywall") })
    }

    @Test
    fun searchLearnsTwinPairSoStreamingTheStereoIdStillGetsAtmos() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, twinSearchJson)
        val tidal = client(http)
        val found = tidal.search("The Weeknd Blinding Lights", Quality.HIRES)
        assertEquals(listOf("100", "200"), found.map { it.id })

        http.enqueueJson(200, stereoBlindingLights)
        http.enqueue(403, """{"errors":[{"code":"CLIENT_NOT_ENTITLED"}]}""")
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = tidal.resolveStream("100", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(true, resolved.meta.atmos)
        assertEquals("eac3", resolved.meta.codec)
        // The pair learned from search avoids a second search during streaming.
        assertEquals(1, http.requests.count { it.url.contains("/v1/search/tracks") })
        assertEquals(listOf("100", "200"), openApiTrackIds(http))
    }

    @Test
    fun twinRefusalFallsBackToHiResAndRemembersNoAtmosForTheStereoId() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, stereoBlindingLights)
        http.enqueue(403, """{"errors":[{"code":"CLIENT_NOT_ENTITLED"}]}""")
        http.enqueueJson(200, twinSearchJson)
        http.enqueue(403, """{"errors":[{"code":"CLIENT_NOT_ENTITLED"}]}""")
        http.enqueueJson(200, playbackDashJson(hiresDashXml))

        val tidal = client(http)
        val resolved = tidal.resolveStream("100", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.codec)
        assertEquals(96000, resolved.meta.sampleRate)
        assertEquals("HI_RES_LOSSLESS", resolved.meta.audioQuality)
        assertEquals(false, resolved.meta.atmos)
        assertEquals(listOf("100", "200"), openApiTrackIds(http))

        // The stereo ID is remembered as having no Atmos: a replay goes straight to the stereo ladder.
        http.enqueueJson(200, stereoBlindingLights)
        http.enqueueJson(200, playbackDashJson(hiresDashXml))
        val replay = tidal.resolveStream("100", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(false, replay.meta.atmos)
        assertEquals(listOf("100", "200"), openApiTrackIds(http))
        assertEquals(1, http.requests.count { it.url.contains("/v1/search/tracks") })
    }

    @Test
    fun atmosCatalogueIdRequestedWithAtmosOffPlaysStereoHiResTwin() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, twinSearchJson)
        val tidal = client(http)
        tidal.search("The Weeknd Blinding Lights", Quality.HIRES)

        // The app holds the Atmos catalogue ID (e.g. from an older search) but has Atmos off.
        http.enqueueJson(200, atmosTwinJson)
        http.enqueueJson(200, stereoBlindingLights)
        http.enqueueJson(200, playbackDashJson(hiresDashXml))

        val resolved = tidal.resolveStream("200", Quality.HIRES, atmosWanted = false) as ResolvedStream.Cached
        assertEquals(false, resolved.meta.atmos)
        assertEquals("flac", resolved.meta.codec)
        assertEquals(96000, resolved.meta.sampleRate)
        assertEquals("HI_RES_LOSSLESS", resolved.meta.audioQuality)
        assertTrue(openApiRequests(http).isEmpty())
        val plays = http.requests.filter { it.url.contains("playbackinfopostpaywall") }
        assertEquals(1, plays.size)
        assertTrue(plays.single().url.contains("/tracks/100/playbackinfopostpaywall?"))
        assertTrue(plays.single().url.contains("audioquality=HI_RES_LOSSLESS"))
    }

    @Test
    fun losslessRequestUpgradesCdFlacToOpenApiHiResMaster() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, """{"id":123,"audioModes":["STEREO"],"audioQuality":"LOSSLESS"}""")
        http.enqueueJson(
            200,
            playbackBtsJson("https://cdn.tidal.example/cd/track.flac", codecs = "flac", audioQuality = "LOSSLESS"),
        )
        http.enqueueJson(200, openApiManifestJson(hiresDashXml, formats = listOf("FLAC_HIRES")))

        val resolved = client(http).resolveStream("123", Quality.LOSSLESS, atmosWanted = false) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.codec)
        assertEquals(96000, resolved.meta.sampleRate)
        assertEquals("HI_RES_LOSSLESS", resolved.meta.audioQuality)
        assertEquals(false, resolved.meta.atmos)
        assertEquals(1, openApiRequests(http).size)
        assertTrue(openApiRequests(http).single().url.contains("formats=FLAC_HIRES"))
    }

    @Test
    fun assetNotReady401IsRetriedBeforeFallingBack() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(401, """{"subStatus":"4005","userMessage":"Asset is not ready for playback"}""")
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(true, resolved.meta.atmos)
        assertEquals(2, openApiRequests(http).size)
        // The session was not re-opened for an asset that is merely still preparing.
        assertEquals(2, http.requests.count { it.url.endsWith("/token") })
    }

    @Test
    fun unauthorizedOpenApiRefreshesTheSessionOnceAndRetries() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueue(401, """{"error":"unauthorized"}""")
        enqueueSession(http)
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        val resolved = client(http).resolveStream("123", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(true, resolved.meta.atmos)
        assertEquals(4, http.requests.count { it.url.endsWith("/token") })
        assertEquals(2, openApiRequests(http).size)
        assertTrue(openApiRequests(http).all { it.headers["Authorization"] == "Bearer hires-access" })
    }

    @Test
    fun withoutAnAtmosHintAtmosTrackStaysOnTheStereoLadder() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, atmosTrackJson)
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/stereo.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Proxy
        assertEquals("aac", resolved.meta.codec)
        assertEquals(false, resolved.meta.atmos)
        assertEquals(0, openApiRequests(http).size)
    }

    @Test
    fun hiresOpenApiFlacFallbackWhenTheStandardLadderYieldsNoFlac() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, hiresTrackJson)
        // Standard Hi-Res rung answers AAC, the CD rung is gone: try OpenAPI FLAC_HIRES/FLAC.
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/hi.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")
        http.enqueueJson(200, openApiManifestJson(flacXml, formats = listOf("FLAC_HIRES")))

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.format)
        assertEquals("flac", resolved.meta.codec)
        assertEquals("flac", resolved.meta.container)
        assertEquals("none", resolved.meta.manifest)
        assertEquals("audio/flac", resolved.meta.contentType)
        assertEquals("96 kHz · FLAC", resolved.meta.quality)
        assertEquals(96000, resolved.meta.sampleRate)
        assertEquals(24, resolved.meta.bitDepth)
        assertEquals("HI_RES_LOSSLESS", resolved.meta.audioQuality)
        assertEquals("STEREO", resolved.meta.audioMode)
        assertEquals(false, resolved.meta.atmos)
        assertTrue(resolved.cacheKey.endsWith("-dash-flac"))
        assertFalse(resolved.meta.toString().contains("data:"))

        val open = openApiRequests(http).single()
        assertTrue(open.url.contains("usage=DOWNLOAD"))
        assertTrue(open.url.contains("formats=FLAC_HIRES&formats=FLAC"))
        assertEquals("Bearer hires-access", open.headers["Authorization"])
    }

    @Test
    fun retryableManifestErrorRetriesWithTheLastFormatOnly() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, hiresTrackJson)
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/hi.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")
        http.enqueueJson(403, """{"errors":[{"code":"PREREQUISITE_MISSING"}]}""")
        http.enqueueJson(200, openApiManifestJson(flacXml, formats = listOf("FLAC")))

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.codec)
        assertEquals("HI_RES_LOSSLESS", resolved.meta.audioQuality)

        val open = openApiRequests(http)
        assertEquals(2, open.size)
        assertTrue(open[0].url.contains("formats=FLAC_HIRES&formats=FLAC"))
        assertTrue(open[1].url.contains("usage=DOWNLOAD"))
        assertTrue(open[1].url.endsWith("formats=FLAC"))
    }

    @Test
    fun unreadableManifestDataUriFallsBackToStereoInsteadOfFailing() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, hiresTrackJson)
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/hi.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")
        http.enqueueJson(200, """{"data":{"attributes":{"formats":["FLAC_HIRES"],"uri":"data:application/dash+xml,<MPD/>","trackPresentation":"FULL"}}}""")

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Proxy
        assertEquals("aac", resolved.meta.codec)
        assertNotNull(resolved.upstreamUrl)
        assertEquals(false, resolved.meta.atmos)
        assertEquals("STEREO", resolved.meta.audioMode)
    }
}
