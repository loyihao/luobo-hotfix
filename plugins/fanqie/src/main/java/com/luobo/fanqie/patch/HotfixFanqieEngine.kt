package com.luobo.fanqie.patch

import com.luobo.fanqie.bridge.BaseFanqieNovelPlugin
import com.luobo.fanqie.bridge.FanqieBridgeBook
import com.luobo.fanqie.bridge.FanqieBridgeBookDetail
import com.luobo.fanqie.bridge.FanqieBridgeChapterContent
import com.luobo.fanqie.bridge.FanqieBridgeHomeSection
import com.luobo.fanqie.bridge.FanqieHotfixConfig
import com.luobo.hotfix.bridge.HotfixBridgeContract
import com.luobo.hotfix.bridge.HotfixHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Remote hot-loadable Fanqie Novel DEX plugin (`fanqie-v1`, ABI v3).
 */
class HotfixFanqieEngine : BaseFanqieNovelPlugin() {

    override val pluginId: String = "fanqie_remote_patch"
    override val pluginVersion: String = "1.0.2"
    override val handlesCatalog: Boolean = true
    override val handlesContent: Boolean = true

    companion object {
        private const val TAG = "FanqieEngineV1"
    }

    override fun onInitialized() {
        val cfg = host.getCurrentConfig()
        host.log(
            HotfixBridgeContract.LOG_INFO,
            TAG,
            "HotfixFanqieEngine v$pluginVersion (ABI=$bridgeApiVersion) ready: aid=${cfg.aid}, ver=${cfg.versionCode}, routes=${cfg.routePriority}"
        )
    }

    override fun ensureDeviceKeyReady(forceRefresh: Boolean): Boolean {
        val cfg = host.getCurrentConfig()
        return FanqiePatchDeviceRegistry.ensureReady(host, cfg, forceRefreshKey = forceRefresh) != null
    }

    override fun fetchHomepageSections(cancelToken: Any?): List<FanqieBridgeHomeSection> {
        if (host.isCancelled(cancelToken)) return emptyList()
        val cfg = host.getCurrentConfig()
        val session = FanqiePatchDeviceRegistry.ensureDeviceSessionOnly(host, cfg) ?: return emptyList()
        val collected = ArrayList<FanqieBridgeHomeSection>()
        val seenTitles = HashSet<String>()

        fun fetchTab(tabType: String, tabIndex: String) {
            val params = FanqiePatchProtocol.buildBaseQueryParams(
                cfg, session.deviceId, session.installId, session,
                extra = mapOf(
                    "tab_type" to tabType, "tab_index" to tabIndex, "last_tab_index" to tabIndex,
                    "offset" to "0", "client_template" to "0", "classic_tab_style" to "v3",
                    "lore_tab_style" to "v5", "user_is_login" to "0"
                )
            )
            val hosts = cfg.apiHosts.ifEmpty { FanqieHotfixConfig.DEFAULT_API_HOSTS }
            for (apiHost in hosts) {
                if (host.isCancelled(cancelToken)) return
                val url = "${apiHost.trimEnd('/')}${cfg.bookmallPath}"
                val signed = FanqiePatchProtocol.signGetOrPost(url, params, null, cfg, session.deviceId, host.nowMs())
                val resp = host.executeHttp(
                    HotfixHttpRequest(
                        method = "GET", url = signed.url, headers = signed.headers + ("Cookie" to session.cookie),
                        connectTimeoutMs = 4_500L, readTimeoutMs = 8_000L, callTimeoutMs = 9_000L
                    ),
                    cancelToken = cancelToken
                )
                if (!resp.isSuccessful) {
                    host.log(HotfixBridgeContract.LOG_WARN, TAG, "bookmall HTTP=${resp.code} host=$apiHost err=${resp.errorMessage}")
                    continue
                }
                val bodyStr = resp.bodyStringUtf8()
                val parsed = FanqiePatchProtocol.parseBookMallTabResponse(bodyStr)
                if (parsed.isNotEmpty()) {
                    parsed.forEach { if (seenTitles.add(it.title)) collected.add(it) }
                    return
                }
                host.log(HotfixBridgeContract.LOG_WARN, TAG, "bookmall empty sections host=$apiHost tab=$tabType body=${bodyStr.take(160)}")
            }
        }
        fetchTab("2", "0")
        if (collected.size < 3 && !host.isCancelled(cancelToken)) fetchTab("25", "1")
        return collected
    }

