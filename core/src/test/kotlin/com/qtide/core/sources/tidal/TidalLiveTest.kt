package com.qtide.core.sources.tidal

import com.qtide.core.audio.NativeAudio
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitPolicy
import com.qtide.core.search.TrackMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Manual live check against a real Tidal account with Dolby Atmos + Hi-Res access. Runs only
 * with `-Dqtide.live=1` (forwarded to the test JVM by `core/build.gradle.kts`) and
 * `QTIDE_TIDAL_REFRESH_TOKEN` set in the environment; CI skips it. The token is never printed.
 */
class TidalLiveTest {

    @Test
    fun searchShowsAtmosOnStereoIdAndToggleChoosesAtmosOrStereoFmp4() {
        assumeTrue("live tests disabled", System.getProperty("qtide.live") == "1")
        val refresh = System.getenv("QTIDE_TIDAL_REFRESH_TOKEN").orEmpty()
        assumeTrue("Tidal refresh token not set", refresh.isNotBlank())

        val secrets = SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to refresh))
        val client = TidalClient(secrets, OkHttpHttpClient())
        val query = "The Weeknd Blinding Lights"

        val tracks = client.search(query, Quality.HIRES)
        assertTrue("search returned no tracks", tracks.isNotEmpty())
        val stereo = tracks.firstOrNull {
            it.atmos != true && it.title.startsWith("Blinding Lights") && !it.title.contains("Remix", true)
        }
        assertNotNull("no stereo Blinding Lights row in search results", stereo)
        val stereoRow = stereo!!
        val twin = TrackMatcher.tidalAtmosTwin(stereoRow, tracks)
        assertNotNull("no Atmos twin found for stereo id ${stereoRow.id}", twin)
        val twinRow = twin!!

        // Same transformation Handlers.search applies to every Tydal search: one Apple-style
        // row per recording keeps the stereo ID but advertises the Atmos twin's metadata.
        val ranked = TrackMatcher.merge(
            TrackMatcher.preferTidalAtmos(TrackMatcher.rank(tracks, query, ExplicitPolicy.DEFAULT)),
        )
        assertEquals("Apple-style row keeps the stereo ID", stereoRow.id, ranked.first().id)
        assertEquals(true, ranked.first().atmos)
        assertEquals("DOLBY_ATMOS", ranked.first().audioQuality)
        assertEquals("eac3-joc", ranked.first().format)
        assertFalse("separate Atmos copy should be collapsed", ranked.any { it.id == twinRow.id })

        val viaTwin = client.resolveStream(ranked.first().id, Quality.HIRES, atmosWanted = true)
        assertTrue("expected a cached fMP4 Atmos stream, got $viaTwin", viaTwin is ResolvedStream.Cached)
        val atmos = viaTwin as ResolvedStream.Cached
        assertEquals(true, atmos.meta.atmos)
        assertEquals("eac3-joc", atmos.meta.format)
        assertEquals("eac3", atmos.meta.codec)
        assertEquals("mp4", atmos.meta.container)
        assertEquals("m4a", atmos.meta.fileExtension)
        assertEquals("audio/mp4", atmos.meta.contentType)
        assertEquals(48000, atmos.meta.sampleRate)
        assertTrue(atmos.cacheKey.endsWith("-dash-mp4-eac3-atmos"))

        // Full download: the assembled file must be a real seekable fMP4 (ftyp+moov+sidx+moof/mdat).
        val dir = Files.createTempDirectory("qtide-tidal-live").toFile()
        try {
            val target = File(dir, "atmos.m4a")
            val meta = client.cachedAudioFile(ranked.first().id, Quality.HIRES, target, true, false, atmos.cacheKey)
            assertNotNull("Atmos fill returned no metadata", meta)
            assertEquals("audio/mp4", meta!!.mime)
            assertEquals("eac3", meta.codec)
            val bytes = target.readBytes()
            assertTrue("assembled fMP4 is suspiciously small (${bytes.size} bytes)", bytes.size > 1_000_000)
            val boxes = NativeAudio.topLevelBoxes(bytes).map { it.type }
            assertEquals("ftyp", boxes.first())
            assertTrue("moov missing: $boxes", "moov" in boxes)
            assertTrue("sidx missing: $boxes", "sidx" in boxes)
            assertTrue("moof missing: $boxes", "moof" in boxes)
            assertTrue("mdat missing: $boxes", "mdat" in boxes)
            assertTrue("dec3/JOC box missing in moov", String(bytes, Charsets.ISO_8859_1).contains("dec3"))
        } finally {
            dir.deleteRecursively()
        }

        // Stream-time upgrade: a fresh client has no twin map yet, so a request for the stereo
        // track ID itself must find the twin through search and still return Atmos.
        val fresh = TidalClient(secrets, OkHttpHttpClient())
        val viaStereo = fresh.resolveStream(stereoRow.id, Quality.HIRES, atmosWanted = true)
        assertTrue("stereo ID should still resolve to an Atmos stream, got $viaStereo", viaStereo is ResolvedStream.Cached)
        val upgraded = viaStereo as ResolvedStream.Cached
        assertEquals(true, upgraded.meta.atmos)
        assertEquals("eac3", upgraded.meta.codec)
        assertTrue(upgraded.cacheKey.endsWith("-dash-mp4-eac3-atmos"))
        assertFalse(upgraded.meta.toString().contains("data:"))

        // Atmos off must stay stereo from either catalogue ID, including the separate Atmos
        // ID (switched to its stereo twin at stream time).
        val offFromStereo = fresh.resolveStream(stereoRow.id, Quality.HIRES, atmosWanted = false)
        assertTrue("stereo ID should resolve a cached FLAC when Atmos is off", offFromStereo is ResolvedStream.Cached)
        val stereoStream = offFromStereo as ResolvedStream.Cached
        assertEquals(false, stereoStream.meta.atmos)
        assertEquals("flac", stereoStream.meta.codec)
        val offFromAtmosId = fresh.resolveStream(twinRow.id, Quality.HIRES, atmosWanted = false)
        assertTrue("Atmos ID with Atmos off must fall back to its stereo twin", offFromAtmosId is ResolvedStream.Cached)
        val stereoViaAtmosId = offFromAtmosId as ResolvedStream.Cached
        assertEquals(false, stereoViaAtmosId.meta.atmos)
        assertEquals("flac", stereoViaAtmosId.meta.codec)
    }
}
