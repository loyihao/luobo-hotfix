package com.luobo.hongguo.patch

import com.luobo.hongguo.bridge.HongguoBridgeContract
import com.luobo.hongguo.bridge.HongguoHostBridge
import com.luobo.hongguo.bridge.HongguoHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * Isolated anonymous device identity manager for the remote v2 hotfix plugin.
 * Registers cleanly via `application/octet-stream;tt-data=a` and caches cookies/IDs
 * inside the plugin's isolated SharedPreferences namespace.
 */
internal object PatchDeviceRegistry {

    private const val PREF_KEY = "v2_playback_device_v1"
    private const val TAG = "PatchDevReg"
    private const val REGISTER_TIMEOUT_MS = 6_000L
    private const val ROTATE_COOLDOWN_MS = 10_000L
    private const val MAX_SESSION_AGE_MS = 12 * 3_600_000L
    private const val DEFAULT_REG_URL =
        "https://log5-applog-lf.fqnovel.com/service/2/device_register/?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1"
    private const val FALLBACK_REG_URL =
        "https://is.snssdk.com/service/2/device_register/?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1"
    private val ALLOWED_COOKIE_KEYS = setOf(
        "install_id", "ttreq", "store-region", "store-region-src", "odin_tt"
    )

    data class DeviceSession(
        val deviceId: String,
        val installId: String,
        val cdid: String,
        val cookieHeader: String,
        val storeRegion: String,
        val storeRegionSrc: String,
        val registeredAtMs: Long
    )

    private val lock = Any()
    @Volatile
    private var cachedSession: DeviceSession? = null
    @Volatile
    private var lastRotateMs: Long = 0L

    private fun isFresh(session: DeviceSession, nowMs: Long): Boolean {
        return session.registeredAtMs > 0L && (nowMs - session.registeredAtMs) < MAX_SESSION_AGE_MS
    }

    fun ensureSession(host: HongguoHostBridge, forceRefresh: Boolean = false): DeviceSession? {
        val nowMs = host.nowMs()
        if (!forceRefresh) {
            cachedSession?.takeIf { isFresh(it, nowMs) }?.let { return it }
            loadFromPrefs(host)?.takeIf { isFresh(it, nowMs) }?.let { loaded ->
                cachedSession = loaded
                return loaded
            }
        }
        synchronized(lock) {
            val checkNow = host.nowMs()
            val fallbackCandidate = cachedSession ?: loadFromPrefs(host)?.also { cachedSession = it }
            if (!forceRefresh && fallbackCandidate != null && isFresh(fallbackCandidate, checkNow)) {
                return fallbackCandidate
            }
            val reg = registerFresh(host) ?: return fallbackCandidate
            cachedSession = reg
            saveToPrefs(host, reg)
            return reg
        }
    }

    fun rotateOnce(host: HongguoHostBridge): DeviceSession? {
        val now = host.nowMs()
        if (now - lastRotateMs < ROTATE_COOLDOWN_MS) {
            return cachedSession ?: ensureSession(host, false)
        }
        synchronized(lock) {
            val checkNow = host.nowMs()
            if (checkNow - lastRotateMs < ROTATE_COOLDOWN_MS) {
                return cachedSession
            }
            lastRotateMs = checkNow
            val reg = registerFresh(host) ?: return null
            cachedSession = reg
            saveToPrefs(host, reg)
            return reg
        }
    }

