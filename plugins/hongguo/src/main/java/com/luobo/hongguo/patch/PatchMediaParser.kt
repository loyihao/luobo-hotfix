package com.luobo.hongguo.patch

import android.util.Base64
import com.luobo.hongguo.bridge.HongguoBridgeStreamCandidate
import com.luobo.hongguo.bridge.HongguoBridgeVideoModel
import com.luobo.hongguo.bridge.HongguoHostBridge
import com.luobo.hongguo.bridge.HongguoHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Parses preload / video_tab / multi_video_model / video_model JSON payloads,
 * derives CENC AES keys from `spade_a`, decrypts `key_seed`-protected URLs,
 * and falls back via `fallback_api` when only incompatible codecs (e.g. bytevc2) appear.
 */
internal object PatchMediaParser {

    private val URL_CONSTANTS = V5WireCodec.hexToBytes(
        "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    )
    private val UNSUPPORTED_CODECS = setOf("bytevc2", "bvc2")
    private val EXPIRE_PARAM_REGEX = Regex("""[?&](?:x-expires|expires|url_expire|expire_time)=(\d{10,13})""", RegexOption.IGNORE_CASE)
    private val TOS_HEX_PATH_EXPIRY_REGEX = Regex("""/[0-9a-fA-F]{32}/([0-9a-fA-F]{8})(?=/|$)""")
    private const val DEFAULT_FALLBACK_UA =
        "com.phoenix.read/74532 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"

    fun parseBatchData(
        dataJson: JSONObject,
        requestedVids: List<String>,
        primaryVid: String,
        host: HongguoHostBridge,
        cancelToken: Any?,
        fallbackUserAgent: String = DEFAULT_FALLBACK_UA,
        cookieHeader: String = "",
        storeRegion: String = "cn-zj",
        storeRegionSrc: String = "did"
    ): Map<String, HongguoBridgeVideoModel> {
        val out = LinkedHashMap<String, HongguoBridgeVideoModel>()
        val entries = dataJson.optJSONObject("video_model_data")
            ?: dataJson.optJSONObject("1004")
            ?: dataJson.optJSONObject("video_model_map")
            ?: dataJson

        for (vid in requestedVids) {
            if (host.isCancelled(cancelToken)) return out
            val rawEntry = entries.optJSONObject(vid)
            val modelJson = when {
                rawEntry != null -> asJsonObj(rawEntry.opt("video_model")) ?: rawEntry
                vid == primaryVid -> asJsonObj(dataJson.opt("video_model")) ?: dataJson
                else -> null
            } ?: continue
            val expireHintSec = rawEntry?.optLong("expire_time", 0L) ?: 0L
            parseSingleModel(
                vid = vid,
                modelJson = modelJson,
                expireHintSec = expireHintSec,
                host = host,
                cancelToken = cancelToken,
                allowFallbackFollowup = (vid == primaryVid),
                fallbackUserAgent = fallbackUserAgent,
                cookieHeader = cookieHeader,
                storeRegion = storeRegion,
                storeRegionSrc = storeRegionSrc
            )?.let { parsed ->
                if (parsed.candidates.isNotEmpty()) {
                    out[vid] = parsed
                }
            }
        }
        return out
    }

    private fun parseSingleModel(
        vid: String,
        modelJson: JSONObject,
        expireHintSec: Long,
        host: HongguoHostBridge,
        cancelToken: Any?,
        allowFallbackFollowup: Boolean,
        fallbackUserAgent: String,
        cookieHeader: String,
        storeRegion: String,
        storeRegionSrc: String
    ): HongguoBridgeVideoModel? {
        val nowMs = host.nowMs()
        val durationSec = modelJson.optDouble("video_duration", 0.0)
        val urlExpireSec = modelJson.optLong("url_expire", expireHintSec)
        val modelExpiresAtMs = if (urlExpireSec > 1_000_000_000L) {
            urlExpireSec * 1000L
        } else {
            nowMs + 5 * 60_000L
        }

        val candidates = collectCandidates(modelJson, modelExpiresAtMs, nowMs).toMutableList()
        if (candidates.isEmpty() && allowFallbackFollowup) {
            val fallbackUrl = extractFallbackUrl(modelJson)
            if (fallbackUrl != null) {
                for (codecType in listOf("1", "3")) {
                    if (host.isCancelled(cancelToken)) break
                    val sep = if ('?' in fallbackUrl) '&' else '?'
                    val probeUrl = if ("codec_type=" in fallbackUrl) {
                        fallbackUrl.replace(Regex("codec_type=[^&]+"), "codec_type=$codecType")
                    } else {
                        "${fallbackUrl}${sep}codec_type=$codecType"
                    }
                    val headers = linkedMapOf(
                        "User-Agent" to fallbackUserAgent.ifBlank { DEFAULT_FALLBACK_UA },
                        "Accept" to "application/json",
                        "Accept-Language" to "zh-CN,zh;q=0.9",
                        "x-tt-store-region" to storeRegion,
                        "x-tt-store-region-src" to storeRegionSrc
                    ).apply {
                        if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
                    }
                    val resp = host.executeHttp(
                        HongguoHttpRequest(
                            method = "GET",
                            url = probeUrl,
                            headers = headers,
                            connectTimeoutMs = 4_000L,
                            readTimeoutMs = 5_000L,
                            callTimeoutMs = 6_000L
                        ),
                        cancelToken
                    )
                    if (!resp.isSuccessful) continue
                    val root = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull() ?: continue
                    val nestedModel = root.optJSONObject("video_info")?.optJSONObject("data")
                        ?: root.optJSONObject("data")
                        ?: continue
                    candidates.addAll(collectCandidates(nestedModel, modelExpiresAtMs, nowMs))
                    if (candidates.isNotEmpty()) break
                }
            }
        }
        if (candidates.isEmpty()) return null

        val deduped = candidates.distinctBy { it.url }
        val sorted = deduped.sortedWith(
            compareByDescending<HongguoBridgeStreamCandidate> { it.qualityRank }
                .thenByDescending { it.definitionRank }
                .thenBy { if (it.codec == "h264") 0 else 1 }
                .thenByDescending { it.bitrate }
        )
        return HongguoBridgeVideoModel(
            vid = vid,
            candidates = sorted,
            durationSec = durationSec,
            expiresAtMs = modelExpiresAtMs
        )
    }

    private fun collectCandidates(
        modelJson: JSONObject,
        modelExpiresAtMs: Long,
        nowMs: Long
    ): List<HongguoBridgeStreamCandidate> {
        val rawSeed = modelJson.optString("key_seed", "").trim()
        val seedBytes = if (rawSeed.isNotEmpty()) decodeBase64Safe(rawSeed) else null

        val items = ArrayList<Pair<String, JSONObject>>()
        when (val listObj = modelJson.opt("video_list")) {
            is JSONArray -> {
                for (i in 0 until listObj.length()) {
                    listObj.optJSONObject(i)?.let { items.add("" to it) }
                }
            }
            is JSONObject -> {
                val keys = listObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    listObj.optJSONObject(key)?.let { items.add(key to it) }
                }
            }
        }

        val out = ArrayList<HongguoBridgeStreamCandidate>()
        for ((keyName, row) in items) {
            val meta = row.optJSONObject("video_meta")
            val codec = row.optString("codec_type", "")
                .ifBlank { meta?.optString("codec_type", "").orEmpty() }
                .lowercase(Locale.ROOT)
                .trim()
            val gearDes = row.optString("gear_des_key", "").lowercase(Locale.ROOT)
            if (codec in UNSUPPORTED_CODECS || "bvc2" in gearDes || "bytevc2" in gearDes) {
                continue
            }

            val encInfo = row.optJSONObject("encrypt_info")
            val spadeA = encInfo?.optString("spade_a", "").orEmpty()
                .ifBlank { row.optString("spade_a", "") }
                .trim()
            val keyBytes = if (spadeA.isNotEmpty()) deriveKey(spadeA) else null
            val isEncrypted = encInfo != null && encInfo.optBoolean("encrypt", true)
            if (isEncrypted && spadeA.isNotEmpty() && keyBytes == null) continue

            val definition = row.optString("definition", "")
                .ifBlank { row.optString("quality_desc", "") }
                .ifBlank { meta?.optString("definition", "").orEmpty() }
                .ifBlank { meta?.optString("quality", "").orEmpty() }
                .ifBlank { keyName }
            val width = row.optInt("vwidth", meta?.optInt("vwidth", 0) ?: 0)
            val height = row.optInt("vheight", meta?.optInt("vheight", 0) ?: 0)
            val bitrate = row.optLong("bitrate", meta?.optLong("bitrate", 0L) ?: 0L)
            val defRank = computeDefinitionRank(definition)
            val qRank = computeQualityRank(definition, width, height)

            val rawUrls = listOf(
                row.optString("main_url", ""),
                row.optString("play_url", ""),
                row.optString("backup_url", ""),
                row.optString("backup_url_1", "")
            )
            for (rawUrl in rawUrls) {
                val resolved = resolveUrl(rawUrl, seedBytes) ?: continue
                val expMs = resolveUrlExpiry(resolved, modelExpiresAtMs, nowMs)
                out.add(
                    HongguoBridgeStreamCandidate(
                        url = resolved,
                        key = keyBytes,
                        definition = definition.ifBlank { "${qRank}p" },
                        qualityRank = qRank,
                        codec = codec,
                        expiresAtMs = expMs,
                        width = width,
                        height = height,
                        bitrate = bitrate,
                        definitionRank = defRank,
                        headers = emptyMap()
                    )
                )
            }
        }
        return out
    }

