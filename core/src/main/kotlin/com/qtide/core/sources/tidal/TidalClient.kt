package com.qtide.core.sources.tidal

import com.qtide.core.audio.NativeAudio
import com.qtide.core.model.AccountInfo
import com.qtide.core.model.AudioFormat
import com.qtide.core.model.CachedAudioMeta
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.GrantedAudioBackend
import com.qtide.core.model.ServiceException
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitEditions
import com.qtide.core.search.TrackMatcher
import com.qtide.core.server.AudioCache
import com.qtide.core.server.DashProxy
import com.qtide.core.util.UrlCodec
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tidal backend: refresh-token session (CD + Hi-Res client pairs), catalog search, a
 * quality ceiling that falls back (`Hi-Res → CD`, `High → Low`) and the stream answer:
 * DASH manifests are served from `/audio/<token>.mpd` (XML absolutized, never a
 * `data:` URL); progressive FLAC/AAC files are proxied from Tidal's CDN.
 *
 * Tidal's OpenAPI `trackManifests` endpoint is used for Dolby Atmos (`EAC3_JOC`, asked
 * whenever the resolver is told Atmos is wanted and falling back to stereo when Tidal has no
 * immersive mix) and as a fallback for Hi-Res FLAC (`FLAC_HIRES`/`FLAC`) when the standard
 * playback endpoint did not produce the requested lossless tier. The server asks for Atmos
 * automatically on Tydal's top tier, so the effective order is Atmos → Hi-Res → Lossless
 * (→ AAC) without any setting. DASH XML is inspected codec-aware:
 * the best audio representation decides the codec, sample rate, bit depth and label, and
 * DRM-protected manifests are refused.
 *
 * The client ids/secrets are the public app pairs from the legacy module (plan 06 §4).
 * The user's tokens come live from [SecretSource] and never appear in logs or errors.
 */
