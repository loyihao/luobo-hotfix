package com.luobo.fanqie.patch

import com.luobo.fanqie.bridge.FanqieHostBridge
import com.luobo.fanqie.bridge.FanqieHotfixConfig
import com.luobo.hotfix.bridge.HotfixBridgeContract
import com.luobo.hotfix.bridge.HotfixHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.UUID

internal object FanqiePatchDeviceRegistry {

    private const val TAG = "FanqiePatchDev"
    private const val PREF_DEVICE_JSON = "fq_patch_device_v1"
    private const val PREF_KEY_JSON = "fq_patch_key_v1"
    private const val ROTATE_COOLDOWN_MS = 12_000L
    private val ALLOWED_COOKIES = setOf("install_id", "ttreq", "store-region", "store-region-src", "odin_tt")

    data class DeviceSession(
        val deviceId: String,
        val installId: String,
        val cookie: String,
        val cdid: String,
        val openudid: String,
        val deviceType: String,
        val deviceBrand: String,
        val osVersion: String,
        val osApi: Int,
        val registeredAtMs: Long
    )

    data class ReadyCredentials(
        val session: DeviceSession,
        val v1Key: ByteArray,
        val keyVersion: Long
    )

    private val lock = Any()
    @Volatile private var cachedSession: DeviceSession? = null
    @Volatile private var cachedKeyBytes: ByteArray? = null
    @Volatile private var cachedKeyVersion: Long = 0L
    @Volatile private var cachedKeyCreatedAtMs: Long = 0L
    @Volatile private var lastRotateAtMs: Long = 0L

    fun invalidateContentKey(host: FanqieHostBridge) {
        synchronized(lock) {
            cachedKeyBytes = null
            cachedKeyVersion = 0L
            cachedKeyCreatedAtMs = 0L
            host.removePref(PREF_KEY_JSON)
        }
    }

    fun ensureReady(
        host: FanqieHostBridge,
        cfg: FanqieHotfixConfig,
        forceRefreshKey: Boolean = false,
        forceRotateDevice: Boolean = false
    ): ReadyCredentials? {
        val nowMs = host.nowMs()
        if (!forceRefreshKey && !forceRotateDevice) {
            val s = cachedSession?.takeIf { isSessionFresh(it, cfg, nowMs) }
                ?: loadSessionFromPrefs(host)?.takeIf { isSessionFresh(it, cfg, nowMs) }?.also { cachedSession = it }
            val k = cachedKeyBytes?.takeIf { it.isNotEmpty() && isKeyFresh(cachedKeyCreatedAtMs, cfg, nowMs) }
                ?: loadKeyFromPrefs(host, cfg, nowMs)
            if (s != null && k != null) return ReadyCredentials(s, k, cachedKeyVersion)
        }
        synchronized(lock) {
            val checkNow = host.nowMs()
            var session = if (forceRotateDevice) {
                if ((checkNow - lastRotateAtMs) >= ROTATE_COOLDOWN_MS || cachedSession == null) {
                    lastRotateAtMs = checkNow
                    cachedSession = null; cachedKeyBytes = null; cachedKeyVersion = 0L; cachedKeyCreatedAtMs = 0L
                    host.removePref(PREF_DEVICE_JSON); host.removePref(PREF_KEY_JSON)
                    registerFreshDevice(host, cfg)
                } else cachedSession ?: loadSessionFromPrefs(host)
            } else {
                cachedSession?.takeIf { isSessionFresh(it, cfg, checkNow) }
                    ?: loadSessionFromPrefs(host)?.takeIf { isSessionFresh(it, cfg, checkNow) }
                    ?: registerFreshDevice(host, cfg)
            }
            if (session == null) {
                session = cachedSession ?: loadSessionFromPrefs(host) ?: return null
            } else {
                cachedSession = session
                saveSessionToPrefs(host, session)
            }
            if (forceRefreshKey || forceRotateDevice) {
                cachedKeyBytes = null; cachedKeyVersion = 0L; cachedKeyCreatedAtMs = 0L
                host.removePref(PREF_KEY_JSON)
            }
            var key = cachedKeyBytes?.takeIf { it.isNotEmpty() && isKeyFresh(cachedKeyCreatedAtMs, cfg, checkNow) }
                ?: loadKeyFromPrefs(host, cfg, checkNow)
            if (key == null) {
                val regKey = performRegisterKey(host, cfg, session) ?: return null
                key = regKey.first; cachedKeyBytes = key; cachedKeyVersion = regKey.second
                cachedKeyCreatedAtMs = host.nowMs()
                saveKeyToPrefs(host, key, cachedKeyVersion, cachedKeyCreatedAtMs)
            }
            return ReadyCredentials(session, key, cachedKeyVersion)
        }
    }

