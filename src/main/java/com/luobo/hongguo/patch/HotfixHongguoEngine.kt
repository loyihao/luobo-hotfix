package com.luobo.hongguo.patch

import com.luobo.hongguo.bridge.BaseHongguoPlaybackPlugin
import com.luobo.hongguo.bridge.HongguoBridgeContract
import com.luobo.hongguo.bridge.HongguoBridgeVideoModel
import com.luobo.hongguo.bridge.HongguoHotfixConfig
import com.luobo.hongguo.bridge.HongguoHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Remote hot-loadable Hongguo playback plugin v3.
 *
 * Improvements over v2:
 * - Fully driven by [HongguoHotfixConfig] and `customFlags` (`v5PreloadEndpoints`, `v5Field21`, UAs)
 * - Implements [onConfigUpdated] and respects `enableV5Routes`
 * - Cooldown (60s after 2 consecutive empty/rejected responses) on throttled `preload/v1`
 * - 12h session freshness TTL in [PatchDeviceRegistry] + TOS hex expiry in [PatchMediaParser]
 * - Uses R8-safe collections (`ArrayList`) with zero experimental stdlib helpers
 */
class HotfixHongguoEngine : BaseHongguoPlaybackPlugin() {

    override val pluginId: String = "hongguo_remote_patch"
    override val pluginVersion: String = "2.1.0"
    override val handlesPlayback: Boolean = true
    override val handlesDeviceSession: Boolean = false

    @Volatile
    private var preloadEmptyStreak: Int = 0

    @Volatile
    private var preloadCooldownUntilMs: Long = 0L