    override fun searchBooks(keyword: String, page: Int, cancelToken: Any?): List<FanqieBridgeBook> {
        val cleanKw = keyword.trim()
        if (cleanKw.isEmpty() || host.isCancelled(cancelToken)) return emptyList()
        val cfg = host.getCurrentConfig()
        val session = FanqiePatchDeviceRegistry.ensureDeviceSessionOnly(host, cfg) ?: return emptyList()
        val offset = ((page - 1).coerceAtLeast(0) * 10).toString()
        val params = FanqiePatchProtocol.buildBaseQueryParams(
            cfg, session.deviceId, session.installId, session,
            extra = mapOf(
                "query" to cleanKw, "offset" to offset, "passback" to offset, "count" to "10",
                "tab_type" to "3", "tab_name" to "store", "bookstore_tab" to "2", "search_source" to "1",
                "bookshelf_search_plan" to "4", "use_lynx" to "false", "use_correct" to "true", "user_is_login" to "0"
            )
        )
        for (apiHost in cfg.apiHosts.ifEmpty { FanqieHotfixConfig.DEFAULT_API_HOSTS }) {
            if (host.isCancelled(cancelToken)) return emptyList()
            val url = "${apiHost.trimEnd('/')}${cfg.searchPath}"
            val signed = FanqiePatchProtocol.signGetOrPost(url, params, null, cfg, session.deviceId, host.nowMs())
            val resp = host.executeHttp(
                HotfixHttpRequest(
                    method = "GET", url = signed.url, headers = signed.headers + ("Cookie" to session.cookie),
                    connectTimeoutMs = 4_500L, readTimeoutMs = 8_000L, callTimeoutMs = 9_000L
                ),
                cancelToken = cancelToken
            )
            if (!resp.isSuccessful) {
                host.log(HotfixBridgeContract.LOG_WARN, TAG, "search HTTP=${resp.code} host=$apiHost err=${resp.errorMessage}")
                continue
            }
            val bodyStr = resp.bodyStringUtf8()
            val parsed = FanqiePatchProtocol.parseSearchTabResponse(bodyStr)
            if (parsed.isNotEmpty()) return parsed
            host.log(HotfixBridgeContract.LOG_WARN, TAG, "search empty host=$apiHost body=${bodyStr.take(160)}")
        }
        return emptyList()
    }

    override fun fetchBookDetail(bookId: String, cancelToken: Any?): FanqieBridgeBookDetail? {
        val cleanBookId = bookId.trim()
        if (cleanBookId.isEmpty() || host.isCancelled(cancelToken)) return null
        val cfg = host.getCurrentConfig()
        val session = FanqiePatchDeviceRegistry.ensureDeviceSessionOnly(host, cfg) ?: return null
        val hosts = cfg.apiHosts.ifEmpty { FanqieHotfixConfig.DEFAULT_API_HOSTS }
        var detailBook: FanqieBridgeBook? = null

        val detailParams = FanqiePatchProtocol.buildBaseQueryParams(cfg, session.deviceId, session.installId, session, mapOf("book_id" to cleanBookId))
        for (apiHost in hosts) {
            if (host.isCancelled(cancelToken)) return null
            val url = "${apiHost.trimEnd('/')}${cfg.detailPath}"
            val signed = FanqiePatchProtocol.signGetOrPost(url, detailParams, null, cfg, session.deviceId, host.nowMs())
            val resp = host.executeHttp(
                HotfixHttpRequest(
                    method = "GET", url = signed.url, headers = signed.headers + ("Cookie" to session.cookie),
                    connectTimeoutMs = 4_500L, readTimeoutMs = 8_000L, callTimeoutMs = 9_000L
                ),
                cancelToken = cancelToken
            )
            if (!resp.isSuccessful) continue
            detailBook = FanqiePatchProtocol.parseDetailResponse(resp.bodyStringUtf8(), cleanBookId)
            if (detailBook != null) break
        }

        val dirParams = FanqiePatchProtocol.buildBaseQueryParams(cfg, session.deviceId, session.installId, session, mapOf("book_id" to cleanBookId))
        for (apiHost in hosts) {
            if (host.isCancelled(cancelToken)) return null
            val url = "${apiHost.trimEnd('/')}${cfg.directoryPath}"
            val signed = FanqiePatchProtocol.signGetOrPost(url, dirParams, null, cfg, session.deviceId, host.nowMs())
            val resp = host.executeHttp(
                HotfixHttpRequest(
                    method = "GET", url = signed.url, headers = signed.headers + ("Cookie" to session.cookie),
                    connectTimeoutMs = 5_000L, readTimeoutMs = 9_000L, callTimeoutMs = 10_000L
                ),
                cancelToken = cancelToken
            )
            if (!resp.isSuccessful) continue
            val parsed = FanqiePatchProtocol.parseDirectoryResponse(resp.bodyStringUtf8(), cleanBookId, detailBook)
            if (parsed != null) return parsed
        }
        return null
    }

