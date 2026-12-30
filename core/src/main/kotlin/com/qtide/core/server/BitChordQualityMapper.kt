package com.qtide.app.bitchord

/**
 * Maps BitChord quality query parameters / headers into Qtide's internal
 * service quality tiers, with safe fallback to the user's Settings > Music preference.
 */
object BitChordQualityMapper {

    enum class NormalizedQuality(val key: String) {
        ATMOS("spatial_atmos"),
        RA360("spatial_ra360"),
        HIRES("hires"),
        LOSSLESS("lossless"),
        HIGH("high"),
        LOW("low")
    }

    /**
     * Parses a raw quality string sent by BitChord (e.g. via `?quality=...` or `X-BitChord-Quality` header).
     * Returns `null` if the parameter is absent or unrecognized so the caller falls back to Qtide settings.
     */
    fun parseFromBitChord(raw: String?): NormalizedQuality? {
        val value = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')
            ?: return null
        if (value.isEmpty() || value == "auto" || value == "default") return null

        return when {
            value in setOf("atmos", "dolby_atmos", "spatial_atmos", "spatial") -> NormalizedQuality.ATMOS
            value in setOf("ra360", "360", "spatial_ra360", "sony_360") -> NormalizedQuality.RA360
            value in setOf("max", "hires", "hi_res", "hi_res_lossless", "uhd", "master", "24bit", "flac_24") ->
                NormalizedQuality.HIRES
            value in setOf("lossless", "cd", "hd", "flac", "16bit", "flac_16", "alac") ->
                NormalizedQuality.LOSSLESS
            value in setOf("high", "sd", "aac_320", "mp3_320", "320", "normal") ->
                NormalizedQuality.HIGH
            value in setOf("low", "ld", "data_saver", "aac_128", "128", "96") ->
                NormalizedQuality.LOW
            else -> null
        }
    }

    /**
     * Resolves the effective quality: BitChord request override first, then Qtide Settings fallback.
     */
    fun resolve(bitChordQualityParam: String?, qtideSettingFallback: String): NormalizedQuality {
        return parseFromBitChord(bitChordQualityParam)
            ?: parseFromBitChord(qtideSettingFallback)
            ?: NormalizedQuality.LOSSLESS
    }

    fun toAmazonQuality(quality: NormalizedQuality): String = when (quality) {
        NormalizedQuality.ATMOS -> "SPATIAL_ATMOS"
        NormalizedQuality.RA360 -> "SPATIAL_RA360"
        NormalizedQuality.HIRES -> "UHD"
        NormalizedQuality.LOSSLESS -> "HD"
        NormalizedQuality.HIGH -> "SD"
        NormalizedQuality.LOW -> "LD"
    }

    fun toAppleQuality(quality: NormalizedQuality): String = when (quality) {
        NormalizedQuality.ATMOS,
        NormalizedQuality.RA360,
        NormalizedQuality.HIRES -> "hires"
        NormalizedQuality.LOSSLESS -> "lossless"
        NormalizedQuality.HIGH,
        NormalizedQuality.LOW -> "high"
    }

    fun toQobuzFormatId(quality: NormalizedQuality): Int = when (quality) {
        NormalizedQuality.ATMOS,
        NormalizedQuality.RA360,
        NormalizedQuality.HIRES -> 27
        NormalizedQuality.LOSSLESS -> 6
        NormalizedQuality.HIGH,
        NormalizedQuality.LOW -> 5
    }

    fun toTidalQuality(quality: NormalizedQuality): String = when (quality) {
        NormalizedQuality.ATMOS -> "DOLBY_ATMOS"
        NormalizedQuality.RA360 -> "SONY_360RA"
        NormalizedQuality.HIRES -> "HI_RES_LOSSLESS"
        NormalizedQuality.LOSSLESS -> "LOSSLESS"
        NormalizedQuality.HIGH -> "HIGH"
        NormalizedQuality.LOW -> "LOW"
    }

    /**
     * Produces a human-readable quality label reflecting the ACTUAL delivered stream (after fallback).
     */
    fun buildQualityLabel(
        actualCodec: String?,
        bitDepth: Int? = null,
        sampleRateHz: Int? = null
    ): String {
        val codec = actualCodec?.lowercase().orEmpty()
        return when {
            codec.startsWith("ac-4") || codec.startsWith("ac4") -> "Dolby Atmos · AC-4"
            codec.startsWith("ec-3") || codec.startsWith("eac3") -> "Dolby Atmos · E-AC-3 JOC"
            codec.startsWith("mha") || codec.startsWith("mhm") -> "360 Reality Audio"
            codec.contains("flac") || codec.contains("alac") -> {
                if (bitDepth != null && sampleRateHz != null) {
                    val khz = if (sampleRateHz % 1000 == 0) {
                        "${sampleRateHz / 1000} kHz"
                    } else {
                        String.format("%.1f kHz", sampleRateHz / 1000.0)
                    }
                    if (bitDepth >= 24 || sampleRateHz > 48000) {
                        "Hi-Res · $bitDepth-bit / $khz"
                    } else {
                        "CD FLAC · $bitDepth-bit / $khz"
                    }
                } else {
                    "Lossless FLAC"
                }
            }
            codec.contains("opus") -> "Opus"
            codec.contains("aac") || codec.contains("mp4a") -> "AAC"
            codec.contains("mp3") -> "MP3"
            else -> actualCodec ?: "Unknown"
        }
    }
}