    private fun registerFresh(host: HongguoHostBridge): DeviceSession? {
        val cfg = host.getCurrentConfig()
        val now = host.nowMs()
        val cdid = UUID.randomUUID().toString()
        val openudid = UUID.randomUUID().toString().replace("-", "").take(16)
        val clientudid = UUID.randomUUID().toString()
        val reqId = UUID.randomUUID().toString()
        val verCodeStr = cfg.officialVersionCode.ifBlank { "74532" }
        val verCodeInt = verCodeStr.toIntOrNull() ?: 74532
        val verName = cfg.officialVersionName.ifBlank { "7.4.5.32" }
        val channel = cfg.officialChannel.ifBlank { "update_64" }

        val headerJson = JSONObject().apply {
            put("display_name", "红果免费短剧")
            put("update_version_code", verCodeInt)
            put("manifest_version_code", verCodeInt)
            put("app_version_minor", verName)
            put("aid", 8662)
            put("channel", channel)
            put("package", "com.phoenix.read")
            put("app_version", verName)
            put("version_code", verCodeInt)
            put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo")
            put("sdk_target_version", 29)
            put("git_hash", "3a88f4e")
            put("os", "Android")
            put("os_version", "16")
            put("os_api", 36)
            put("device_model", "25053RT47C")
            put("device_brand", "Redmi")
            put("device_manufacturer", "Redmi")
            put("cpu_abi", "arm64-v8a")
            put("release_build", "b5e187f")
            put("density_dpi", 520)
            put("display_density", "mdpi")
            put("resolution", "1280x2772")
            put("language", "zh")
            put("timezone", 8)
            put("access", "wifi")
            put("not_request_sender", 0)
            put("carrier", "CHINA MOBILE")
            put("mcc_mnc", "46000")
            put("rom", "eng.root.20231116.160340")
            put("rom_version", "W528JS release-keys")
            put("cdid", cdid)
            put("sig_hash", "56a962410c494bbaf0b58dba20cae56f")
            put("openudid", openudid)
            put("clientudid", clientudid)
            put("ipv6_list", JSONArray())
            put("region", "CN")
            put("tz_name", "Asia/Shanghai")
            put("tz_offset", 28800)
            put("sim_region", "cn")
            put("sim_serial_number", JSONArray())
            put("oaid_may_support", false)
            put("req_id", reqId)
            put("device_platform", "android")
            put(
                "custom",
                JSONObject().apply {
                    put("account_region_src", "fallback")
                    put("host_bit", 64)
                    put("account_region", "cn")
                    put("dragon_device_type", "phone")
                }
            )
            put("pre_installed_channel", "")
            put("apk_first_install_time", now)
            put("is_system_app", 0)
            put("sdk_flavor", "china")
            put("guest_mode", 0)
        }
        val rootJson = JSONObject().apply {
            put("magic_tag", "ss_app_log")
            put("header", headerJson)
            put("_gen_time", now)
        }
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(rootJson.toString().toByteArray(Charsets.UTF_8)) }
        val payload = V5WireCodec.ttEncrypt(gzOut.toByteArray())
        val md5Stub = V5WireCodec.md5HexUpper(payload)

        val regUrls = ArrayList<String>(4).apply {
            if (cfg.registerUrl.isNotBlank()) add(cfg.registerUrl)
            if (!contains(DEFAULT_REG_URL)) add(DEFAULT_REG_URL)
            if (!contains(FALLBACK_REG_URL)) add(FALLBACK_REG_URL)
        }
        val regAid = cfg.officialAid.ifBlank { "8662" }
        val regUa = cfg.registerUserAgent.ifBlank {
            "com.phoenix.read/$verCodeStr (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"
        }