    override fun fetchChapterContents(
        bookId: String,
        itemIds: List<String>,
        cancelToken: Any?
    ): Map<String, FanqieBridgeChapterContent> {
        val cleanIds = itemIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.isEmpty() || host.isCancelled(cancelToken)) return emptyMap()
        val cfg = host.getCurrentConfig()
        val out = LinkedHashMap<String, FanqieBridgeChapterContent>(cleanIds.size)
        val remaining = LinkedHashSet(cleanIds)

        for (route in cfg.routePriority.ifEmpty { FanqieHotfixConfig.DEFAULT_ROUTE_PRIORITY }) {
            if (remaining.isEmpty() || host.isCancelled(cancelToken)) break
            val got = when (route.lowercase()) {
                "batch_full" -> if (cfg.enableBatchFullRoute) fetchViaBatchFull(cfg, bookId, remaining.toList(), cancelToken) else emptyMap()
                "full" -> if (cfg.enableFullRoute) fetchViaSingleFull(cfg, remaining.toList(), cancelToken) else emptyMap()
                "dh" -> if (cfg.enableDhRoute) fetchViaDhFallback(cfg, remaining.toList(), cancelToken) else emptyMap()
                "cm" -> if (cfg.enableCmRoute) fetchViaCmFallback(cfg, bookId, remaining.toList(), cancelToken) else emptyMap()
                else -> emptyMap()
            }
            out.putAll(got)
            remaining.removeAll(got.keys)
        }
        return out
    }

    private enum class PrimaryAttemptOutcome { OK, KEY_INVALID, EMPTY_OR_BLOCKED }

    private fun fetchViaBatchFull(
        cfg: FanqieHotfixConfig,
        bookId: String,
        itemIds: List<String>,
        cancelToken: Any?
    ): Map<String, FanqieBridgeChapterContent> {
        val out = LinkedHashMap<String, FanqieBridgeChapterContent>(itemIds.size)
        val chunkSize = cfg.batchFullMaxSize.coerceIn(1, 30)
        val hosts = cfg.apiHosts.ifEmpty { FanqieHotfixConfig.DEFAULT_API_HOSTS }
        val cleanBookId = bookId.trim().ifBlank { "0" }

        for (chunk in itemIds.chunked(chunkSize)) {
            if (host.isCancelled(cancelToken)) break
            var creds = FanqiePatchDeviceRegistry.ensureReady(host, cfg) ?: break
            var rotatedDevice = false
            var refreshedKey = false

            loop@ for (attempt in 0 until 3) {
                if (host.isCancelled(cancelToken)) break
                var outcome = PrimaryAttemptOutcome.EMPTY_OR_BLOCKED
                for (apiHost in hosts) {
                    val params = FanqiePatchProtocol.buildBaseQueryParams(
                        cfg, creds.session.deviceId, creds.session.installId, creds.session,
                        extra = mapOf("book_id" to cleanBookId, "item_ids" to chunk.joinToString(","), "novel_text_type" to "1", "req_type" to "1")
                    )
                    val url = "${apiHost.trimEnd('/')}${cfg.batchFullPath}"
                    val signed = FanqiePatchProtocol.signGetOrPost(url, params, null, cfg, creds.session.deviceId, host.nowMs())
                    val resp = host.executeHttp(
                        HotfixHttpRequest(
                            method = "GET", url = signed.url, headers = signed.headers + ("Cookie" to creds.session.cookie),
                            connectTimeoutMs = 4_500L, readTimeoutMs = 8_000L, callTimeoutMs = 9_500L
                        ),
                        cancelToken = cancelToken
                    )
                    if (!resp.isSuccessful || resp.bodyBytes.isEmpty()) continue
                    val dataObj = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull()?.optJSONObject("data") ?: continue
                    if (dataObj.length() == 0) continue

                    var invalidCount = 0
                    var decodedHere = 0
                    for (id in chunk) {
                        val itemObj = dataObj.optJSONObject(id) ?: continue
                        val cipherB64 = itemObj.optString("content", "").trim()
                        if (cipherB64.isEmpty()) continue
                        if (cipherB64.equals("Invalid", ignoreCase = true)) {
                            invalidCount++
                            continue
                        }
                        val comp = itemObj.optInt("compress_status", 0)
                        val xhtml = runCatching { FanqiePatchCrypto.decryptPrimaryChapterContent(cipherB64, creds.v1Key, comp) }.getOrNull() ?: continue
                        val (parsedTitle, plain) = FanqiePatchCrypto.extractPlainTextFromXhtml(xhtml, itemObj.optString("title", "").trim())
                        if (plain.isNotEmpty()) {
                            out[id] = FanqieBridgeChapterContent(id, parsedTitle, plain, xhtml, "batch_full")
                            decodedHere++
                        }
                    }
                    if (decodedHere > 0) { outcome = PrimaryAttemptOutcome.OK; break }
                    if (invalidCount > 0) { outcome = PrimaryAttemptOutcome.KEY_INVALID; break }
                }
                when (outcome) {
                    PrimaryAttemptOutcome.OK -> break@loop
                    PrimaryAttemptOutcome.KEY_INVALID -> {
                        if (refreshedKey) break@loop
                        refreshedKey = true
                        FanqiePatchDeviceRegistry.invalidateContentKey(host)
                        creds = FanqiePatchDeviceRegistry.ensureReady(host, cfg, forceRefreshKey = true) ?: break@loop
                    }
                    PrimaryAttemptOutcome.EMPTY_OR_BLOCKED -> {
                        if (rotatedDevice) break@loop
                        rotatedDevice = true
                        creds = FanqiePatchDeviceRegistry.ensureReady(host, cfg, forceRotateDevice = true) ?: break@loop
                    }
                }
            }
        }
        return out
    }

    private fun fetchViaSingleFull(cfg: FanqieHotfixConfig, itemIds: List<String>, cancelToken: Any?): Map<String, FanqieBridgeChapterContent> {
        val out = LinkedHashMap<String, FanqieBridgeChapterContent>(itemIds.size)
        val hosts = cfg.apiHosts.ifEmpty { FanqieHotfixConfig.DEFAULT_API_HOSTS }
        var creds = FanqiePatchDeviceRegistry.ensureReady(host, cfg) ?: return emptyMap()
        var refreshedKey = false

        for (id in itemIds) {
            if (host.isCancelled(cancelToken)) break
            for (apiHost in hosts) {
                val params = FanqiePatchProtocol.buildBaseQueryParams(cfg, creds.session.deviceId, creds.session.installId, creds.session, mapOf("item_id" to id))
                val url = "${apiHost.trimEnd('/')}${cfg.fullPath}"
                val signed = FanqiePatchProtocol.signGetOrPost(url, params, null, cfg, creds.session.deviceId, host.nowMs())
                val resp = host.executeHttp(
                    HotfixHttpRequest(
                        method = "GET", url = signed.url, headers = signed.headers + ("Cookie" to creds.session.cookie),
                        connectTimeoutMs = 4_500L, readTimeoutMs = 8_000L, callTimeoutMs = 9_000L
                    ),
                    cancelToken = cancelToken
                )
                if (!resp.isSuccessful || resp.bodyBytes.isEmpty()) continue
                val dataObj = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull()?.optJSONObject("data") ?: continue
                val cipherB64 = dataObj.optString("content", "").trim()
                if (cipherB64.equals("Invalid", ignoreCase = true)) {
                    if (!refreshedKey) {
                        refreshedKey = true
                        FanqiePatchDeviceRegistry.invalidateContentKey(host)
                        creds = FanqiePatchDeviceRegistry.ensureReady(host, cfg, forceRefreshKey = true) ?: creds
                    }
                    continue
                }
                if (cipherB64.isEmpty()) continue
                val xhtml = runCatching {
                    FanqiePatchCrypto.decryptPrimaryChapterContent(cipherB64, creds.v1Key, dataObj.optInt("compress_status", 0))
                }.getOrNull() ?: continue
                val (parsedTitle, plain) = FanqiePatchCrypto.extractPlainTextFromXhtml(xhtml, dataObj.optString("title", "").trim())
                if (plain.isNotEmpty()) {
                    out[id] = FanqieBridgeChapterContent(id, parsedTitle, plain, xhtml, "full")
                    break
                }
            }
        }
        return out
    }

    private fun fetchViaDhFallback(cfg: FanqieHotfixConfig, itemIds: List<String>, cancelToken: Any?): Map<String, FanqieBridgeChapterContent> {
        val endpoints = cfg.dhEndpoints.ifEmpty { FanqieHotfixConfig.DEFAULT_DH_ENDPOINTS }
        val session = FanqiePatchDeviceRegistry.ensureDeviceSessionOnly(host, cfg) ?: return emptyMap()
        val out = LinkedHashMap<String, FanqieBridgeChapterContent>(itemIds.size)

        for (id in itemIds) {
            if (host.isCancelled(cancelToken)) break
            val dh = runCatching { FanqiePatchCrypto.Dh3071Handshake(cfg.dhPrimeDec, cfg.registerKeyStaticKeyBase64) }.getOrNull() ?: break
            val yHeader = dh.createClientHeaderY()
            for (endpoint in endpoints) {
                val query = linkedMapOf(
                    "aid" to cfg.dhAid, "app_name" to cfg.appName, "channel" to "0", "device_platform" to "android",
                    "device_type" to session.deviceType, "item_id" to id, "os_version" to "10",
                    "support_image" to "1", "version_code" to cfg.dhVersionCode
                )
                val signed = FanqiePatchProtocol.signGetOrPost(endpoint, query, null, cfg, session.deviceId, host.nowMs(), cfg.dhAid, cfg.dhUserAgent)
                val resp = host.executeHttp(
                    HotfixHttpRequest(
                        method = "GET", url = signed.url, headers = signed.headers + ("y" to yHeader),
                        connectTimeoutMs = 4_500L, readTimeoutMs = 8_500L, callTimeoutMs = 9_500L
                    ),
                    cancelToken = cancelToken
                )
                if (!resp.isSuccessful || resp.bodyBytes.isEmpty()) continue
                val serverY = resp.headers.entries.firstOrNull { it.key.equals("y", ignoreCase = true) }?.value.orEmpty().trim()
                val headerC = resp.headers.entries.firstOrNull { it.key.equals("c", ignoreCase = true) }?.value.orEmpty().trim()
                val dataObj = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull()?.optJSONObject("data")
                val cipherB64 = if (headerC.isNotEmpty() && headerC != "1") headerC else dataObj?.optString("content", "").orEmpty().trim()
                if (serverY.isEmpty() || cipherB64.isEmpty()) continue
                val xhtml = runCatching { dh.decryptContent(serverY, cipherB64) }.getOrNull() ?: continue
                val (parsedTitle, plain) = FanqiePatchCrypto.extractPlainTextFromXhtml(xhtml, dataObj?.optString("title", "").orEmpty().trim())
                if (plain.isNotEmpty()) {
                    out[id] = FanqieBridgeChapterContent(id, parsedTitle, plain, xhtml, "dh_3071")
                    break
                }
            }
        }
        return out
    }

    private fun fetchViaCmFallback(
        cfg: FanqieHotfixConfig,
        bookId: String,
        itemIds: List<String>,
        cancelToken: Any?
    ): Map<String, FanqieBridgeChapterContent> {
        val endpoints = cfg.cmEndpoints.ifEmpty { FanqieHotfixConfig.DEFAULT_CM_ENDPOINTS }
        val session = FanqiePatchDeviceRegistry.ensureDeviceSessionOnly(host, cfg) ?: return emptyMap()
        val cm = runCatching { FanqiePatchCrypto.Cm3072Handshake(cfg.cmPrimeHex, cfg.registerKeyStaticKeyBase64) }.getOrNull() ?: return emptyMap()
        val bodyBytes = JSONObject().apply {
            put("book_id", bookId.trim().ifBlank { "0" })
            put("item_ids", JSONArray(itemIds))
            put("key", cm.createClientHandshakeKey())
        }.toString().toByteArray(StandardCharsets.UTF_8)
        val query = linkedMapOf(
            "aid" to cfg.cmAid, "app_name" to cfg.appName, "channel" to "0", "device_id" to session.deviceId,
            "device_platform" to "android", "device_type" to "UGFFI55", "iid" to session.installId,
            "os_version" to "0", "version_code" to cfg.cmVersionCode, "version_name" to cfg.cmVersionName
        )
        val out = LinkedHashMap<String, FanqieBridgeChapterContent>(itemIds.size)
        for (endpoint in endpoints) {
            if (host.isCancelled(cancelToken)) break
            val signed = FanqiePatchProtocol.signGetOrPost(endpoint, query, bodyBytes, cfg, session.deviceId, host.nowMs(), cfg.cmAid)
            val resp = host.executeHttp(
                HotfixHttpRequest(
                    method = "POST", url = signed.url, headers = signed.headers + ("Cookie" to session.cookie),
                    body = bodyBytes, contentType = "application/json; charset=utf-8",
                    connectTimeoutMs = 4_500L, readTimeoutMs = 9_000L, callTimeoutMs = 10_000L
                ),
                cancelToken = cancelToken
            )
            if (!resp.isSuccessful || resp.bodyBytes.isEmpty()) continue
            val dataObj = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull()?.optJSONObject("data") ?: continue

            fun decodeCmItem(idHint: String, itemObj: JSONObject) {
                val id = itemObj.optString("item_id", "").trim().ifBlank { idHint }
                val serverKey = itemObj.optString("key", "").trim()
                val encContent = itemObj.optString("content", "").trim()
                if (id.isEmpty() || serverKey.isEmpty() || encContent.isEmpty()) return
                val xhtml = runCatching { cm.decryptChapterContent(serverKey, encContent, itemObj.optInt("compress_status", 0)) }.getOrNull() ?: return
                val (parsedTitle, plain) = FanqiePatchCrypto.extractPlainTextFromXhtml(xhtml, itemObj.optString("title", "").trim())
                if (plain.isNotEmpty()) out[id] = FanqieBridgeChapterContent(id, parsedTitle, plain, xhtml, "cm_3072")
            }

            val infosObj = dataObj.optJSONObject("item_infos")
            if (infosObj != null) {
                val keys = infosObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    infosObj.optJSONObject(k)?.let { decodeCmItem(k, it) }
                }
            } else {
                val infosArr = dataObj.optJSONArray("item_infos")
                if (infosArr != null) {
                    for (i in 0 until infosArr.length()) infosArr.optJSONObject(i)?.let { decodeCmItem("", it) }
                }
            }
            if (out.isNotEmpty()) break
        }
        return out
    }
}
