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
 * Pure ABI-v3 remote Hongguo playback plugin (`hongguo-v5`, `4.0.0`).
 *
 * - Consumes strongly-typed [HongguoHotfixConfig] directly (no customFlags workarounds)
 * - Preserves authentic per-device sanitized fingerprint from host HardwareProfile
 * - Honors `onConfigUpdated`, `enableV5Routes`, and `preload/v1` empty cooldown
 */
class HotfixHongguoEngine : BaseHongguoPlaybackPlugin() {

    override val pluginId: String = "hongguo_remote_patch"
    override val pluginVersion: String = "4.0.0"
    override val handlesPlayback: Boolean = true
    override val handlesDeviceSession: Boolean = false

    @Volatile
    private var preloadEmptyStreak: Int = 0

    @Volatile
    private var preloadCooldownUntilMs: Long = 0L

    companion object {
        private const val TAG = "EngineV5"
        private const val PRELOAD_EMPTY_COOLDOWN_MS = 60_000L
    }

    override fun onInitialized() {
        val cfg = host.getCurrentConfig()
        host.log(
            HongguoBridgeContract.LOG_INFO,
            TAG,
            "HotfixHongguoEngine v$pluginVersion (ABI=$bridgeApiVersion) ready: ver=${cfg.officialVersionCode}, branch=${cfg.v5BranchTarget}, field21=${cfg.v5Field21}"
        )
    }