        for (regUrl in regUrls) {
            val req = HongguoHttpRequest(
                method = "POST",
                url = regUrl,
                headers = linkedMapOf(
                    "User-Agent" to regUa,
                    "Accept" to "application/json",
                    "log-encode-type" to "gzip",
                    "x-ss-dp" to regAid,
                    "x-ss-req-ticket" to now.toString(),
                    "x-vc-bdturing-sdk-version" to "4.0.3.cn",
                    "lc" to "101",
                    "sdk-version" to "2",
                    "passport-sdk-version" to "5051452",
                    "x-neptune" to "-8|50:51:59:30:40:47:49:39",
                    "x-ss-stub" to md5Stub
                ),
                body = payload,
                contentType = "application/octet-stream;tt-data=a",
                connectTimeoutMs = REGISTER_TIMEOUT_MS,
                readTimeoutMs = REGISTER_TIMEOUT_MS,
                writeTimeoutMs = REGISTER_TIMEOUT_MS,
                callTimeoutMs = REGISTER_TIMEOUT_MS + 1_500L
            )
            val resp = host.executeHttp(req, null)
            if (!resp.isSuccessful) continue
            val text = resp.bodyStringUtf8()
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val did = extractId(obj, "device_id")
            val iid = extractId(obj, "install_id")
            if (did.isEmpty() || iid.isEmpty()) continue

            val cookieMap = parseCookies(resp.headers, iid)
            val cookieStr = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val region = cookieMap["store-region"] ?: "cn-zj"
            val regionSrc = cookieMap["store-region-src"] ?: "did"
            host.log(
                HongguoBridgeContract.LOG_INFO,
                TAG,
                "✅ 热更新注册新播放身份: dev=$did, iid=$iid, cookies=${cookieMap.keys}"
            )
            return DeviceSession(
                deviceId = did,
                installId = iid,
                cdid = cdid,
                cookieHeader = cookieStr,
                storeRegion = region,
                storeRegionSrc = regionSrc,
                registeredAtMs = now
            )
        }
        host.log(HongguoBridgeContract.LOG_WARN, TAG, "⚠️ 热更新设备注册全部失败")
        return null
    }

    private fun extractId(json: JSONObject, key: String): String {
        val strVal = json.optString("${key}_str", "").trim()
        if (strVal.isNotEmpty() && strVal != "0") return strVal
        val raw = json.opt(key)?.toString()?.trim().orEmpty()
        return if (raw.isNotEmpty() && raw != "0") raw else ""
    }

    private fun parseCookies(headers: Map<String, String>, installId: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val rawSetCookie = headers.entries
            .firstOrNull { it.key.lowercase(Locale.ROOT) == "set-cookie" }
            ?.value
            .orEmpty()
        if (rawSetCookie.isNotEmpty()) {
            for (part in rawSetCookie.split(';')) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val k = trimmed.substring(0, eq).trim()
                val v = trimmed.substring(eq + 1).trim()
                if (k in ALLOWED_COOKIE_KEYS && v.isNotEmpty()) {
                    out[k] = v
                }
            }
        }
        if (!out.containsKey("install_id")) out["install_id"] = installId
        if (!out.containsKey("store-region")) out["store-region"] = "cn-zj"
        if (!out.containsKey("store-region-src")) out["store-region-src"] = "did"
        return out
    }

    private fun loadFromPrefs(host: HongguoHostBridge): DeviceSession? {
        val raw = host.getPrefString(PREF_KEY, "")
        if (raw.isBlank()) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val did = obj.optString("deviceId", "")
        val iid = obj.optString("installId", "")
        val cdid = obj.optString("cdid", "")
        if (did.isBlank() || iid.isBlank() || cdid.isBlank()) return null
        return DeviceSession(
            deviceId = did,
            installId = iid,
            cdid = cdid,
            cookieHeader = obj.optString("cookieHeader", "install_id=$iid; store-region=cn-zj; store-region-src=did"),
            storeRegion = obj.optString("storeRegion", "cn-zj"),
            storeRegionSrc = obj.optString("storeRegionSrc", "did"),
            registeredAtMs = obj.optLong("registeredAtMs", 0L)
        )
    }

    private fun saveToPrefs(host: HongguoHostBridge, session: DeviceSession) {
        val obj = JSONObject().apply {
            put("deviceId", session.deviceId)
            put("installId", session.installId)
            put("cdid", session.cdid)
            put("cookieHeader", session.cookieHeader)
            put("storeRegion", session.storeRegion)
            put("storeRegionSrc", session.storeRegionSrc)
            put("registeredAtMs", session.registeredAtMs)
        }
        host.putPrefString(PREF_KEY, obj.toString())
    }
}
