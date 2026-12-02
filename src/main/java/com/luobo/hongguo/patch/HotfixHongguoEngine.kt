package com.luobo.hongguo.patch

import com.luobo.hongguo.bridge.BaseHongguoPlaybackPlugin
import com.luobo.hongguo.bridge.HongguoBridgeContract
import com.luobo.hongguo.bridge.HongguoBridgeVideoModel
import com.luobo.hongguo.bridge.HongguoHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Remote hot-loadable Hongguo playback plugin v2.
 *
 * Aligns with active upstream Medusa V5 (`field21=312`, `74532 / 7.4.5.32`,
 * clean anonymous `device_register` with `application/octet-stream;tt-data=a`)
 * and prioritizes `reading.snssdk.com/.../preload/v1` + `video_tab` + `multi_video_model/v1` + `video_model/v1`.
 */
class HotfixHongguoEngine : BaseHongguoPlaybackPlugin() {

    override val pluginId: String = "hongguo_remote_patch"
    override val pluginVersion: String = "2.0.0"
    override val handlesPlayback: Boolean = true
    override val handlesDeviceSession: Boolean = false

    companion object {
        private const val TAG = "EngineV2"
        private const val PRELOAD_URL =
            "https://reading.snssdk.com/novel/player/multi_video_model/preload/v1"
        private val VIDEO_TAB_URLS = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            "https://reading.snssdk.com/reading/bookapi/video_tab/multi_video_model/v1/"
        )
        private val PRIMARY_MODEL_URLS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/v1",
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1",
            "https://api5-normal-hl.fqnovel.com/novel/player/multi_video_model/v1",
            "https://api5-normal-lf.fqnovel.com/novel/player/multi_video_model/v1"
        )
        private val VIDEO_MODEL_URLS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_model/v1/",
            "https://api5-normal-sinfonlinec.fqnovel.com/novel/player/video_model/v1/"
        )
        private const val UA_PRELOAD = "okhttp/4.12.0"
        private const val UA_TAB =
            "com.phoenix.read/74532 (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)"
        private const val UA_PLAYER =
            "com.phoenix.read/74532 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
    }

    override fun onInitialized() {
        host.log(
            HongguoBridgeContract.LOG_INFO,
            TAG,
            "HotfixHongguoEngine v$pluginVersion initialized (preload + video_tab + V5 field21=312)"
        )
    }

    override fun resolveVideoModels(
        primaryVid: String,
        upcomingVids: List<String>,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel> {
        if (primaryVid.isBlank() || host.isCancelled(cancelToken)) return emptyMap()
        val batchVids = buildList {
            add(primaryVid)
            for (u in upcomingVids) {
                if (u.isNotBlank() && u != primaryVid && u !in this) {
                    add(u)
                    if (size >= 4) break
                }
            }
        }

        var session = PatchDeviceRegistry.ensureSession(host, false) ?: return emptyMap()
        var resolved = resolveWithSession(session, primaryVid, batchVids, cancelToken)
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
        resolved = resolveWithSession(session, primaryVid, batchVids, cancelToken)
        return resolved
    }

    private fun resolveWithSession(
        session: PatchDeviceRegistry.DeviceSession,
        primaryVid: String,
        batchVids: List<String>,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel> {
        // 1. Primary: reading.snssdk.com preload/v1 (batch, level=4, dr_scene=preload)
        tryPreloadPost(session, batchVids, primaryVid, cancelToken)?.let {
            if (it.containsKey(primaryVid)) return it
        }
        if (host.isCancelled(cancelToken)) return emptyMap()

        // 2. Fallback 1: GET video_tab/multi_video_model/v1/
        for (tabUrl in VIDEO_TAB_URLS) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryVideoTabGet(tabUrl, session, primaryVid, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        // 3. Fallback 2: POST multi_video_model/v1 (without /player/ or dr_scene)
        for (modelUrl in PRIMARY_MODEL_URLS) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            tryPrimaryModelPost(modelUrl, session, batchVids, primaryVid, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }

        // 4. Fallback 3: POST video_model/v1/
        for (legacyUrl in VIDEO_MODEL_URLS) {
            if (host.isCancelled(cancelToken)) return emptyMap()
            trySingleVideoModelPost(legacyUrl, session, primaryVid, cancelToken)?.let {
                if (it.containsKey(primaryVid)) return it
            }
        }
        return emptyMap()
    }

    private fun tryPreloadPost(
        session: PatchDeviceRegistry.DeviceSession,
        batchVids: List<String>,
        primaryVid: String,
        cancelToken: Any?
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
        val query = buildCommonQuery(session)
        val signed = V5WireCodec.signV5(PRELOAD_URL, query, gzBody, host.nowMs(), field21 = 312)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", UA_PRELOAD)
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
        return parseResponse("preload/v1", resp, batchVids, primaryVid, cancelToken)
    }

    private fun tryVideoTabGet(
        endpoint: String,
        session: PatchDeviceRegistry.DeviceSession,
        primaryVid: String,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel>? {
        val query = buildCommonQuery(session).apply {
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
        val signed = V5WireCodec.signV5(endpoint, query, null, host.nowMs(), field21 = 312)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            remove("x-ss-stub")
            put("User-Agent", UA_TAB)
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
        return parseResponse("video_tab", resp, listOf(primaryVid), primaryVid, cancelToken)
    }

    private fun tryPrimaryModelPost(
        endpoint: String,
        session: PatchDeviceRegistry.DeviceSession,
        batchVids: List<String>,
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
        }
        val gzBody = gzipBytes(bodyJson.toString())
        val query = buildCommonQuery(session)
        val signed = V5WireCodec.signV5(endpoint, query, gzBody, host.nowMs(), field21 = 312)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", UA_PLAYER)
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
        return parseResponse("primary_v1", resp, batchVids, primaryVid, cancelToken)
    }

    private fun trySingleVideoModelPost(
        endpoint: String,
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
        val query = buildCommonQuery(session)
        val signed = V5WireCodec.signV5(endpoint, query, gzBody, host.nowMs(), field21 = 312)
        val headers = LinkedHashMap<String, String>(signed.headers).apply {
            put("User-Agent", UA_PLAYER)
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
        return parseResponse("video_model", resp, listOf(primaryVid), primaryVid, cancelToken)
    }

    private fun parseResponse(
        routeTag: String,
        resp: com.luobo.hongguo.bridge.HongguoHttpResponse,
        batchVids: List<String>,
        primaryVid: String,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel>? {
        if (!resp.isSuccessful || resp.bodyBytes.isEmpty()) {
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
        val parsed = PatchMediaParser.parseBatchData(data, batchVids, primaryVid, host, cancelToken)
        if (parsed.containsKey(primaryVid)) {
            host.log(
                HongguoBridgeContract.LOG_INFO,
                TAG,
                "✅ [$routeTag] 成功解析 vid=$primaryVid (批量=${parsed.size}, 档位=${parsed[primaryVid]?.candidates?.size ?: 0})"
            )
        }
        return parsed
    }

    private fun buildCommonQuery(session: PatchDeviceRegistry.DeviceSession): LinkedHashMap<String, String> {
        val cfg = host.getCurrentConfig()
        val verCode = cfg.officialVersionCode.ifBlank { "74532" }
        val verName = cfg.officialVersionName.ifBlank { "7.4.5.32" }
        val channel = cfg.officialChannel.ifBlank { "update_64" }
        return linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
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