    override fun onConfigUpdated(config: HongguoHotfixConfig) {
        super.onConfigUpdated(config)
        preloadEmptyStreak = 0
        preloadCooldownUntilMs = 0L
        host.log(
            HongguoBridgeContract.LOG_INFO,
            TAG,
            "Config refreshed: ver=${config.officialVersionCode}, branch=${config.v5BranchTarget}, field21=${config.v5Field21}"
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

        val session = PatchDeviceRegistry.ensureSession(host, false) ?: return emptyMap()
        val resolved = resolveWithSession(cfg, session, primaryVid, batchVids, cancelToken)
        if (resolved.isNotEmpty() || host.isCancelled(cancelToken)) {
            return resolved
        }

        host.log(
            HongguoBridgeContract.LOG_WARN,
            TAG,
            "⚠️ 首轮解析为空，轮换热更新播放设备身份重试 vid=$primaryVid"
        )
        val rotated = PatchDeviceRegistry.rotateOnce(host) ?: return emptyMap()
        return resolveWithSession(cfg, rotated, primaryVid, batchVids, cancelToken)
    }

    private fun resolveWithSession(
        cfg: HongguoHotfixConfig,
        session: PatchDeviceRegistry.DeviceSession,
        primaryVid: String,
        batchVids: List<String>,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel> {
        if (host.nowMs() >= preloadCooldownUntilMs) {
            val preloadUrls = cfg.v5PreloadEndpoints.ifEmpty { HongguoHotfixConfig.DEFAULT_V5_PRELOAD_ENDPOINTS }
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

        val tabUrls = cfg.v5VideoTabEndpoints.ifEmpty { HongguoHotfixConfig.DEFAULT_V5_VIDEO_TAB_ENDPOINTS }
        for (tabUrl in tabUrls) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryVideoTabGet(tabUrl, cfg, session, primaryVid, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        val primaryUrls = cfg.playbackApiBases
            .ifEmpty { HongguoHotfixConfig.DEFAULT_PLAYBACK_API_BASES }
            .map { it.substringBefore('?').trimEnd('/') }
            .filter { it.isNotEmpty() }
            .distinct()
        for (modelUrl in primaryUrls) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryBatchModelPost("primary_v1", modelUrl, cfg, session, batchVids, primaryVid, 1, null, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        for (playerUrl in cfg.v5PlayerEndpoints) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryBatchModelPost("player_v1", playerUrl, cfg, session, batchVids, primaryVid, 3, "player", cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        val singleUrls = cfg.officialPlaybackApiBases.ifEmpty { HongguoHotfixConfig.DEFAULT_OFFICIAL_PLAYBACK_API_BASES }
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
            put("mixed_video_id_map", JSONObject().put("1004", JSONArray(batchVids)))
            put("dr_scene", "preload")
        }
        val gzBody = gzipBytes(bodyJson.toString())
        val query = buildCommonQuery(session, cfg)
        val signed = signWithConfig(endpoint, query, gzBody, session, cfg)
        val preloadUa = cfg.v5PreloadUserAgent.ifBlank { HongguoHotfixConfig.DEFAULT_V5_PRELOAD_USER_AGENT }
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
        return parseResponse("preload/v1", resp, batchVids, primaryVid, session, cfg, cancelToken, onEmptyResponse)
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
        val signed = signWithConfig(endpoint, query, null, session, cfg)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            remove("x-ss-stub")
            put("User-Agent", resolveTabUa(session, cfg))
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
        return parseResponse("video_tab", resp, listOf(primaryVid), primaryVid, session, cfg, cancelToken)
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
            put("mixed_video_id_map", JSONObject().put("1004", JSONArray(batchVids)))
            if (!drScene.isNullOrBlank()) {
                put("dr_scene", drScene)
            }
        }
        val gzBody = gzipBytes(bodyJson.toString())
        val query = buildCommonQuery(session, cfg)
        val signed = signWithConfig(endpoint, query, gzBody, session, cfg)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", resolvePlayerUa(session, cfg))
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
        return parseResponse(routeTag, resp, batchVids, primaryVid, session, cfg, cancelToken)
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
        val signed = signWithConfig(endpoint, query, gzBody, session, cfg)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", resolvePlayerUa(session, cfg))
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
        return parseResponse("video_model", resp, listOf(primaryVid), primaryVid, session, cfg, cancelToken)
    }

    private fun signWithConfig(
        endpoint: String,
        query: Map<String, String>,
        body: ByteArray?,
        session: PatchDeviceRegistry.DeviceSession,
        cfg: HongguoHotfixConfig
    ): V5WireCodec.SignedResult {
        return V5WireCodec.signV5(
            baseUrl = endpoint,
            values = query,
            bodyBytes = body,
            nowMs = host.nowMs(),
            field21 = cfg.v5Field21.coerceAtLeast(1),
            license = cfg.v5License.ifBlank { HongguoHotfixConfig.DEFAULT_V5_LICENSE },
            envVersion = cfg.v5EnvelopeVersion.ifBlank { HongguoHotfixConfig.DEFAULT_V5_ENVELOPE_VERSION },
            envBuild = cfg.v5EnvelopeBuild.ifBlank { HongguoHotfixConfig.DEFAULT_V5_ENVELOPE_BUILD },
            branchTarget = cfg.v5BranchTarget.coerceIn(0, 15),
            deviceManufacturer = session.deviceManufacturer
        )
    }

    private fun resolvePlayerUa(session: PatchDeviceRegistry.DeviceSession, cfg: HongguoHotfixConfig): String {
        if (cfg.playbackUserAgent.isNotBlank() &&
            cfg.playbackUserAgent != HongguoHotfixConfig.DEFAULT_PLAYBACK_USER_AGENT
        ) {
            return cfg.playbackUserAgent
        }
        val verCode = cfg.officialVersionCode.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_VERSION_CODE }
        return "com.phoenix.read/$verCode (Linux; U; Android ${session.osVersion}; zh_CN; ${session.deviceType}; Build/${session.buildToken};tt-ok/3.12.13.20)"
    }

    private fun resolveTabUa(session: PatchDeviceRegistry.DeviceSession, cfg: HongguoHotfixConfig): String {
        if (cfg.v5VideoTabUserAgent.isNotBlank() &&
            cfg.v5VideoTabUserAgent != HongguoHotfixConfig.DEFAULT_V5_VIDEO_TAB_USER_AGENT
        ) {
            return cfg.v5VideoTabUserAgent
        }
        val verCode = cfg.officialVersionCode.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_VERSION_CODE }
        return "com.phoenix.read/$verCode (Linux; U; Android ${session.osVersion}; zh_CN; ${session.deviceType}; Build/${session.buildToken}; Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)"
    }

    private fun parseResponse(
        routeTag: String,
        resp: com.luobo.hongguo.bridge.HongguoHttpResponse,
        batchVids: List<String>,
        primaryVid: String,
        session: PatchDeviceRegistry.DeviceSession,
        cfg: HongguoHotfixConfig,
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
        val parsed = PatchMediaParser.parseBatchData(
            dataJson = data,
            requestedVids = batchVids,
            primaryVid = primaryVid,
            host = host,
            cancelToken = cancelToken,
            fallbackUserAgent = resolvePlayerUa(session, cfg),
            cookieHeader = session.cookieHeader,
            storeRegion = session.storeRegion,
            storeRegionSrc = session.storeRegionSrc
        )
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
        val aid = cfg.officialAid.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_AID }
        val appName = cfg.officialAppName.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_APP_NAME }
        val verCode = cfg.officialVersionCode.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_VERSION_CODE }
        val verName = cfg.officialVersionName.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_VERSION_NAME }
        val channel = cfg.officialChannel.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_CHANNEL }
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
            "device_type" to session.deviceType,
            "device_brand" to session.deviceBrand,
            "os_version" to session.osVersion,
            "os_api" to session.osApi.toString(),
            "resolution" to session.resolutionStar,
            "dpi" to session.dpi.toString(),
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to session.hostAbi,
            "dragon_device_type" to session.dragonDeviceType,
            "pv_player" to verCode,
            "compliance_status" to "0",
            "need_personal_recommend" to "1",
            "player_so_load" to "1",
            "is_android_pad_screen" to if (session.dragonDeviceType == "pad") "1" else "0",
            "rom_version" to "${session.buildToken}+release-keys",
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
