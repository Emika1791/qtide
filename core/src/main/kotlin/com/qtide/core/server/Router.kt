package com.qtide.app

/**
 * Router_full_template.kt (Full Drop-In Template)
 * ไฟล์ตัวอย่างฉบับเต็มสำหรับการรับ Request จาก BitChord บนพาท /bc/...
 * พร้อมผูก BitChordQualityMapper เข้ากับการเลือกคุณภาพของทุกบริการ
 *
 * วิธีใช้: เทียบกับ Router.kt ต้นฉบับของคุณ แล้วย้ายส่วน resolve quality และส่งต่อไปยัง backend
 * (คงระบบ Auth/Scope และ route เดิมทั้งหมดไว้)
 */
class BitChordRouter(
    private val getQtideMusicQualitySetting: () -> String,
    private val resolveStreamForService: (service: String, trackId: String, serviceQuality: String) -> StreamResult
) {
    data class HttpRequest(
        val path: String,
        val queryParams: Map<String, String> = emptyMap(),
        val headers: Map<String, String> = emptyMap()
    ) {
        fun queryParam(name: String): String? = queryParams[name]
        fun header(name: String): String? = headers.entries.firstOrNull {
            it.key.equals(name, ignoreCase = true)
        }?.value
    }

    data class StreamResult(
        val streamUrl: String,
        val codec: String?,
        val container: String?,
        val bitDepth: Int? = null,
        val sampleRateHz: Int? = null
    )

    fun handleBitChordRequest(request: HttpRequest): Map<String, Any?> {
        // ตัวอย่างพาท: /bc/{service}/track/{trackId} หรือ /bc/{service}/stream/{trackId}
        val segments = request.path.trim('/').split('/')
        val service = segments.getOrNull(1)?.lowercase() ?: "unknown"
        val trackId = segments.getOrNull(3) ?: segments.lastOrNull().orEmpty()

        // 1. รับค่า quality จาก BitChord (Query String หรือ Header)
        val requestedQualityParam = request.queryParam("quality")
            ?: request.header("X-BitChord-Quality")

        // 2. แปลงค่าคุณภาพ: ให้สิทธิ์ค่าจาก BitChord ก่อน หากไม่มี/ไม่รู้จักจะ fallback ไป Settings > Music
        val effectiveQuality = BitChordQualityMapper.resolve(
            bitChordQualityParam = requestedQualityParam,
            qtideSettingFallback = getQtideMusicQualitySetting()
        )

        // 3. แปลงเป็นรหัสคุณภาพเฉพาะของแต่ละบริการ
        val serviceQuality = when (service) {
            "amazon" -> BitChordQualityMapper.toAmazonQuality(effectiveQuality)
            "apple" -> BitChordQualityMapper.toAppleQuality(effectiveQuality)
            "tidal" -> BitChordQualityMapper.toTidalQuality(effectiveQuality)
            "qobuz" -> BitChordQualityMapper.toQobuzFormatId(effectiveQuality).toString()
            else -> effectiveQuality.key
        }

        // 4. เรียกบริการเพื่อดึงสตรีมจริง (หลัง fallback ตามสิทธิ์บัญชี/ความพร้อมของเพลง)
        val streamInfo = resolveStreamForService(service, trackId, serviceQuality)

        // 5. ประกอบ response / manifest โดยรายงานคุณภาพที่ได้รับจริง
        return ManifestBuilder.buildStreamResponse(
            streamUrl = streamInfo.streamUrl,
            requestedQuality = effectiveQuality.key,
            serviceQualitySent = serviceQuality,
            codec = streamInfo.codec,
            container = streamInfo.container,
            bitDepth = streamInfo.bitDepth,
            sampleRateHz = streamInfo.sampleRateHz
        )
    }
}