    fun ensureDeviceSessionOnly(
        host: FanqieHostBridge,
        cfg: FanqieHotfixConfig,
        forceRotateDevice: Boolean = false
    ): DeviceSession? {
        val nowMs = host.nowMs()
        if (!forceRotateDevice) {
            cachedSession?.takeIf { isSessionFresh(it, cfg, nowMs) }?.let { return it }
            loadSessionFromPrefs(host)?.takeIf { isSessionFresh(it, cfg, nowMs) }?.let { cachedSession = it; return it }
        }
        synchronized(lock) {
            val checkNow = host.nowMs()
            if (!forceRotateDevice) {
                cachedSession?.takeIf { isSessionFresh(it, cfg, checkNow) }?.let { return it }
                loadSessionFromPrefs(host)?.takeIf { isSessionFresh(it, cfg, checkNow) }?.let { cachedSession = it; return it }
            }
            val fresh = registerFreshDevice(host, cfg) ?: return cachedSession
            cachedSession = fresh
            saveSessionToPrefs(host, fresh)
            return fresh
        }
    }

    private fun registerFreshDevice(host: FanqieHostBridge, cfg: FanqieHotfixConfig): DeviceSession? {
        val nowMs = host.nowMs()
        val fp = host.getHardwareFingerprint()
        val devType = fp["deviceType"]?.takeIf { it.isNotBlank() } ?: "2311DRK48C"
        val brand = fp["deviceBrand"]?.takeIf { it.isNotBlank() } ?: "Redmi"
        val manufacturer = fp["deviceManufacturer"]?.takeIf { it.isNotBlank() } ?: "Xiaomi"
        val osVersion = fp["osVersion"]?.takeIf { it.isNotBlank() } ?: "14"
        val osApi = fp["osApi"]?.toIntOrNull()?.coerceIn(24, 40) ?: 34
        val dpi = fp["dpi"]?.toIntOrNull()?.coerceIn(120, 960) ?: 440
        val density = fp["displayDensity"]?.takeIf { it.isNotBlank() } ?: "xxhdpi"
        val resolution = (fp["resolutionStar"]?.takeIf { it.isNotBlank() } ?: "1080*2400").replace('*', 'x')
        val abi = fp["hostAbi"]?.takeIf { it.isNotBlank() } ?: "arm64-v8a"
        val cdid = UUID.randomUUID().toString()
        val openudid = UUID.randomUUID().toString().replace("-", "").take(16)
        val verCodeInt = cfg.versionCode.toIntOrNull() ?: 70132
        val aidInt = cfg.aid.toIntOrNull() ?: 1967

        val headerObj = JSONObject().apply {
            put("display_name", "番茄免费小说")
            put("update_version_code", verCodeInt)
            put("manifest_version_code", verCodeInt)
            put("app_version_minor", cfg.versionName)
            put("aid", aidInt)
            put("channel", cfg.channel)
            put("package", cfg.packageName)
            put("app_version", cfg.versionName)
            put("version_code", verCodeInt)
            put("sdk_version", "3.7.0-rc.25-fanqie-xiaoshuo")
            put("sdk_target_version", 29)
            put("git_hash", "711d1a7")
            put("os", "Android")
            put("os_version", osVersion)
            put("os_api", osApi)
            put("device_model", devType)
            put("device_brand", brand)
            put("device_manufacturer", manufacturer)
            put("cpu_abi", abi)
            put("density_dpi", dpi)
            put("display_density", density)
            put("resolution", resolution)
            put("language", "zh")
            put("timezone", 8)
            put("access", "wifi")
            put("not_request_sender", 0)
            put("carrier", "CHINA MOBILE")
            put("mcc_mnc", "46000")
            put("region", "CN")
            put("tz_name", "Asia/Shanghai")
            put("tz_offset", 28800)
            put("sim_region", "cn")
            put("sim_serial_number", JSONArray())
            put("oaid_may_support", false)
            put("device_platform", "android")
            put("cdid", cdid)
            put("openudid", openudid)
            put("clientudid", UUID.randomUUID().toString())
            put("req_id", UUID.randomUUID().toString())
            put("apk_first_install_time", nowMs - 86_400_000L)
            put("is_system_app", 0)
            put("sdk_flavor", "china")
            put("guest_mode", 0)
        }
        val bodyJson = JSONObject().apply {
            put("magic_tag", "ss_app_log")
            put("header", headerObj)
            put("_gen_time", nowMs)
        }
        val encrypted = FanqiePatchSigner.ttEncrypt(bodyJson.toString().toByteArray(StandardCharsets.UTF_8))

        val regUrls = listOf(
            cfg.registerUrl, cfg.fallbackRegisterUrl,
            FanqieHotfixConfig.DEFAULT_REGISTER_URL, FanqieHotfixConfig.DEFAULT_FALLBACK_REGISTER_URL
        ).filter { it.isNotBlank() }.distinct()

        val stubHex = FanqiePatchSigner.md5HexUpper(encrypted)
        for (regUrl in regUrls) {
            val resp = host.executeHttp(
                HotfixHttpRequest(
                    method = "POST", url = regUrl,
                    headers = mapOf(
                        "User-Agent" to "okhttp/4.12.0",
                        "Accept" to "application/json",
                        "log-encode-type" to "gzip",
                        "x-ss-dp" to cfg.aid,
                        "x-ss-req-ticket" to nowMs.toString(),
                        "x-vc-bdturing-sdk-version" to "4.0.3.cn",
                        "lc" to "101",
                        "sdk-version" to "2",
                        "passport-sdk-version" to "5051452",
                        "x-ss-stub" to stubHex
                    ),
                    body = encrypted, contentType = "application/octet-stream; tt-data=a",
                    connectTimeoutMs = 5_000L, readTimeoutMs = 8_000L, callTimeoutMs = 9_000L
                )
            )
            if (!resp.isSuccessful) {
                host.log(HotfixBridgeContract.LOG_WARN, TAG, "device_register failed url=$regUrl code=${resp.code} err=${resp.errorMessage} body=${resp.bodyStringUtf8().take(120)}")
                continue
            }
            val bodyStr = resp.bodyStringUtf8()
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()
            if (json == null) {
                host.log(HotfixBridgeContract.LOG_WARN, TAG, "device_register non-json url=$regUrl body=${bodyStr.take(120)}")
                continue
            }
            val did = json.optString("device_id_str", "").trim()
                .ifEmpty { json.optLong("device_id", 0L).takeIf { it > 0L }?.toString().orEmpty() }
            val iid = json.optString("install_id_str", "").trim()
                .ifEmpty { json.optLong("install_id", 0L).takeIf { it > 0L }?.toString().orEmpty() }
            if (!isNumericId(did) || !isNumericId(iid)) {
                host.log(HotfixBridgeContract.LOG_WARN, TAG, "device_register missing ids url=$regUrl body=${bodyStr.take(120)}")
                continue
            }

            val cookie = extractCookieHeader(resp.headers, iid)
            bestEffortActivate(host, cfg, did, iid)
            host.log(HotfixBridgeContract.LOG_INFO, TAG, "✅ 番茄热更设备注册成功 did=$did")
            return DeviceSession(did, iid, cookie, cdid, openudid, devType, brand, osVersion, osApi, host.nowMs())
        }
        host.log(HotfixBridgeContract.LOG_WARN, TAG, "⚠️ 番茄热更设备注册全部失败")
        return null
    }