    private fun extractFallbackUrl(modelJson: JSONObject): String? {
        val raw = modelJson.opt("fallback_api") ?: return null
        val urlStr = when (raw) {
            is JSONArray -> raw.optString(0, "")
            is JSONObject -> raw.optString("fallback_api", "")
            else -> raw.toString()
        }.let(::unescapeUrl).trim()
        return urlStr.takeIf { it.startsWith("https://") }
    }

    private fun resolveUrl(rawInput: String, seedBytes: ByteArray?): String? {
        val cleaned = unescapeUrl(rawInput).trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("https://") || cleaned.startsWith("http://")) return cleaned
        if (seedBytes != null && seedBytes.isNotEmpty()) {
            decryptUrl(cleaned, seedBytes)?.let { dec ->
                val u = unescapeUrl(dec).trim()
                if (u.startsWith("https://") || u.startsWith("http://")) return u
            }
        }
        val b64Decoded = decodeBase64Safe(cleaned)?.let { String(it, Charsets.UTF_8) }?.let(::unescapeUrl)?.trim()
        return b64Decoded?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    private fun resolveUrlExpiry(url: String, fallbackMs: Long, nowMs: Long): Long {
        val rawParam = EXPIRE_PARAM_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val paramMs = normalizeEpochMs(rawParam)
        if (paramMs > 0L) return paramMs
        val hexSec = TOS_HEX_PATH_EXPIRY_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull(16)
        val hexMs = normalizeEpochMs(hexSec)
        if (hexMs > 0L) return hexMs
        return if (fallbackMs > nowMs) fallbackMs else nowMs + 5 * 60_000L
    }