class TidalClient(
    private val secrets: SecretSource,
    private val http: HttpClient = OkHttpHttpClient(),
) : GrantedAudioBackend {

    override val service: Service = Service.TIDAL

    /** Non-secret diagnostics (never contains a token). */
    @Volatile
    var lastReason: String = ""
        private set

    @Volatile
    var lastRefusal: String = ""
        private set

    private val lock = Any()
    private var session: TidalSession? = null
    private var sessionToken: String? = null

    /** Tracks not currently available in Atmos for this account. */
    private val noAtmosTracks = ConcurrentHashMap.newKeySet<String>()

    /**
     * Tidal serves Dolby Atmos as a separate catalogue entry (own track ID, often a different
     * ISRC/album edition). This maps a stereo track ID to its Atmos twin, learned from search
     * results and lazy stream-time lookups, so `atmos` requests upgrade even for IDs a client
     * already held before the twin was known.
     */
    private val twinTracks = ConcurrentHashMap<String, String>()

    /** Reverse pair (Atmos id → stereo id); lets an old/Atmos-ID request still play stereo. */
    private val stereoTwins = ConcurrentHashMap<String, String>()
    private data class CachedManifest(val found: TidalFound, val expiresAt: Long)
    private val manifests = LinkedHashMap<String, CachedManifest>(16, 0.75f, true)

    override fun verify(secret: SecretSource): AccountInfo? = TidalAuth.verify(secret, http)

    // ---- session -------------------------------------------------------------

    private fun reset() {
        synchronized(lock) {
            session = null
            sessionToken = null
            manifests.clear()
            noAtmosTracks.clear()
            twinTracks.clear()
            stereoTwins.clear()
        }
    }

    private fun rememberNoAtmos(trackId: String) {
        if (noAtmosTracks.size >= NO_ATMOS_CACHE_LIMIT) noAtmosTracks.clear()
        noAtmosTracks += trackId
    }

    private fun rememberTwin(stereoId: String, twinId: String) {
        if (stereoId.isEmpty() || twinId.isEmpty() || stereoId == twinId) return
        if (twinTracks.size >= TWIN_CACHE_LIMIT) {
            twinTracks.clear()
            stereoTwins.clear()
        }
        twinTracks[stereoId] = twinId
        stereoTwins[twinId] = stereoId
    }

    private fun sessionOrThrow(force: Boolean = false): TidalSession {
        val token = secrets.get(SecretSource.TIDAL_REFRESH_TOKEN)?.trim().orEmpty()
        if (token.isEmpty()) {
            reset()
            throw ServiceException("signed_out", 404)
        }
        if (!force) {
            synchronized(lock) {
                val current = session
                if (current != null && sessionToken == token) return current
            }
        }
        val opened = try {
            TidalAuth.open(http, token)
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        if (opened == null) {
            reset()
            throw ServiceException("signed_out", 404)
        }
        synchronized(lock) {
            if (sessionToken != token) {
                manifests.clear()
                noAtmosTracks.clear()
                twinTracks.clear()
                stereoTwins.clear()
            }
            session = opened
            sessionToken = token
        }
        return opened
    }

    private fun get(url: String, token: String): HttpResult = try {
        http.get(url, mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"))
    } catch (e: IOException) {
        throw ServiceException("upstream_error", 502, cause = e)
    }

    // ---- search --------------------------------------------------------------

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        // Edition hint words (`explicit`, `clean`, `sansürsüz`, …) never go upstream.
        val q = ExplicitEditions.parseQuery(query).cleaned
        if (q.isEmpty()) return emptyList()
        val tracks = searchTracksRaw(sessionOrThrow(), q)
        if (tracks.isNotEmpty()) {
            // Learn stereo-id → Atmos-edition pairs so stream requests for either ID can upgrade.
            for ((stereoId, twinId) in TrackMatcher.tidalAtmosTwinMap(tracks)) rememberTwin(stereoId, twinId)
        }
        return tracks
    }

    /** One `/v1/search/tracks` call; a 401 refreshes the session once before signing out. */
    private fun searchTracksRaw(initial: TidalSession, q: String): List<TrackCandidate> {
        var active = initial
        val url = "https://api.tidal.com/v1/search/tracks?query=${UrlCodec.percentEncode(q)}" +
            "&limit=$SEARCH_LIMIT&countryCode=${UrlCodec.percentEncode(active.country)}"
        var response = get(url, active.accessToken)
        if (response.status == 401) {
            active = sessionOrThrow(force = true)
            response = get(url, active.accessToken)
        }
        if (response.status == 401) throw ServiceException("signed_out", 404)
        if (response.status !in 200..299) return emptyList()
        val body = parseJsonObject(response.bodyText()) ?: return emptyList()
        val items = body.array("items") ?: return emptyList()
        val seenIds = HashSet<String>()
        val seenKeys = HashSet<String>()
        val result = ArrayList<TrackCandidate>()
        for (element in items) {
            val o = element as? JsonObject ?: continue
            val id = o.text("id")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seenIds.add(id)) continue

            val artists = o.array("artists")
                ?.mapNotNull { artist -> (artist as? JsonObject).text("name")?.takeIf { it.isNotBlank() } }
                ?.joinToString(", ")
                .orEmpty()
            val artist = artists.ifBlank { o.obj("artist").text("name").orEmpty() }
            val album = o.obj("album")

            val rawModes = LinkedHashSet<String>()
            o.stringList("audioModes").forEach { rawModes += it.trim().uppercase() }
            o.text("audioMode")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawModes += it.uppercase() }
            // Tidal puts the real availability tags in `mediaMetadata.tags` (search rows often
            // report only the base `audioQuality=LOSSLESS` there while the tags carry
            // HIRES_LOSSLESS / DOLBY_ATMOS). Read tags, modes and quality together so search
            // rows advertise Hi-Res/Dolby exactly like the other services.
            val tags = LinkedHashSet<String>()
            for (source in listOfNotNull(o, o.obj("mediaMetadata"))) {
                source.stringList("tags").forEach { tags += it.trim().uppercase() }
                source.stringList("audioModes").forEach { tags += it.trim().uppercase() }
            }
            val rawQuality = o.text("audioQuality")?.trim()?.takeIf { it.isNotEmpty() }
            val qualityUpper = rawQuality?.uppercase()
            val signals = (rawModes + tags + listOfNotNull(qualityUpper)).toList()
            val atmos = signals.any { it == "DOLBY_ATMOS" || it == "ATMOS" } || o.bool("atmos") == true
            val hires = signals.any { it.contains("HI_RES") || it.contains("HIRES") }
            val lossless = hires || signals.any { it.contains("LOSSLESS") || it == "FLAC" }
            if (atmos) rawModes += "DOLBY_ATMOS"
            val resolvedQuality = when {
                atmos -> "DOLBY_ATMOS"
                hires -> "HI_RES_LOSSLESS"
                lossless -> "LOSSLESS"
                else -> rawQuality
            }

            val explicit: Boolean? = if (o.containsKey("explicit") && o["explicit"] !is JsonNull) o.bool("explicit") else null
            val rawTitle = o.text("title").orEmpty()
            val version = o.text("version").orEmpty().trim()
            val title = if (version.isNotEmpty() && !rawTitle.contains(version, ignoreCase = true)) {
                "$rawTitle ($version)"
            } else {
                rawTitle
            }
            val candidate = TrackCandidate(
                id = id,
                title = title,
                artist = artist.takeIf { it.isNotBlank() },
                album = album.text("title")?.takeIf { it.isNotBlank() },
                durationSec = o.long("duration")?.toDouble(),
                isrc = o.text("isrc")?.takeIf { it.isNotBlank() },
                artworkUrl = normalizeArtwork(album.text("cover")),
                explicit = explicit,
                format = when {
                    atmos -> "eac3-joc"
                    lossless -> "flac"
                    else -> null
                },
                audioQuality = resolvedQuality,
                audioMode = when {
                    atmos -> "DOLBY_ATMOS"
                    "STEREO" in rawModes -> "STEREO"
                    else -> rawModes.firstOrNull()
                },
                audioModes = rawModes.toList(),
                atmos = if (atmos) true else null,
            )
            // Drop catalogue repeats (single/album edition with the same mix) while keeping
            // stereo/Atmos twins and explicit/clean editions, which differ in audioQuality,
            // audioModes, explicit flag or edition marker.
            val key = listOf(
                candidate.title.trim().lowercase(),
                candidate.artist.orEmpty().trim().lowercase(),
                candidate.durationSec?.let { Math.round(it).toString() }.orEmpty(),
                candidate.audioQuality.orEmpty().uppercase(),
                candidate.audioModes.joinToString(","),
                candidate.explicit?.toString().orEmpty(),
                ExplicitEditions.editionMarker(candidate.title)?.name.orEmpty(),
            ).joinToString("|")
            if (!seenKeys.add(key)) continue
            result += candidate
        }
        return result
    }

    private fun normalizeArtwork(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring("http://".length)
            TIDAL_COVER_ID.matches(trimmed) -> {
                // Tidal returns album.cover as a bare image UUID (e.g. "abc12345-...");
                // the CDN path splits it into its groups and appends a size.
                val path = trimmed.replace('-', '/').replace('_', '/').lowercase()
                "$TIDAL_IMAGE_BASE$path/$ARTWORK_SIZE.jpg"
            }
            else -> null
        }
    }

    // ---- stream --------------------------------------------------------------

    private data class Attempt(val found: TidalFound?, val status: Int, val refusal: String = "")

    private data class TrackInfo(
        val modes: Set<String>?,
        val unauthorized: Boolean = false,
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val durationSec: Double? = null,
        val explicit: Boolean? = null,
        val isAtmos: Boolean = false,
    ) {
        /** Minimal candidate used to pair this track with a Dolby Atmos twin; null when too sparse. */
        fun twinSource(trackId: String): TrackCandidate? {
            if (title.isBlank() || artist.isBlank() || durationSec == null) return null
            return TrackCandidate(
                id = trackId,
                title = title,
                artist = artist,
                album = album.ifBlank { null },
                durationSec = durationSec,
                explicit = explicit,
                atmos = if (isAtmos) true else null,
            )
        }
    }

    override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
        resolveStream(trackId, quality, atmosWanted = false)

    override fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? {
        val token = secrets.get(SecretSource.TIDAL_REFRESH_TOKEN)?.trim()
        val picked = resolveFound(trackId, quality, atmosWanted) ?: return null
        val resolved = resolvedFrom(trackId, quality, picked)
        if (resolved is ResolvedStream.Cached) synchronized(lock) {
            if (sessionToken == token) {
                manifests[resolved.cacheKey] = CachedManifest(picked, System.nanoTime() + MANIFEST_TTL_NS)
                if (manifests.size > MANIFEST_CACHE_LIMIT) manifests.remove(manifests.keys.first())
            }
        }
        return resolved
    }

    private fun resolveFound(trackId: String, quality: Quality, atmosWanted: Boolean, strict: Boolean = false): TidalFound? {
        var active = sessionOrThrow()
        lastReason = ""
        lastRefusal = ""
        var refreshed = false

        fun refreshOnce(): Boolean {
            if (refreshed) return false
            refreshed = true
            active = sessionOrThrow(force = true)
            return true
        }

        // Read the track's own audio modes/quality once (used for planning and the Atmos decision).
        var track = trackInfo(active, trackId)
        if (track.unauthorized && refreshOnce()) track = trackInfo(active, trackId)
        if (track.unauthorized) {
            reset()
            throw ServiceException("signed_out", 404)
        }
        var playId = trackId
        var modes = track.modes
        // A stored/requested Atmos catalogue ID must still play its stereo twin (Hi-Res →
        // Lossless) when the app has Atmos turned off or Atmos is unavailable.
        fun switchToStereoTwinIfNeeded() {
            if (playId != trackId || !track.isAtmos) return
            val stereoId = findStereoTwin(active, trackId, track) ?: return
            if (stereoId == trackId) return
            var stereo = trackInfo(active, stereoId)
            if (stereo.unauthorized && refreshOnce()) stereo = trackInfo(active, stereoId)
            if (stereo.unauthorized) {
                reset()
                throw ServiceException("signed_out", 404)
            }
            playId = stereoId
            track = stereo
            modes = stereo.modes
        }
        val found = ArrayList<TidalFound>()
        var lastStatus = 0
        var lastRefusalText = ""
        var lastReasonText = ""

        // 1) Dolby Atmos: OpenAPI trackManifests (EAC3_JOC) first when the app asked for Atmos
        // (`atmos=auto/on/...` on Tydal's lossless tiers; an absent or off value keeps the
        // stereo ladder, like Appel Music). `/v1/tracks` audioModes are not a reliable Atmos
        // signal (Tidal can omit DOLBY_ATMOS there while the OpenAPI manifest still serves
        // EAC3_JOC), so ask Tidal directly. `strict` is only used by cache fills that must
        // reproduce an already-resolved Atmos variant.
        if (strict && trackId in noAtmosTracks) throw ServiceException("atmos_unavailable", 404)
        if (atmosWanted && trackId !in noAtmosTracks) {
            var definitiveNoAtmos = false
            var rateLimited = false
            var atmosRefusal = ""
            var atmosReason = ""

            fun tryAtmos(id: String): TidalFound? {
                var outcome = openApiManifest(active, id, listOf("EAC3_JOC"))
                if (outcome.unauthorized && refreshOnce()) {
                    outcome = openApiManifest(active, id, listOf("EAC3_JOC"))
                }
                if (outcome.unauthorized) {
                    reset()
                    throw ServiceException("signed_out", 404)
                }
                if (outcome.status != 0) lastStatus = outcome.status
                val found = if (outcome.attrs != null) buildAtmosFound(outcome.attrs) else null
                if (found != null) return found
                val noAtmos = outcome.permanent || outcome.status == 404 || outcome.reason == "preview" ||
                    outcome.attrs?.let { "EAC3_JOC" !in it.formats } == true
                if (noAtmos) definitiveNoAtmos = true
                if (outcome.rateLimited) rateLimited = true
                if (lastRefusal.isNotBlank()) atmosRefusal = lastRefusal
                if (outcome.attrs == null && outcome.reason.isNotBlank()) atmosReason = "Tydal manifest ${outcome.reason}"
                return null
            }

            val direct = tryAtmos(trackId)
            if (direct != null) return direct
            if (definitiveNoAtmos) {
                // Tydal keeps the Dolby Atmos mix as its own catalogue entry (separate track ID,
                // often a different ISRC and album edition). When the requested ID itself has no
                // Atmos manifest, look up that twin and stream its EAC3_JOC manifest instead.
                val twinId = twinTracks[trackId] ?: findAtmosTwin(active, trackId, track)
                if (twinId != null && twinId != trackId) {
                    definitiveNoAtmos = false
                    val viaTwin = tryAtmos(twinId)
                    if (viaTwin != null) return viaTwin
                }
            }
            // A definite "no Atmos" answer is remembered; transient errors are retried next time.
            if (definitiveNoAtmos) rememberNoAtmos(trackId)
            if (atmosRefusal.isNotBlank()) lastRefusalText = atmosRefusal
            if (atmosReason.isNotBlank()) lastReasonText = atmosReason
            if (strict) {
                if (trackId in noAtmosTracks) throw ServiceException("atmos_unavailable", 404)
                if (rateLimited) throw ServiceException("rate_limited", 429)
                throw ServiceException("upstream_error", 502)
            }
        }

        // 2) Standard playback ladder (Hi-Res → CD → AAC), codec-aware. If the original ID was
        // an Atmos edition, use its stereo twin so the fallback is actually Hi-Res/Lossless.
        switchToStereoTwinIfNeeded()
        val steps = planFor(quality, modes)
        for (step in steps) {
            var attempt = one(active, playId, step)
            if (attempt.status == 401 && refreshOnce()) {
                attempt = one(active, playId, step)
            }
            if (attempt.status != 0) lastStatus = attempt.status
            if (attempt.refusal.isNotBlank()) lastRefusalText = attempt.refusal
            if (attempt.found != null) {
                found += attempt.found
                // Rungs are best-first: the first real lossless answer is the one to play.
                if (attempt.found.codec == "flac" || attempt.found.codec == "alac") break
            }
            if (attempt.status == 401) break
        }

        // The standard endpoint can answer a Hi-Res request with CD FLAC. Keep it as a fallback
        // and probe OpenAPI for the Hi-Res/FLAC master on both lossless tiers (quality is a
        // floor, not a ceiling; Lossless → Hi-Res upgrade applies here like Qobuz/Apple).
        var flacFound = found.firstOrNull { it.codec == "flac" || it.codec == "alac" }
        val highestFlac = quality == Quality.HIRES || quality == Quality.LOSSLESS
        val needsHiRes = highestFlac && flacFound?.isHiRes() != true
        val currentModes = modes
        val losslessPossible = currentModes == null || currentModes.isEmpty() ||
            currentModes.any { it == "HIRES_LOSSLESS" || it == "LOSSLESS" }
        val hasModes = !currentModes.isNullOrEmpty()
        if ((needsHiRes || (quality == Quality.LOSSLESS && flacFound == null && hasModes)) && losslessPossible &&
            (lastStatus != 404 || hasModes) && lastStatus != 401
        ) {
            var outcome = openApiManifest(active, playId, listOf("FLAC_HIRES", "FLAC"))
            if (outcome.unauthorized && flacFound == null && refreshOnce()) {
                outcome = openApiManifest(active, playId, listOf("FLAC_HIRES", "FLAC"))
            }
            if (outcome.unauthorized && flacFound == null) {
                reset()
                throw ServiceException("signed_out", 404)
            }
            if (outcome.status != 0) lastStatus = outcome.status
            val hiresFound = if (outcome.attrs != null) buildOpenApiFlacFound(outcome.attrs) else null
            if (hiresFound != null && (flacFound == null || hiresFound.isHiRes())) {
                found += hiresFound
                flacFound = hiresFound
            } else {
                if (lastRefusal.isNotBlank()) lastRefusalText = lastRefusal
                if (outcome.attrs == null && outcome.reason.isNotBlank()) lastReasonText = "Tydal manifest ${outcome.reason}"
            }
        }

        // What was asked for is lossless: take the first real FLAC and fall back to AAC only
        // when Tidal had none, with the label saying what it really is.
        val picked = flacFound ?: found.lastOrNull()
        if (picked == null) {
            lastRefusal = lastRefusalText
            lastReason = lastReasonText
            if (lastStatus == 401) {
                reset()
                throw ServiceException("signed_out", 404)
            }
            if (lastStatus == 404) return null
            lastReason = when {
                lastRefusal.isNotBlank() -> "Tydal stream refused: $lastRefusal"
                lastReason.isNotBlank() -> lastReason
                else -> "Tydal refused every quality step"
            }
            throw ServiceException("stream_unavailable", 404)
        }
        return picked
    }

    private fun TidalFound.isHiRes(): Boolean =
        (codec == "flac" || codec == "alac") && isHiResPcm(sampleRate, bitDepth)

    /**
     * DASH answers (Hi-Res FLAC, Dolby Atmos E-AC-3, ALAC/AAC) are delivered as a single
     * file through the audio cache: [cachedAudioFile] assembles the init + media segments
     * into `.part` (FLAC frames behind a real `fLaC`+STREAMINFO header, or the concatenated
     * fMP4 for E-AC-3/ALAC/AAC, optionally preceded by a synthetic `sidx` so players can
     * seek). Playback and downloads share the same fMP4 answer; no raw `.eac3` is produced.
     * Progressive answers stay a passthrough proxy of the upstream URL.
     */
    private fun resolvedFrom(trackId: String, quality: Quality, picked: TidalFound): ResolvedStream? {
        val meta = streamMetaFor(picked)
        return if (picked.xml != null) {
            ResolvedStream.Cached(
                cacheKey = dashCacheKey(trackId, quality, picked),
                meta = meta,
            )
        } else {
            ResolvedStream.Proxy(
                upstreamUrl = picked.url ?: return null,
                headers = emptyMap(),
                meta = meta,
            )
        }
    }

    /** Stream metadata with the real container/extension of what is actually served. */
    private fun streamMetaFor(picked: TidalFound): StreamMeta {
        val codec = AudioFormat.codecKey(picked.codec) ?: picked.codec
        if (picked.xml == null) {
            return StreamMeta(
                format = picked.format,
                codec = picked.codec,
                container = picked.container,
                manifest = picked.manifest,
                quality = picked.label,
                sampleRate = picked.sampleRate,
                bitDepth = picked.bitDepth,
                bitrate = picked.bitrate,
                contentType = picked.contentType,
                audioMode = picked.audioMode,
                audioModes = picked.audioModes,
                atmos = picked.atmos,
                audioQuality = picked.audioQuality,
            )
        }
        val (format, container, mime) = when (codec) {
            "flac" -> Triple("flac", "flac", "audio/flac")
            // Tidal Atmos (E-AC-3 JOC) is always served as the DASH fMP4 container, never raw.
            "eac3" -> Triple(if (picked.atmos == true) "eac3-joc" else "eac3", "mp4", "audio/mp4")
            "alac" -> Triple("alac", "mp4", "audio/mp4")
            else -> Triple("aac", "mp4", "audio/mp4")
        }
        return StreamMeta(
            format = format,
            codec = if (codec == "eac3" || codec == "alac" || codec == "flac") codec else "aac",
            container = container,
            manifest = "none",
            quality = picked.label,
            sampleRate = picked.sampleRate,
            bitDepth = if (codec == "aac") null else picked.bitDepth,
            bitrate = picked.bitrate,
            contentType = mime,
            audioMode = picked.audioMode,
            audioModes = picked.audioModes,
            atmos = picked.atmos,
            audioQuality = picked.audioQuality,
            fileExtension = if (codec == "eac3") "m4a" else null,
        )
    }

    private fun dashCacheKey(trackId: String, quality: Quality, picked: TidalFound): String {
        val codec = AudioFormat.codecKey(picked.codec) ?: "audio"
        val base = AudioCache.keyFor(Service.TIDAL, trackId, quality)
        val losslessVariant = if (codec == "flac" || codec == "alac") {
            "-${picked.sampleRate ?: 0}-${picked.bitDepth ?: 0}"
        } else ""
        // The container is part of the key: the old raw `.eac3` entries (`-dash-eac3-atmos`)
        // must never be reused for the fMP4 answer, and stereo/Atmos variants stay apart.
        val containerVariant = if (codec == "flac") "" else "-mp4"
        return "$base$losslessVariant-dash$containerVariant-$codec" + if (picked.atmos == true) "-atmos" else ""
    }

    // ---- DASH → native single file (streaming-friendly cache fill) -------------

    /**
     * Cache fill for a DASH track: re-resolves the manifest, then writes the native file
     * straight into [target]. FLAC fills may publish the `<target>.ready` marker (when the
     * segment sizes can be probed via a small Range GET) so the server can stream the
     * growing `.part` through [com.qtide.core.server.GrowingFileResponder]. fMP4 fills
     * (E-AC-3/Atmos, ALAC, AAC) deliberately publish no ready marker: like Apple's Hiro
     * download they wait for the complete file, then commit it to the cache and serve it
     * with normal Range responses. Media3/Mochy cannot play a growing raw-fMP4 stream.
     */
    override fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: File,
        atmosWanted: Boolean,
    ): CachedAudioMeta? = fillAudio(trackId, quality, target, atmosWanted, cacheKey = null)

    override fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: File,
        atmosWanted: Boolean,
        nativeFile: Boolean,
        cacheKey: String,
    ): CachedAudioMeta? = fillAudio(trackId, quality, target, atmosWanted, cacheKey)

    private fun fillAudio(
        trackId: String,
        quality: Quality,
        target: File,
        atmosWanted: Boolean,
        cacheKey: String?,
    ): CachedAudioMeta? {
        val token = secrets.get(SecretSource.TIDAL_REFRESH_TOKEN)?.trim()
        val cached = synchronized(lock) {
            if (cacheKey == null || sessionToken != token) null else
                manifests[cacheKey]?.takeIf { System.nanoTime() < it.expiresAt }?.found
        }
        val picked = cached ?: resolveFound(trackId, quality, atmosWanted, strict = atmosWanted && cacheKey != null)
            ?: return null
        if (cacheKey != null && (picked.xml == null || cacheKey != dashCacheKey(trackId, quality, picked))) {
            throw ServiceException("stream_unavailable", 404)
        }
        val xml = picked.xml ?: return null
        val meta = streamMetaFor(picked)
        val representations = DashProxy.extractRepresentations(xml) ?: throw ServiceException("upstream_error", 502)
        val rep = picked.representationId?.let { id -> representations.firstOrNull { it.id == id } }
            ?: pickDashRepresentation(representations, meta.codec)
            ?: throw ServiceException("upstream_error", 502)
        val ready = File(target.path + ".ready")
        try {
            when (meta.codec) {
                "flac" -> assembleFlac(rep, target, ready)
                // E-AC-3/Atmos keeps its fMP4 envelope (moov/dec3 + moof/mdat) for playback
                // and downloads alike, with a sidx index so players can seek. The fill waits
                // for the whole file (no ready marker), matching Apple's committed-cache flow.
                else -> assembleFmp4(rep, target)
            }
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        } finally {
            runCatching { ready.delete() }
            runCatching { File(ready.path + ".tmp").delete() }
        }
        return CachedAudioMeta(
            mime = meta.contentType ?: AudioFormat.mimeFor(meta.codec),
            codec = meta.codec,
            sampleRate = meta.sampleRate,
            bitDepth = meta.bitDepth,
            bitrate = meta.bitrate,
            label = meta.quality,
        )
    }

    private fun pickDashRepresentation(reps: List<DashProxy.Representation>, codec: String): DashProxy.Representation? {
        val pool = reps.filter { it.mediaUrls.isNotEmpty() || it.initUrl != null }
        if (pool.isEmpty()) return null
        fun kindOf(rep: DashProxy.Representation): String? {
            val c = TidalDash.codecKind(rep.codecs)
            return when {
                c != TidalDash.CodecKind.UNKNOWN -> when (c) {
                    TidalDash.CodecKind.FLAC -> "flac"
                    TidalDash.CodecKind.ALAC -> "alac"
                    TidalDash.CodecKind.EC3 -> "eac3"
                    TidalDash.CodecKind.AAC -> "aac"
                    else -> null
                }
                rep.mimeType.contains("flac", true) -> "flac"
                rep.mimeType.contains("ec-3", true) || rep.mimeType.contains("eac3", true) -> "eac3"
                else -> null
            }
        }
        val matching = pool.filter { kindOf(it) == codec }
        if (matching.isNotEmpty()) {
            return matching.maxByOrNull { it.mediaUrls.size + (if (it.initUrl != null) 1 else 0) }
        }
        // Single-representation manifests without codec attributes fall back to that entry.
        return if (pool.size == 1) pool.first() else null
    }

    private fun assembleFlac(rep: DashProxy.Representation, target: File, ready: File) {
        val initUrl = rep.initUrl ?: throw ServiceException("upstream_error", 502)
        val init = fetchSegment(initUrl, MAX_INIT_BYTES)
        val rawInfo = NativeAudio.streamInfoFromInit(init) ?: throw ServiceException("upstream_error", 502)
        // DASH init segments usually leave STREAMINFO's 36-bit total sample count at 0 (the
        // duration lives in the MPD). A native FLAC with totalSamples = 0 reports no duration
        // to the client's extractor: ExoPlayer never becomes seekable, the upgrade audition
        // waits on `known_duration` forever and the upgrade is dropped. Fill it from the
        // representation's manifest duration so the assembled file carries its real length.
        val rate = NativeAudio.flacSampleRate(NativeAudio.flacHeader(rawInfo))
        val durationMs = rep.durationMs
        val streamInfo = if (NativeAudio.flacTotalSamples(rawInfo) == 0L && durationMs != null && durationMs > 0 && rate != null) {
            NativeAudio.withFlacTotalSamples(rawInfo, (rate.toLong() * durationMs + 500L) / 1000L)
        } else {
            rawInfo
        }
        val header = NativeAudio.flacHeader(streamInfo)
        val urls = rep.mediaUrls
        if (urls.isEmpty()) throw ServiceException("upstream_error", 502)
        val layouts = probeAll(urls)
        FileOutputStream(target).use { out ->
            out.write(header)
            if (layouts != null) {
                writeReady(ready, header.size.toLong() + layouts.sumOf { it.outputBytes })
                for ((i, url) in urls.withIndex()) {
                    val segment = fetchSegment(url)
                    NativeAudio.writePayloads(segment, layouts[i], out)
                    out.flush()
                }
            } else {
                for (url in urls) {
                    val segment = fetchSegment(url)
                    for (range in NativeAudio.payloadRanges(segment)) {
                        out.write(segment, range.first, range.last - range.first + 1)
                    }
                    out.flush()
                }
            }
            out.flush()
        }
    }

    /**
     * E-AC-3/ALAC/AAC DASH: init (`ftyp` + `moov`, preserving `dec3`/JOC for Atmos) + media
     * segments concatenated into one fMP4 file. A `sidx` box is inserted between `moov` and
     * the first `moof` when the stream does not already carry one, so players (Media3) get
     * a seek map instead of treating the file as unseekable.
     *
     * No `.ready` marker is written: the file is only exposed after the fill job completes
     * and the cache adopts it (same committed-cache flow as Apple's Dolby Atmos M4A).
     */
    private fun assembleFmp4(rep: DashProxy.Representation, target: File) {
        val urls = rep.mediaUrls
        if (urls.isEmpty()) throw ServiceException("upstream_error", 502)
        val init = rep.initUrl?.let { fetchSegment(it, MAX_INIT_BYTES) } ?: ByteArray(0)
        val layouts = probeAll(urls)
        FileOutputStream(target).use { out ->
            out.write(init)
            if (layouts != null) {
                val sidx = if (NativeAudio.hasTopLevelBox(init, "sidx")) {
                    null
                } else {
                    NativeAudio.buildSidx(
                        segmentSizes = layouts.map { it.totalBytes },
                        segmentDurationsMs = rep.segmentDurationsMs,
                    )
                }
                if (sidx != null) out.write(sidx)
                for ((i, url) in urls.withIndex()) {
                    val segment = fetchSegment(url)
                    if (segment.size.toLong() != layouts[i].totalBytes) {
                        throw ServiceException("upstream_error", 502)
                    }
                    out.write(segment)
                    out.flush()
                }
            } else {
                for (url in urls) {
                    out.write(fetchSegment(url))
                    out.flush()
                }
            }
            out.flush()
        }
    }

    /** Probes every media segment's size/layout in parallel (small Range GETs). Null on any failure. */
    private fun probeAll(urls: List<String>): List<NativeAudio.SegmentLayout>? {
        if (urls.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(minOf(PROBE_THREADS, urls.size))
        try {
            val tasks = urls.map { url -> Callable { probeSegment(url) } }
            val futures = pool.invokeAll(tasks, PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val out = ArrayList<NativeAudio.SegmentLayout>(futures.size)
            for (future in futures) {
                val layout = try {
                    if (future.isCancelled) null else future.get()
                } catch (_: Exception) {
                    null
                }
                out += layout ?: return null
            }
            return out
        } catch (_: Exception) {
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeSegment(url: String): NativeAudio.SegmentLayout? {
        var result: com.qtide.core.net.HttpResult? = null
        for (attempt in 0 until 2) {
            result = try {
                http.get(url, mapOf("Range" to PROBE_RANGE), PROBE_MAX_BYTES)
            } catch (_: IOException) {
                null
            } catch (_: Exception) {
                null
            }
            if (result != null) break
        }
        val answer = result ?: return null
        val total = when (answer.status) {
            206 -> answer.header("content-range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
            // A CDN that ignored Range still told us the whole segment size in Content-Length.
            200 -> answer.header("content-length")?.trim()?.toLongOrNull()
            else -> null
        } ?: return null
        if (total <= 0 || total > MAX_SEGMENT_BYTES) return null
        return NativeAudio.layoutFromPrefix(answer.body, total)
    }

    private fun fetchSegment(url: String, maxBytes: Long = MAX_SEGMENT_BYTES): ByteArray {
        val call = try {
            http.openStream(url, "GET", emptyMap())
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        call.use {
            val status = try {
                call.status
            } catch (e: IOException) {
                throw ServiceException("upstream_error", 502, cause = e)
            }
            if (status !in 200..299) {
                throw ServiceException("upstream_error", 502)
            }
            val declared = call.header("content-length")?.toLongOrNull()
            if (declared != null && declared > maxBytes) throw ServiceException("upstream_error", 502)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            try {
                while (true) {
                    val n = call.body.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes) throw ServiceException("upstream_error", 502)
                    out.write(buffer, 0, n)
                }
            } catch (e: IOException) {
                throw ServiceException("upstream_error", 502, cause = e)
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) throw ServiceException("upstream_error", 502)
            return bytes
        }
    }

    private fun writeReady(ready: File, totalBytes: Long) {
        val json = "{\"total_bytes\":$totalBytes}"
        val tmp = File(ready.path + ".tmp")
        try {
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(ready)) {
                ready.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            runCatching { tmp.delete() }
        }
    }

    /**
     * Reads `/v1/tracks/{id}` (top-level object, or the legacy `data` array wrapper) and
     * turns `audioModes` + `audioQuality` into the planning set: `LOSSLESS`/`HIRES_LOSSLESS`
     * say which FLAC tiers exist, `STEREO`/`DOLBY_ATMOS` say the track is playable.
     */
    private fun trackInfo(active: TidalSession, trackId: String): TrackInfo {
        val url = "https://api.tidal.com/v1/tracks/$trackId?countryCode=${UrlCodec.percentEncode(active.country)}"
        val response = try {
            get(url, active.accessToken)
        } catch (e: ServiceException) {
            return TrackInfo(null)
        }
        if (response.status == 401) return TrackInfo(null, unauthorized = true)
        if (response.status !in 200..299) return TrackInfo(null)
        val body = parseJsonObject(response.bodyText()) ?: return TrackInfo(null)
        val song = (body.array("data")?.firstOrNull() as? JsonObject)
            ?: body.takeIf {
                it.text("id") != null || it.array("audioModes") != null ||
                    it.text("audioMode") != null || it.text("audioQuality") != null
            }
            ?: return TrackInfo(null)

        val actual = LinkedHashSet<String>()
        song.stringList("audioModes").forEach { actual += it.trim().uppercase() }
        song.text("audioMode")?.trim()?.takeIf { it.isNotEmpty() }?.let { actual += it.uppercase() }
        // `mediaMetadata.tags` is where Tidal reliably reports Hi-Res/Atmos availability.
        for (source in listOfNotNull(song, song.obj("mediaMetadata"))) {
            source.stringList("tags").forEach { actual += it.trim().uppercase() }
            source.stringList("audioModes").forEach { actual += it.trim().uppercase() }
        }
        val rawQuality = song.text("audioQuality")?.trim()?.takeIf { it.isNotEmpty() }
        val qualityUpper = rawQuality?.uppercase()
        if (qualityUpper == "DOLBY_ATMOS" || "DOLBY_ATMOS" in actual || song.bool("atmos") == true) {
            actual += "DOLBY_ATMOS"
        }

        val effective: Set<String>? = if (actual.isEmpty() && qualityUpper == null) {
            null
        } else {
            LinkedHashSet<String>().also { set ->
                set += actual
                when {
                    qualityUpper == null -> {}
                    qualityUpper.contains("HI_RES") || qualityUpper.contains("HIRES") -> {
                        set += "HIRES_LOSSLESS"
                        set += "LOSSLESS"
                    }
                    qualityUpper.contains("LOSSLESS") -> set += "LOSSLESS"
                    qualityUpper == "HIGH" || qualityUpper == "LOW" || qualityUpper == "NORMAL" -> set += "STEREO"
                    else -> {}
                }
            }
        }
        val rawTitle = song.text("title").orEmpty()
        val version = song.text("version").orEmpty().trim()
        val title = if (version.isNotEmpty() && !rawTitle.contains(version, ignoreCase = true)) {
            "$rawTitle ($version)"
        } else {
            rawTitle
        }
        val artist = song.array("artists")
            ?.mapNotNull { entry -> (entry as? JsonObject).text("name")?.takeIf { it.isNotBlank() } }
            ?.joinToString(", ")
            .orEmpty()
            .ifBlank { song.obj("artist").text("name").orEmpty() }
        val album = song.obj("album").text("title").orEmpty()
        val duration = song.long("duration")?.toDouble()
        val explicit: Boolean? = if (song.containsKey("explicit") && song["explicit"] !is JsonNull) song.bool("explicit") else null
        val isAtmos = "DOLBY_ATMOS" in actual || "DOLBY_ATMOS" in (effective ?: emptySet())
        return TrackInfo(
            modes = effective,
            title = title,
            artist = artist,
            album = album,
            durationSec = duration,
            explicit = explicit,
            isAtmos = isAtmos,
        )
    }

    /**
     * Finds the Dolby Atmos edition of a stereo track ID. Tidal's catalogue lists the Atmos mix as
     * a separate track (own ID, often a different ISRC and album edition), so a search by the
     * track's own title + artist is matched with [TrackMatcher.tidalAtmosTwin]. Best-effort:
     * failures return null and the caller keeps the stereo ladder. Found pairs are remembered.
     */
    private fun findAtmosTwin(active: TidalSession, trackId: String, info: TrackInfo): String? {
        twinTracks[trackId]?.let { return it }
        if (info.isAtmos) return null
        val source = info.twinSource(trackId) ?: return null
        val results = searchTwins(active, source) ?: return null
        val twin = TrackMatcher.tidalAtmosTwin(source, results) ?: return null
        rememberTwin(trackId, twin.id)
        return twin.id
    }

    /** Reverse of [findAtmosTwin]: finds the stereo edition for a stored Atmos track ID. */
    private fun findStereoTwin(active: TidalSession, trackId: String, info: TrackInfo): String? {
        stereoTwins[trackId]?.let { return it }
        if (!info.isAtmos) return null
        val source = info.twinSource(trackId) ?: return null
        return TrackMatcher.tidalAtmosTwinMap(searchTwins(active, source) ?: return null)
            .entries.firstOrNull { (_, atmosId) -> atmosId == trackId }?.key
    }

    /** Title + primary artist catalogue search for twin pairing; learns every pair it sees. */
    private fun searchTwins(active: TidalSession, source: TrackCandidate): List<TrackCandidate>? {
        val primaryArtist = source.artist.orEmpty().substringBefore(",").trim()
        val query = listOf(source.title.trim(), primaryArtist).filter { it.isNotEmpty() }.joinToString(" ")
        if (query.isBlank()) return null
        val results = try {
            searchTracksRaw(active, query)
        } catch (_: ServiceException) {
            return null
        }
        for ((stereoId, twinId) in TrackMatcher.tidalAtmosTwinMap(results)) rememberTwin(stereoId, twinId)
        return results
    }

    private fun one(active: TidalSession, trackId: String, step: String): Attempt {
        val url = "https://api.tidal.com/v1/tracks/$trackId/playbackinfopostpaywall" +
            "?audioquality=$step&playbackmode=STREAM&assetpresentation=FULL" +
            "&countryCode=${UrlCodec.percentEncode(active.country)}"
        val response = get(url, active.tokenFor(step))
        if (response.status !in 200..299) {
            return Attempt(null, response.status, "HTTP ${response.status}")
        }
        val body = parseJsonObject(response.bodyText())
            ?: return Attempt(null, response.status, "bad json")
        val encoded = body.text("manifest")?.takeIf { it.isNotBlank() }
            ?: return Attempt(null, response.status, "missing manifest")
        val manifest = try {
            String(TidalAuth.decodeBase64(encoded), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return Attempt(null, response.status, "bad manifest")
        }
        val mime = body.text("manifestMimeType").orEmpty()
        if (mime.contains("dash", ignoreCase = true) || manifest.trimStart().startsWith("<")) {
            val found = parseDashFound(manifest, url, body.text("audioQuality")) ?: return Attempt(
                null,
                response.status,
                lastRefusal.ifBlank { "unsupported dash manifest" },
            )
            return Attempt(found, response.status)
        }
        val parsed = parseJsonObject(manifest)
            ?: return Attempt(null, response.status, "bad manifest")
        val first = parsed.array("urls")?.firstOrNull()
        val streamUrl = when (first) {
            is JsonObject -> first.text("u")
            is kotlinx.serialization.json.JsonPrimitive -> first.content
            else -> null
        }?.trim()?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?: return Attempt(null, response.status, "missing url")
        val codecs = parsed.text("codecs").orEmpty()
        val granted = body.text("audioQuality")
        val found = if (codecs.contains("flac", ignoreCase = true)) {
            val rate = (parsed.long("sampleRate") ?: body.long("sampleRate"))
                ?.takeIf { it in 8000..384000 }?.toInt()
            val depth = (parsed.long("bitDepth") ?: body.long("bitDepth"))
                ?.takeIf { it in 8..32 }?.toInt()
            val hiRes = isHiResPcm(rate, depth)
            val cdDefault = !hiRes && !granted.equals("HI_RES_LOSSLESS", ignoreCase = true)
            TidalFound(
                url = streamUrl,
                xml = null,
                format = "flac",
                codec = "flac",
                container = "flac",
                manifest = "none",
                label = flacLabel(rate ?: if (cdDefault) 44100 else null, depth),
                sampleRate = rate ?: if (cdDefault) 44100 else null,
                bitDepth = depth ?: if (cdDefault) 16 else null,
                bitrate = null,
                contentType = "audio/flac",
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
                atmos = false,
                audioQuality = flacQuality(rate, depth),
            )
        } else {
            when (granted) {
                "HIGH" -> TidalFound(streamUrl, null, "aac", "aac", "mp4", "none", "AAC 320", 44100, null, 320000, "audio/mp4", audioMode = "STEREO", audioModes = listOf("STEREO"), atmos = false, audioQuality = granted)
                "LOW" -> TidalFound(streamUrl, null, "aac", "aac", "mp4", "none", "AAC 96", 44100, null, 96000, "audio/mp4", audioMode = "STEREO", audioModes = listOf("STEREO"), atmos = false, audioQuality = granted)
                else -> TidalFound(streamUrl, null, "aac", "aac", "mp4", "none", "AAC", 44100, null, null, "audio/mp4", audioMode = "STEREO", audioModes = listOf("STEREO"), atmos = false, audioQuality = granted)
            }
        }
        return Attempt(found, response.status)
    }

    /** Codec-aware DASH answer for the standard playback endpoint. */
    private fun parseDashFound(manifest: String, baseUrl: String?, granted: String?): TidalFound? {
        val analysis = TidalDash.analyze(manifest)
        if (analysis == null) {
            lastRefusal = "bad manifest"
            return null
        }
        if (analysis.protected) {
            lastRefusal = "DRM-protected manifest"
            return null
        }
        val rep = TidalDash.best(analysis)
        if (rep == null) {
            lastRefusal = "no audio representation"
            return null
        }
        val xml = TidalDash.prepare(manifest, baseUrl).toByteArray(Charsets.UTF_8)
        // Older Hi-Res manifests omit `codecs`/`mimeType` on the representation: a lossless
        // grant or a rate above 48 kHz is FLAC, an AAC-tier grant is AAC.
        val kind = if (rep.codecKind != TidalDash.CodecKind.UNKNOWN) {
            rep.codecKind
        } else {
            val upper = granted?.uppercase()
            if (upper == "HIGH" || upper == "LOW") TidalDash.CodecKind.AAC
            else if (upper == null || upper.contains("LOSSLESS") || upper.contains("HI_RES") ||
                (rep.sampleRate ?: 0) > 48000
            ) TidalDash.CodecKind.FLAC
            else TidalDash.CodecKind.AAC
        }
        return when (kind) {
            TidalDash.CodecKind.FLAC -> {
                val rate = rep.sampleRate
                val depth = rep.bitDepth ?: rate?.takeIf { it <= 48000 }?.let { 16 }
                TidalFound(
                    url = null,
                    xml = xml,
                    format = "dash",
                    codec = "flac",
                    container = "dash",
                    manifest = "dash",
                    label = flacLabel(rate, depth),
                    sampleRate = rate,
                    bitDepth = depth,
                    bitrate = rep.bandwidth?.toInt(),
                    contentType = "application/dash+xml",
                    baseUrl = baseUrl,
                    audioMode = "STEREO",
                    audioModes = listOf("STEREO"),
                    atmos = false,
                    audioQuality = flacQuality(rate, depth),
                    representationId = rep.id.takeIf { it.isNotEmpty() },
                )
            }
            TidalDash.CodecKind.EC3 -> TidalFound(
                url = null,
                xml = xml,
                format = "dash",
                codec = "eac3-joc",
                container = "mp4",
                manifest = "dash",
                label = "Dolby Atmos · E-AC-3 JOC",
                sampleRate = rep.sampleRate ?: 48000,
                bitDepth = rep.bitDepth,
                bitrate = rep.bandwidth?.toInt(),
                contentType = "application/dash+xml",
                baseUrl = baseUrl,
                audioMode = "DOLBY_ATMOS",
                audioModes = listOf("DOLBY_ATMOS"),
                atmos = true,
                audioQuality = "DOLBY_ATMOS",
                representationId = rep.id.takeIf { it.isNotEmpty() },
            )
            TidalDash.CodecKind.ALAC -> TidalFound(
                url = null,
                xml = xml,
                format = "dash",
                codec = "alac",
                container = "mp4",
                manifest = "dash",
                label = "ALAC",
                sampleRate = rep.sampleRate,
                bitDepth = rep.bitDepth,
                bitrate = rep.bandwidth?.toInt(),
                contentType = "application/dash+xml",
                baseUrl = baseUrl,
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
                atmos = false,
                audioQuality = granted,
                representationId = rep.id.takeIf { it.isNotEmpty() },
            )
            TidalDash.CodecKind.AAC -> TidalFound(
                url = null,
                xml = xml,
                format = "dash",
                codec = "aac",
                container = "mp4",
                manifest = "dash",
                label = "AAC",
                sampleRate = rep.sampleRate ?: 44100,
                bitDepth = null,
                bitrate = rep.bandwidth?.toInt(),
                contentType = "application/dash+xml",
                baseUrl = baseUrl,
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
                atmos = false,
                audioQuality = granted,
                representationId = rep.id.takeIf { it.isNotEmpty() },
            )
            else -> {
                lastRefusal = "unsupported codec"
                null
            }
        }
    }

    // ---- Tidal OpenAPI trackManifests (Atmos + Hi-Res fallback) ---------------

    private fun openApiManifest(active: TidalSession, trackId: String, formats: List<String>): OpenApiOutcome {
        val formatAttempts = if (formats.size > 1) listOf(formats, listOf(formats.last())) else listOf(formats)
        var last = OpenApiOutcome(reason = "unavailable")
        for (usage in listOf("DOWNLOAD", "PLAYBACK")) {
            for (attemptFormats in formatAttempts) {
                val result = openApiManifestOnce(active, trackId, attemptFormats, usage)
                if (result.attrs != null) {
                    if (result.attrs.preview) {
                        // A preview-only answer is never reported as the track; try the other usage.
                        last = OpenApiOutcome(status = result.status, reason = "preview", retryable = true)
                        break
                    }
                    return result
                }
                last = result
                if (result.unauthorized || result.permanent || result.rateLimited) return result
                if (!result.retryable) return result
            }
        }
        return last
    }

    private fun openApiManifestOnce(
        active: TidalSession,
        trackId: String,
        formats: List<String>,
        usage: String,
    ): OpenApiOutcome {
        val query = buildString {
            append("manifestType=MPEG_DASH&uriScheme=DATA&usage=").append(usage).append("&adaptive=false")
            for (format in formats) append("&formats=").append(UrlCodec.percentEncode(format))
        }
        val url = "https://openapi.tidal.com/v2/trackManifests/${UrlCodec.percentEncode(trackId)}?$query"
        val headers = mapOf(
            "Authorization" to "Bearer ${active.hiresToken}",
            "Accept" to "application/vnd.api+json",
        )
        var attempt = 0
        while (attempt < ASSET_NOT_READY_ATTEMPTS) {
            val response = try {
                http.get(url, headers)
            } catch (e: IOException) {
                return OpenApiOutcome(reason = "network error")
            }
            if (response.status == 401 && isAssetNotReady(response)) {
                attempt += 1
                if (attempt < ASSET_NOT_READY_ATTEMPTS) continue
                return OpenApiOutcome(status = 401, reason = "asset not ready")
            }
            if (response.status == 401) return OpenApiOutcome(status = 401, unauthorized = true, reason = "HTTP 401")
            if (response.status == 429) return OpenApiOutcome(status = 429, rateLimited = true, reason = "rate limited")
            if (response.status !in 200..299) {
                val codes = errorCodes(response.bodyText())
                val permanent = "CLIENT_NOT_ENTITLED" in codes || "4022" in codes
                val retryable = !permanent && (
                    "PREREQUISITE_MISSING" in codes ||
                        response.status == 403 || response.status == 404 || response.status == 405
                    )
                return OpenApiOutcome(
                    status = response.status,
                    reason = "HTTP ${response.status}",
                    permanent = permanent,
                    retryable = retryable,
                )
            }
            val body = parseJsonObject(response.bodyText())
                ?: return OpenApiOutcome(status = response.status, reason = "bad json")
            val attrs = body.obj("data")?.obj("attributes")
                ?: return OpenApiOutcome(status = response.status, reason = "missing attributes")
            val listed = attrs.stringList("formats").map { it.uppercase() }
            val preview = attrs.text("trackPresentation").equals("PREVIEW", ignoreCase = true)
            return OpenApiOutcome(
                attrs = OpenApiAttrs(listed, attrs.text("uri"), preview),
                status = response.status,
            )
        }
        return OpenApiOutcome(reason = "asset not ready")
    }

    private fun isAssetNotReady(response: HttpResult): Boolean {
        val body = parseJsonObject(response.bodyText()) ?: return false
        val sub = body.text("subStatus") ?: body.text("sub_status")
        if (sub == "4005") return true
        val message = body.text("userMessage").orEmpty().lowercase()
        return message.contains("not ready for playback") || message.contains("asset is not ready")
    }

    private fun errorCodes(text: String): Set<String> {
        val body = parseJsonObject(text) ?: return emptySet()
        val codes = LinkedHashSet<String>()
        body.array("errors")?.forEach { element ->
            (element as? JsonObject).text("code")?.takeIf { it.isNotBlank() }?.let { codes += it }
        }
        body.text("code")?.takeIf { it.isNotBlank() }?.let { codes += it }
        body.text("subStatus")?.takeIf { it.isNotBlank() }?.let { codes += it }
        body.text("sub_status")?.takeIf { it.isNotBlank() }?.let { codes += it }
        return codes
    }

    /** Decodes an OpenAPI `data:application/dash+xml;base64,<payload>` manifest safely. */
    private fun decodeDashManifest(uri: String?): String? {
        val raw = uri?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val comma = raw.indexOf(',')
        if (comma <= 0) return null
        val header = raw.substring(0, comma).lowercase()
        if (!header.startsWith("data:") || !header.contains(";base64")) return null
        val payload = raw.substring(comma + 1)
        if (payload.isEmpty() || payload.length > 4 * ((TidalDash.MAX_MANIFEST_BYTES + 2) / 3)) return null
        val bytes = try {
            Base64.getDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > TidalDash.MAX_MANIFEST_BYTES) return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: Exception) {
            null
        }
    }

    private fun buildAtmosFound(attrs: OpenApiAttrs): TidalFound? {
        if (attrs.formats.none { it.equals("EAC3_JOC", ignoreCase = true) }) {
            lastRefusal = "Atmos format not offered"
            return null
        }
        val xml = decodeDashManifest(attrs.uri) ?: run {
            lastRefusal = "Tydal manifest unreadable"
            return null
        }
        val analysis = TidalDash.analyze(xml) ?: run {
            lastRefusal = "Tydal manifest invalid"
            return null
        }
        if (analysis.protected) {
            lastRefusal = "DRM-protected manifest"
            return null
        }
        val rep = TidalDash.best(analysis, TidalDash.CodecKind.EC3) ?: run {
            lastRefusal = "Atmos audio representation missing"
            return null
        }
        val prepared = TidalDash.prepare(xml, null).toByteArray(Charsets.UTF_8)
        return TidalFound(
            url = null,
            xml = prepared,
            format = "dash",
            codec = "eac3-joc",
            container = "mp4",
            manifest = "dash",
            label = "Dolby Atmos · E-AC-3 JOC",
            sampleRate = rep.sampleRate ?: 48000,
            bitDepth = rep.bitDepth,
            bitrate = rep.bandwidth?.toInt(),
            contentType = "application/dash+xml",
            baseUrl = null,
            audioMode = "DOLBY_ATMOS",
            audioModes = listOf("DOLBY_ATMOS"),
            atmos = true,
            audioQuality = "DOLBY_ATMOS",
            representationId = rep.id.takeIf { it.isNotEmpty() },
        )
    }

    private fun buildOpenApiFlacFound(attrs: OpenApiAttrs): TidalFound? {
        val formats = attrs.formats.map { it.uppercase() }
        val hires = "FLAC_HIRES" in formats
        if (!hires && "FLAC" !in formats) {
            lastRefusal = "FLAC format not offered"
            return null
        }
        val xml = decodeDashManifest(attrs.uri) ?: run {
            lastRefusal = "Tydal manifest unreadable"
            return null
        }
        val analysis = TidalDash.analyze(xml) ?: run {
            lastRefusal = "Tydal manifest invalid"
            return null
        }
        if (analysis.protected) {
            lastRefusal = "DRM-protected manifest"
            return null
        }
        // Some FLAC manifests omit `codecs`/`mimeType`; the endpoint was asked for FLAC, so an
        // untagged representation is accepted like the standard playback parser does.
        val rep = TidalDash.best(analysis, TidalDash.CodecKind.FLAC)
            ?: TidalDash.best(analysis)?.takeIf { it.codecKind == TidalDash.CodecKind.UNKNOWN }
            ?: run {
                lastRefusal = "FLAC audio representation missing"
                return null
            }
        val rate = rep.sampleRate
        val depth = rep.bitDepth ?: rate?.takeIf { it <= 48000 }?.let { 16 }
        val prepared = TidalDash.prepare(xml, null).toByteArray(Charsets.UTF_8)
        return TidalFound(
            url = null,
            xml = prepared,
            format = "dash",
            codec = "flac",
            container = "dash",
            manifest = "dash",
            label = flacLabel(rate, depth),
            sampleRate = rate,
            bitDepth = depth,
            bitrate = rep.bandwidth?.toInt(),
            contentType = "application/dash+xml",
            baseUrl = null,
            audioMode = "STEREO",
            audioModes = listOf("STEREO"),
            atmos = false,
            audioQuality = flacQuality(rate, depth),
            representationId = rep.id.takeIf { it.isNotEmpty() },
        )
    }

    companion object {
        const val SEARCH_LIMIT: Int = 20
        private const val PROBE_RANGE = "bytes=0-65535"
        private const val PROBE_MAX_BYTES = 96L * 1024
        private const val PROBE_THREADS = 6
        private const val PROBE_TIMEOUT_SECONDS = 10L
        private const val MAX_INIT_BYTES = 16L * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 96L * 1024 * 1024
        private const val ASSET_NOT_READY_ATTEMPTS: Int = 2
        private const val NO_ATMOS_CACHE_LIMIT: Int = 512
        private const val TWIN_CACHE_LIMIT: Int = 4096
        private const val MANIFEST_CACHE_LIMIT = 128
        private val MANIFEST_TTL_NS = TimeUnit.SECONDS.toNanos(45)
        private const val TIDAL_IMAGE_BASE = "https://resources.tidal.com/images/"
        private const val ARTWORK_SIZE = "640x640"
        private val TIDAL_COVER_ID = Regex(
            "^[0-9a-fA-F]{8}[-_][0-9a-fA-F]{4}[-_][0-9a-fA-F]{4}[-_][0-9a-fA-F]{4}[-_][0-9a-fA-F]{12}$",
        )

        // Lossless is a floor, not a ceiling: "lossless" chips also start at hi-res so the
        // best stream Tidal has is the one played. Only the lossy chips (HIGH/LOW) stay lossy.
        private val RUNGS: Map<Quality, List<String>> = mapOf(
            Quality.HIRES to listOf("HI_RES_LOSSLESS", "LOSSLESS"),
            Quality.LOSSLESS to listOf("HI_RES_LOSSLESS", "LOSSLESS"),
            Quality.HIGH to listOf("HIGH", "LOW"),
            Quality.LOW to listOf("LOW"),
        )

        internal fun baseSteps(quality: Quality): List<String> =
            RUNGS[quality] ?: RUNGS.getValue(Quality.HIRES)

        private fun isHiResPcm(rate: Int?, depth: Int?): Boolean = (rate ?: 0) > 48000 || (depth ?: 0) > 16

        private fun flacQuality(rate: Int?, depth: Int?): String =
            if (isHiResPcm(rate, depth)) "HI_RES_LOSSLESS" else "LOSSLESS"

        private fun flacLabel(rate: Int?, depth: Int?): String = when {
            rate == 44100 && (depth == null || depth == 16) -> "CD · FLAC"
            rate == null -> depth?.let { "$it-bit · FLAC" } ?: "FLAC"
            rate % 1000 == 0 -> "${rate / 1000} kHz · FLAC"
            depth != null && depth > 16 -> "$depth-bit / ${rate / 1000.0} kHz · FLAC"
            else -> "${rate / 1000.0} kHz · FLAC"
        }

        /**
         * Filters the chip's ladder by the track's own `audioModes`/`audioQuality`:
         * `STEREO`/`DOLBY_ATMOS` can serve lossy, `LOSSLESS`/`HIRES_LOSSLESS` mean FLAC
         * exists. An empty or unknown set keeps the plain ladder so Tidal itself gets to answer.
         */
        internal fun planFor(quality: Quality, modes: Set<String>?): List<String> {
            val base = baseSteps(quality)
            if (modes.isNullOrEmpty()) return base
            val lossless = "LOSSLESS" in modes || "HIRES_LOSSLESS" in modes
            val hires = "HIRES_LOSSLESS" in modes
            val stereo = "STEREO" in modes || "DOLBY_ATMOS" in modes || lossless ||
                "HIGH" in modes || "LOW" in modes
            if (!stereo) return base
            val steps = if (quality == Quality.HIRES || quality == Quality.LOSSLESS) {
                when {
                    hires || (quality == Quality.HIRES && lossless) -> base
                    lossless -> listOf("LOSSLESS")
                    else -> listOf("HIGH", "LOW")
                }
            } else {
                base
            }
            return steps.filter { step ->
                when (step) {
                    "HI_RES_LOSSLESS" -> hires || (quality == Quality.HIRES && lossless)
                    "LOSSLESS" -> lossless
                    "HIGH", "LOW" -> stereo
                    else -> true
                }
            }
        }
    }
}