    private fun bestEffortActivate(host: FanqieHostBridge, cfg: FanqieHotfixConfig, did: String, iid: String) {
        runCatching {
            val url = "${cfg.activateUrlBase}?aid=${cfg.aid}&app_name=${cfg.appName}&channel=${cfg.channel}" +
                "&device_id=$did&iid=$iid&device_platform=android&os=android&version_code=${cfg.versionCode}" +
                "&version_name=${cfg.versionName}&_rticket=${host.nowMs()}"
            host.executeHttp(HotfixHttpRequest(method = "GET", url = url, headers = mapOf("User-Agent" to "okhttp/4.12.0"), connectTimeoutMs = 2_000L, readTimeoutMs = 3_000L, callTimeoutMs = 3_500L))
        }
        if (cfg.privilegeActivateUrl.isNotBlank()) {
            runCatching {
                val baseParams = FanqiePatchProtocol.buildBaseQueryParams(cfg, did, iid, null)
                val signed = FanqiePatchProtocol.signGetOrPost(cfg.privilegeActivateUrl, baseParams, "{\"action\":1}".toByteArray(StandardCharsets.UTF_8), cfg, did, host.nowMs())
                host.executeHttp(HotfixHttpRequest(method = "POST", url = signed.url, headers = signed.headers, body = signed.body, contentType = "application/json; charset=utf-8", connectTimeoutMs = 2_500L, readTimeoutMs = 3_500L, callTimeoutMs = 4_000L))
            }
        }
    }