    companion object {
        private const val TAG = "EngineV3"
        private const val PRELOAD_EMPTY_COOLDOWN_MS = 60_000L
        private val DEFAULT_PRELOAD_URLS = listOf(
            "https://reading.snssdk.com/novel/player/multi_video_model/preload/v1"
        )
        private val DEFAULT_VIDEO_TAB_URLS = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            "https://reading.snssdk.com/reading/bookapi/video_tab/multi_video_model/v1/"
        )
        private val DEFAULT_PRIMARY_MODEL_URLS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/v1",
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1",
            "https://api5-normal-hl.fqnovel.com/novel/player/multi_video_model/v1",
            "https://api5-normal-lf.fqnovel.com/novel/player/multi_video_model/v1"
        )
        private val DEFAULT_VIDEO_MODEL_URLS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_model/v1/",
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_model/v1/"
        )
        private const val UA_PRELOAD = "okhttp/4.12.0"
    }

    override fun onInitialized() {
        val cfg = host.getCurrentConfig()
        host.log(
            HongguoBridgeContract.LOG_INFO,
            TAG,
            "HotfixHongguoEngine v$pluginVersion initialized (ver=${cfg.officialVersionCode}, branch=${cfg.v5BranchTarget}, field21=${resolveField21(cfg)})"
        )
    }

    override fun onConfigUpdated(config: HongguoHotfixConfig) {
        super.onConfigUpdated(config)
        preloadEmptyStreak = 0
        preloadCooldownUntilMs = 0L
        host.log(
            HongguoBridgeContract.LOG_INFO,
            TAG,
            "Config refreshed: ver=${config.officialVersionCode}, branch=${config.v5BranchTarget}, field21=${resolveField21(config)}"
        )
    }

    override fun resolveVideoModels(
        primaryVid: String,
        upcomingVids: List<String>,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel> {
        if (primaryVid.isBlank() || host.isCancelled(cancelToken)) return emptyMap()
        val cfg = host.getCurrentConfig()
        if (!cfg.enableV5Routes) {
            host.log(HongguoBridgeContract.LOG_WARN, TAG, "enableV5Routes=false, delegating to host")
            return emptyMap()
        }

        val batchVids = ArrayList<String>(4).apply {
            add(primaryVid)
            for (u in upcomingVids) {
                val trimmed = u.trim()
                if (trimmed.isNotEmpty() && trimmed != primaryVid && !contains(trimmed)) {
                    add(trimmed)
                    if (size >= 4) break
                }
            }
        }

        var session = PatchDeviceRegistry.ensureSession(host, false) ?: return emptyMap()
        var resolved = resolveWithSession(cfg, session, primaryVid, batchVids, cancelToken)
        if (resolved.isNotEmpty() || host.isCancelled(cancelToken)) {
            return resolved
        }

        host.log(
            HongguoBridgeContract.LOG_WARN,
            TAG,
            "⚠️ 首轮解析为空，轮换热更新播放设备身份重试 vid=$primaryVid"
        )
        val rotated = PatchDeviceRegistry.rotateOnce(host) ?: return emptyMap()
        session = rotated
        resolved = resolveWithSession(cfg, session, primaryVid, batchVids, cancelToken)
        return resolved
    }

    private fun resolveWithSession(
        cfg: HongguoHotfixConfig,
        session: PatchDeviceRegistry.DeviceSession,
        primaryVid: String,
        batchVids: List<String>,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel> {
        // 1. Primary: reading.snssdk.com preload/v1 (batch, level=4, dr_scene=preload) with 60s empty cooldown
        if (host.nowMs() >= preloadCooldownUntilMs) {
            val preloadUrls = parseEndpointFlag(cfg.customFlags["v5PreloadEndpoints"])
                .ifEmpty { DEFAULT_PRELOAD_URLS }
            for (preloadUrl in preloadUrls) {
                if (host.isCancelled(cancelToken)) return emptyMap()
                var wasEmpty = false
                val hit = tryPreloadPost(preloadUrl, cfg, session, batchVids, primaryVid, cancelToken) {
                    wasEmpty = true
                }
                if (hit != null && hit.containsKey(primaryVid)) {
                    preloadEmptyStreak = 0
                    preloadCooldownUntilMs = 0L
                    return hit
                }
                if (wasEmpty && !host.isCancelled(cancelToken)) {
                    val streak = ++preloadEmptyStreak
                    if (streak >= 2) {
                        preloadCooldownUntilMs = host.nowMs() + PRELOAD_EMPTY_COOLDOWN_MS
                    }
                }
            }
        }
        if (host.isCancelled(cancelToken)) return emptyMap()

        // 2. Fallback 1: GET video_tab/multi_video_model/v1/
        val tabUrls = if (cfg.v5VideoTabEndpoints.isNotEmpty()) cfg.v5VideoTabEndpoints else DEFAULT_VIDEO_TAB_URLS
        for (tabUrl in tabUrls) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryVideoTabGet(tabUrl, cfg, session, primaryVid, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        // 3. Fallback 2: POST multi_video_model/v1 (without /player/ or dr_scene)
        val primaryUrls = (if (cfg.playbackApiBases.isNotEmpty()) cfg.playbackApiBases else DEFAULT_PRIMARY_MODEL_URLS)
            .map { it.substringBefore('?').trimEnd('/') }
            .filter { it.isNotEmpty() }
            .distinct()
        for (modelUrl in primaryUrls) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryBatchModelPost("primary_v1", modelUrl, cfg, session, batchVids, primaryVid, 1, null, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        // 4. Fallback 3: POST multi_video_model/player/v1 (if configured)
        for (playerUrl in cfg.v5PlayerEndpoints) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryBatchModelPost("player_v1", playerUrl, cfg, session, batchVids, primaryVid, 3, "player", cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        // 5. Fallback 4: POST video_model/v1/
        val singleUrls = if (cfg.officialPlaybackApiBases.isNotEmpty()) cfg.officialPlaybackApiBases else DEFAULT_VIDEO_MODEL_URLS
        for (legacyUrl in singleUrls) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            trySingleVideoModelPost(legacyUrl, cfg, session, primaryVid, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }
        return emptyMap()
    }

    private fun tryPreloadPost(
        endpoint: String,
        cfg: HongguoHotfixConfig,
        session: PatchDeviceRegistry.DeviceSession,
        batchVids: List<String>,
        primaryVid: String,
        cancelToken: Any?,
        onEmptyResponse: () -> Unit
    ): Map<String, HongguoBridgeVideoModel>? {
        val bodyJson = JSONObject().apply {
            put(
                "biz_param",
                JSONObject().apply {
                    put("detail_page_version", 0)
                    put("device_level", 4)
                    put("disable_digg_stat", false)
                    put("disable_video_relate_book", false)
                    put("need_all_video_definition", true)
                    put("need_mp4_align", false)
                    put("use_os_player", false)
                    put("use_server_dns", false)
                    put("video_platform", 1024)
                }
            )
            put(
                "mixed_video_id_map",
                JSONObject().apply {
                    put("1004", JSONArray(batchVids))
                }
            )
            put("dr_scene", "preload")
        }
        val gzBody = gzipBytes(bodyJson.toString())
        val query = buildCommonQuery(session, cfg)
        val signed = signWithConfig(endpoint, query, gzBody, cfg)
        val preloadUa = cfg.customFlags["v5PreloadUserAgent"]?.ifBlank { null } ?: UA_PRELOAD
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", preloadUa)
            put("Accept", "application/json")
            put("Content-Encoding", "gzip")
            put("Cookie", session.cookieHeader)
            put("x-tt-store-region", session.storeRegion)
            put("x-tt-store-region-src", session.storeRegionSrc)
        }
        val resp = host.executeHttp(
            HongguoHttpRequest(
                method = "POST",
                url = signed.url,
                headers = headers,
                body = gzBody,
                contentType = "application/json; charset=utf-8",
                connectTimeoutMs = 5_000L,
                readTimeoutMs = 6_000L,
                writeTimeoutMs = 5_000L,
                callTimeoutMs = 8_000L
            ),
            cancelToken
        )
        return parseResponse("preload/v1", resp, batchVids, primaryVid, resolvePlayerUa(cfg), cancelToken, onEmptyResponse)
    }

    private fun tryVideoTabGet(
        endpoint: String,
        cfg: HongguoHotfixConfig,
        session: PatchDeviceRegistry.DeviceSession,
        primaryVid: String,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel>? {
        val query = buildCommonQuery(session, cfg).apply {
            put("video_id", primaryVid)
            put("video_id_type", "0")
            put("device_level", "1")
            put("need_all_video_definition", "1")
            put("need_mp4_align", "0")
            put("use_os_player", "0")
            put("video_platform", "1024")
            put("source", "0")
            put("from_video_id", "")
        }
        val signed = signWithConfig(endpoint, query, null, cfg)
        val verCode = cfg.officialVersionCode.ifBlank { "74532" }
        val tabUa = cfg.customFlags["v5VideoTabUserAgent"]?.ifBlank { null }
            ?: "com.phoenix.read/$verCode (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)"
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            remove("x-ss-stub")
            put("User-Agent", tabUa)
            put("Accept", "application/json; charset=utf-8")
            put("Accept-Language", "zh-CN,zh;q=0.9")
            put("Cookie", session.cookieHeader)
            put("x-tt-store-region", session.storeRegion)
            put("x-tt-store-region-src", session.storeRegionSrc)
        }
        val resp = host.executeHttp(
            HongguoHttpRequest(
                method = "GET",
                url = signed.url,
                headers = headers,
                connectTimeoutMs = 5_000L,
                readTimeoutMs = 6_000L,
                callTimeoutMs = 8_000L
            ),
            cancelToken
        )
        return parseResponse("video_tab", resp, listOf(primaryVid), primaryVid, resolvePlayerUa(cfg), cancelToken)
    }

    private fun tryBatchModelPost(
        routeTag: String,
        endpoint: String,
        cfg: HongguoHotfixConfig,
        session: PatchDeviceRegistry.DeviceSession,
        batchVids: List<String>,
        primaryVid: String,
        deviceLevel: Int,
        drScene: String?,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel>? {
        val bodyJson = JSONObject().apply {
            put(
                "biz_param",
                JSONObject().apply {
                    put("detail_page_version", 0)
                    put("device_level", deviceLevel)
                    put("disable_digg_stat", false)
                    put("disable_video_relate_book", false)
                    put("need_all_video_definition", true)
                    put("need_mp4_align", false)
                    put("use_os_player", false)
                    put("use_server_dns", false)
                    put("video_platform", 1024)
                }
            )
            put(
                "mixed_video_id_map",
                JSONObject().apply {
                    put("1004", JSONArray(batchVids))
                }
            )
            if (!drScene.isNullOrBlank()) {
                put("dr_scene", drScene)
            }
        }
        val gzBody = gzipBytes(bodyJson.toString())
        val query = buildCommonQuery(session, cfg)
        val signed = signWithConfig(endpoint, query, gzBody, cfg)
        val playerUa = resolvePlayerUa(cfg)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", playerUa)
            put("Accept", "application/json")
            put("Content-Encoding", "gzip")
            put("Cookie", session.cookieHeader)
            put("x-tt-store-region", session.storeRegion)
            put("x-tt-store-region-src", session.storeRegionSrc)
        }
        val resp = host.executeHttp(
            HongguoHttpRequest(
                method = "POST",
                url = signed.url,
                headers = headers,
                body = gzBody,
                contentType = "application/json; charset=utf-8",
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 5_000L,
                writeTimeoutMs = 4_000L,
                callTimeoutMs = 6_000L
            ),
            cancelToken
        )
        return parseResponse(routeTag, resp, batchVids, primaryVid, playerUa, cancelToken)
    }

    private fun trySingleVideoModelPost(
        endpoint: String,
        cfg: HongguoHotfixConfig,
        session: PatchDeviceRegistry.DeviceSession,
        primaryVid: String,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel>? {
        val bodyJson = JSONObject().apply {
            put(
                "biz_param",
                JSONObject().apply {
                    put("detail_page_version", 0)
                    put("device_level", 1)
                    put("disable_digg_stat", false)
                    put("from_video_id", "")
                    put("need_all_video_definition", true)
                    put("need_mp4_align", false)
                    put("source", 9)
                    put("use_os_player", false)
                    put("use_server_dns", false)
                    put("video_platform", 3)
                }
            )
            put("content_type", 1004)
            put("video_id", primaryVid)
        }
        val gzBody = gzipBytes(bodyJson.toString())
        val query = buildCommonQuery(session, cfg)
        val signed = signWithConfig(endpoint, query, gzBody, cfg)
        val playerUa = resolvePlayerUa(cfg)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", playerUa)
            put("Accept", "application/json")
            put("Content-Encoding", "gzip")
            put("Cookie", session.cookieHeader)
            put("x-tt-store-region", session.storeRegion)
            put("x-tt-store-region-src", session.storeRegionSrc)
        }
        val resp = host.executeHttp(
            HongguoHttpRequest(
                method = "POST",
                url = signed.url,
                headers = headers,
                body = gzBody,
                contentType = "application/json; charset=utf-8",
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 5_000L,
                writeTimeoutMs = 4_000L,
                callTimeoutMs = 6_000L
            ),
            cancelToken
        )
        return parseResponse("video_model", resp, listOf(primaryVid), primaryVid, playerUa, cancelToken)
    }

    private fun signWithConfig(
        endpoint: String,
        query: Map<String, String>,
        body: ByteArray?,
        cfg: HongguoHotfixConfig
    ): V5WireCodec.SignedResult {
        return V5WireCodec.signV5(
            baseUrl = endpoint,
            values = query,
            bodyBytes = body,
            nowMs = host.nowMs(),
            field21 = resolveField21(cfg),
            license = cfg.v5License.ifBlank { "646637794" },
            envVersion = cfg.v5EnvelopeVersion.ifBlank { "v04.10.03-ml-android" },
            envBuild = cfg.v5EnvelopeBuild.ifBlank { "v04.10.03.04-bugfix" },
            branchTarget = cfg.v5BranchTarget.coerceIn(0, 15)
        )
    }

    private fun resolveField21(cfg: HongguoHotfixConfig): Int =
        cfg.customFlags["v5Field21"]?.toIntOrNull()?.takeIf { it > 0 } ?: 312

    private fun resolvePlayerUa(cfg: HongguoHotfixConfig): String {
        if (cfg.playbackUserAgent.isNotBlank()) return cfg.playbackUserAgent
        val verCode = cfg.officialVersionCode.ifBlank { "74532" }
        return "com.phoenix.read/$verCode (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
    }

    private fun parseEndpointFlag(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
    }

    private fun parseResponse(
        routeTag: String,
        resp: com.luobo.hongguo.bridge.HongguoHttpResponse,
        batchVids: List<String>,
        primaryVid: String,
        fallbackUserAgent: String,
        cancelToken: Any?,
        onEmptyResponse: (() -> Unit)? = null
    ): Map<String, HongguoBridgeVideoModel>? {
        if (!resp.isSuccessful || resp.bodyBytes.isEmpty()) {
            onEmptyResponse?.invoke()
            host.log(
                HongguoBridgeContract.LOG_WARN,
                TAG,
                "⚠️ $routeTag HTTP=${resp.code}, bytes=${resp.bodyBytes.size}, err=${resp.errorMessage ?: "empty"}"
            )
            return null
        }
        val root = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull() ?: return null
        val code = root.optInt("code", root.optInt("Code", 0))
        val baseStatus = root.optJSONObject("BaseResp")?.optInt("StatusCode", 0) ?: 0
        if (code != 0 || baseStatus != 0) {
            host.log(
                HongguoBridgeContract.LOG_WARN,
                TAG,
                "⚠️ $routeTag 业务拒签 code=$code baseStatus=$baseStatus msg=${root.optString("message")}"
            )
            return null
        }
        val data = root.optJSONObject("data") ?: return null
        val parsed = PatchMediaParser.parseBatchData(data, batchVids, primaryVid, host, cancelToken, fallbackUserAgent)
        if (parsed.containsKey(primaryVid)) {
            host.log(
                HongguoBridgeContract.LOG_INFO,
                TAG,
                "✅ [$routeTag] 成功解析 vid=$primaryVid (批量=${parsed.size}, 档位=${parsed[primaryVid]?.candidates?.size ?: 0})"
            )
        }
        return parsed
    }

    private fun buildCommonQuery(
        session: PatchDeviceRegistry.DeviceSession,
        cfg: HongguoHotfixConfig
    ): LinkedHashMap<String, String> {
        val aid = cfg.officialAid.ifBlank { "8662" }
        val appName = cfg.officialAppName.ifBlank { "novelread" }
        val verCode = cfg.officialVersionCode.ifBlank { "74532" }
        val verName = cfg.officialVersionName.ifBlank { "7.4.5.32" }
        val channel = cfg.officialChannel.ifBlank { "update_64" }
        return linkedMapOf(
            "aid" to aid,
            "app_name" to appName,
            "version_code" to verCode,
            "version_name" to verName,
            "update_version_code" to verCode,
            "manifest_version_code" to verCode,
            "os" to "android",
            "ssmix" to "a",
            "channel" to channel,
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to session.installId,
            "cdid" to session.cdid,
            "device_id" to session.deviceId
        )
    }

    private fun gzipBytes(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }
}