    private fun normalizeEpochMs(rawEpoch: Long?): Long {
        if (rawEpoch == null || rawEpoch <= 0L) return 0L
        val ms = if (rawEpoch < 10_000_000_000L) rawEpoch * 1000L else rawEpoch
        val sec = ms / 1000L
        return if (sec in 1_577_836_800L..4_102_444_800L) ms else 0L
    }

    private fun unescapeUrl(raw: String): String = raw
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .replace("&amp;", "&")

    private fun asJsonObj(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }

    private fun computeDefinitionRank(def: String): Int {
        val lower = def.lowercase(Locale.ROOT)
        return when {
            "2160" in lower || "4k" in lower -> 2160
            "1440" in lower || "2k" in lower -> 1440
            "1080" in lower -> 1080
            "720" in lower -> 720
            "540" in lower -> 540
            "480" in lower -> 480
            "360" in lower -> 360
            else -> Regex("(\\d{3,4})").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        }
    }

    private fun computeQualityRank(def: String, width: Int, height: Int): Int {
        val defRank = computeDefinitionRank(def)
        if (defRank > 0) return defRank
        return when {
            width > 0 && height > 0 -> minOf(width, height)
            width > 0 -> width
            else -> height
        }
    }

    private fun decodeBase64Safe(value: String): ByteArray? = runCatching {
        val norm = value.replace('-', '+').replace('_', '/')
        val pad = norm.padEnd((norm.length + 3) / 4 * 4, '=')
        Base64.decode(pad, Base64.DEFAULT)
    }.getOrNull()

    fun deriveKey(spadeA: String): ByteArray? = runCatching {
        val raw = decodeBase64Safe(spadeA) ?: return null
        if (raw.size < 3) return null
        val x = (raw[0].toInt() and 0xff) xor (raw[1].toInt() and 0xff) xor (raw[2].toInt() and 0xff)
        val length = minOf(raw.size - x + 47, raw.size - 1)
        if (length < 33) return null
        val work = raw.copyOfRange(1, 1 + length)
        var a = 85
        var b = 246
        for (i in work.indices) {
            val old = work[i].toInt() and 0xff
            val prev = if ((i and 1) != 0) a else b
            if ((i and 1) != 0) a = old else b = old
            work[i] = (-21 - Integer.bitCount(i) + (prev xor old)).toByte()
        }
        val ascii = String(work, 1, 32, Charsets.US_ASCII)
        V5WireCodec.hexToBytes(ascii).takeIf { it.size == 16 }
    }.getOrNull()

    fun decryptUrl(value: String, seed: ByteArray): String? = runCatching {
        val raw = decodeBase64Safe(value) ?: return null
        if (raw.size < 20) return null
        if ((raw[0].toInt() and 0xff) != 0xa8 || (raw[2].toInt() and 0xff) != 1 || (raw[3].toInt() and 0xff) != 0) {
            return null
        }
        val h = V5WireCodec.sha512(V5WireCodec.sha512(seed) + URL_CONSTANTS)
        val cipherLen = ((raw.size - 4) / 16) * 16
        if (cipherLen <= 0) return null
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(h.copyOfRange(0, 16), "AES"),
            IvParameterSpec(h.copyOfRange(16, 32))
        )
        val bytes = cipher.doFinal(raw.copyOfRange(4, 4 + cipherLen))
        var end = bytes.size
        val pad = bytes.last().toInt() and 0xff
        if (pad in 1..16 && pad <= end) end -= pad
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        String(bytes, 0, end, Charsets.UTF_8)
    }.getOrNull()
}