    private fun performRegisterKey(host: FanqieHostBridge, cfg: FanqieHotfixConfig, session: DeviceSession): Pair<ByteArray, Long>? {
        val content = runCatching { FanqiePatchCrypto.buildRegisterKeyContent(session.deviceId, cfg.registerKeyStaticKeyBase64) }.getOrNull() ?: return null
        val bodyBytes = JSONObject().put("content", content).toString().toByteArray(StandardCharsets.UTF_8)
        val params = FanqiePatchProtocol.buildBaseQueryParams(cfg, session.deviceId, session.installId, session)
        val endpoints = cfg.apiHosts.ifEmpty { FanqieHotfixConfig.DEFAULT_API_HOSTS }.map { "${it.trimEnd('/')}${cfg.registerKeyPath}" }
        for (endpoint in endpoints) {
            val signed = FanqiePatchProtocol.signGetOrPost(endpoint, params, bodyBytes, cfg, session.deviceId, host.nowMs())
            val resp = host.executeHttp(
                HotfixHttpRequest(
                    method = "POST", url = signed.url, headers = signed.headers + ("Cookie" to session.cookie),
                    body = bodyBytes, contentType = "application/json; charset=utf-8",
                    connectTimeoutMs = 4_000L, readTimeoutMs = 6_000L, callTimeoutMs = 8_000L
                )
            )
            if (!resp.isSuccessful) continue
            val dataObj = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull()?.optJSONObject("data") ?: continue
            val encKeyB64 = dataObj.optString("key", "").trim()
            if (encKeyB64.isEmpty()) continue
            val plainKey = runCatching { FanqiePatchCrypto.decryptRegisterKeyResponse(encKeyB64, cfg.registerKeyStaticKeyBase64) }.getOrNull() ?: continue
            if (plainKey.size < 16) continue
            val keyVer = dataObj.optLong("keyver", 0L)
            host.log(HotfixBridgeContract.LOG_INFO, TAG, "🔑 番茄热更密钥 registerkey 就绪 keyver=$keyVer")
            return plainKey to keyVer
        }
        return null
    }

