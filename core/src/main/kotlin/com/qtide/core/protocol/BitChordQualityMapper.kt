package com.qtide.core.protocol

import com.qtide.core.model.Quality
import com.qtide.core.model.Service

/**
 * Normalizes BitChord quality requests into Qtide's internal Quality / service tiers.
 *
 * Ceiling semantics:
 * - BitChord explicit `?quality=` / `X-BitChord-Quality` overrides Qtide settings.
 * - If absent or unrecognized, falls back to the service/settings default.
 * - Never upgrades above the requested ceiling (e.g., `lossless` stays <= LOSSLESS/HD/16-bit).
 */
object BitChordQualityMapper {

    enum class NormalizedQuality(val key: String) {
        ATMOS("spatial_atmos"),
        RA360("spatial_ra360"),
        HIRES("hires"),
        LOSSLESS("lossless"),
        HIGH("high"),
        LOW("low"),
    }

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

    fun resolve(
        bitChordQualityParam: String?,
        qtideSettingFallback: String?,
        serviceDefault: Quality = Quality.LOSSLESS,
    ): NormalizedQuality {
        return parseFromBitChord(bitChordQualityParam)
            ?: parseFromBitChord(qtideSettingFallback)
            ?: when (serviceDefault) {
                Quality.HIRES -> NormalizedQuality.HIRES
                Quality.LOSSLESS -> NormalizedQuality.LOSSLESS
                Quality.HIGH -> NormalizedQuality.HIGH
                Quality.LOW -> NormalizedQuality.LOW
            }
    }

    fun clampForService(service: Service, quality: NormalizedQuality): NormalizedQuality = when (service) {
        Service.DEEZER -> when (quality) {
            NormalizedQuality.ATMOS,
            NormalizedQuality.RA360,
            NormalizedQuality.HIRES,
            NormalizedQuality.LOSSLESS -> NormalizedQuality.LOSSLESS
            NormalizedQuality.HIGH -> NormalizedQuality.HIGH
            NormalizedQuality.LOW -> NormalizedQuality.LOW
        }
        Service.QOBUZ -> when (quality) {
            NormalizedQuality.ATMOS,
            NormalizedQuality.RA360,
            NormalizedQuality.HIRES -> NormalizedQuality.HIRES
            NormalizedQuality.LOSSLESS,
            NormalizedQuality.HIGH,
            NormalizedQuality.LOW -> NormalizedQuality.LOSSLESS
        }
        Service.TIDAL -> quality
        Service.APPLE -> quality
        Service.AMAZON -> when (quality) {
            NormalizedQuality.ATMOS -> NormalizedQuality.ATMOS
            NormalizedQuality.RA360 -> NormalizedQuality.RA360
            NormalizedQuality.HIRES,
            NormalizedQuality.LOSSLESS -> NormalizedQuality.LOSSLESS
            NormalizedQuality.HIGH -> NormalizedQuality.HIGH
            NormalizedQuality.LOW -> NormalizedQuality.LOW
        }
    }

    fun toAmazonQuality(quality: NormalizedQuality): String = when (quality) {
        NormalizedQuality.ATMOS -> "SPATIAL_ATMOS"
        NormalizedQuality.RA360 -> "SPATIAL_RA360"
        NormalizedQuality.HIRES,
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

    fun buildQualityLabel(
        actualCodec: String?,
        bitDepth: Int? = null,
        sampleRateHz: Int? = null,
    ): String {
        val codec = actualCodec?.lowercase().orEmpty()
        return when {
            codec.startsWith("ac-4") || codec.startsWith("ac4") -> "Dolby Atmos · AC-4"
            codec.startsWith("ec-3") || codec.startsWith("eac3") || codec == "eac3-joc" ->
                "Dolby Atmos · E-AC-3 JOC"
            codec.startsWith("mha") || codec.startsWith("mhm") -> "360 Reality Audio"
            codec.contains("flac") || codec.contains("alac") -> {
                if (bitDepth != null && sampleRateHz != null) {
                    val khz = if (sampleRateHz % 1000 == 0) {
                        "${sampleRateHz / 1000} kHz"
                    } else {
                        String.format(java.util.Locale.US, "%.1f kHz", sampleRateHz / 1000.0)
                    }
                    if (bitDepth >= 24 || sampleRateHz > 48000) {
                        "Hi-Res · $bitDepth-bit / $khz"
                    } else {
                        "Lossless · $bitDepth-bit / $khz"
                    }
                } else {
                    "Lossless"
                }
            }
            codec.contains("opus") -> "Opus"
            codec.contains("aac") || codec.contains("mp4a") -> "AAC"
            codec.contains("mp3") -> "MP3"
            else -> actualCodec ?: "Unknown"
        }
    }
}