    private fun extractCookieHeader(headers: Map<String, String>, installId: String): String {
        val raw = headers.entries.firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }?.value.orEmpty()
        val map = LinkedHashMap<String, String>()
        if (raw.isNotEmpty()) {
            raw.split('\n').forEach { line ->
                val pair = line.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = pair.substring(0, eq).trim()
                    val v = pair.substring(eq + 1).trim()
                    if (k in ALLOWED_COOKIES && v.isNotEmpty()) map[k] = v
                }
            }
        }
        if ("install_id" !in map) map["install_id"] = installId
        if ("store-region" !in map) map["store-region"] = "cn-zj"
        if ("store-region-src" !in map) map["store-region-src"] = "did"
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun isSessionFresh(s: DeviceSession, cfg: FanqieHotfixConfig, nowMs: Long): Boolean {
        val ttlMs = cfg.sessionMaxAgeHours.coerceIn(1, 168) * 3_600_000L
        return isNumericId(s.deviceId) && isNumericId(s.installId) && s.registeredAtMs > 0L && (nowMs - s.registeredAtMs) < ttlMs
    }

    private fun isKeyFresh(createdAtMs: Long, cfg: FanqieHotfixConfig, nowMs: Long): Boolean =
        createdAtMs > 0L && (nowMs - createdAtMs) < cfg.keyMaxAgeHours.coerceIn(1, 168) * 3_600_000L

    private fun loadSessionFromPrefs(host: FanqieHostBridge): DeviceSession? {
        val obj = runCatching { JSONObject(host.getPrefString(PREF_DEVICE_JSON).trim()) }.getOrNull() ?: return null
        val did = obj.optString("deviceId", ""); val iid = obj.optString("installId", "")
        if (!isNumericId(did) || !isNumericId(iid)) return null
        return DeviceSession(
            did, iid, obj.optString("cookie", ""), obj.optString("cdid", ""), obj.optString("openudid", ""),
            obj.optString("deviceType", "2311DRK48C"), obj.optString("deviceBrand", "Redmi"),
            obj.optString("osVersion", "14"), obj.optInt("osApi", 34), obj.optLong("registeredAtMs", 0L)
        )
    }

    private fun saveSessionToPrefs(host: FanqieHostBridge, s: DeviceSession) {
        host.putPrefString(PREF_DEVICE_JSON, JSONObject().apply {
            put("deviceId", s.deviceId); put("installId", s.installId); put("cookie", s.cookie)
            put("cdid", s.cdid); put("openudid", s.openudid); put("deviceType", s.deviceType)
            put("deviceBrand", s.deviceBrand); put("osVersion", s.osVersion); put("osApi", s.osApi)
            put("registeredAtMs", s.registeredAtMs)
        }.toString())
    }

    private fun loadKeyFromPrefs(host: FanqieHostBridge, cfg: FanqieHotfixConfig, nowMs: Long): ByteArray? {
        val obj = runCatching { JSONObject(host.getPrefString(PREF_KEY_JSON).trim()) }.getOrNull() ?: return null
        val createdAt = obj.optLong("createdAtMs", 0L)
        if (!isKeyFresh(createdAt, cfg, nowMs)) return null
        val hex = obj.optString("keyHex", "").trim()
        if (hex.length < 32) return null
        val keyBytes = runCatching { FanqiePatchCrypto.hexToBytes(hex) }.getOrNull() ?: return null
        cachedKeyBytes = keyBytes; cachedKeyVersion = obj.optLong("keyver", 0L); cachedKeyCreatedAtMs = createdAt
        return keyBytes
    }

    private fun saveKeyToPrefs(host: FanqieHostBridge, key: ByteArray, keyVersion: Long, createdAtMs: Long) {
        host.putPrefString(PREF_KEY_JSON, JSONObject().apply {
            put("keyHex", FanqiePatchCrypto.bytesToHex(key)); put("keyver", keyVersion); put("createdAtMs", createdAtMs)
        }.toString())
    }

    private fun isNumericId(v: String): Boolean = v.isNotBlank() && v.all { it.isDigit() } && v != "0"
}
