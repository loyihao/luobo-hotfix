package com.luobo.hongguo.patch

import com.luobo.hongguo.bridge.HongguoBridgeContract
import com.luobo.hongguo.bridge.HongguoHostBridge
import com.luobo.hongguo.bridge.HongguoHotfixConfig
import com.luobo.hongguo.bridge.HongguoHttpRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * Anonymous device identity manager for hotfix v4 (ABI v2).
 *
 * Uses the host's real sanitized hardware fingerprint (`host.getHardwareFingerprint()`) to avoid
 * hardcoded device-cluster bans, reads all config URLs/TTL from [HongguoHotfixConfig], and parses
 * multi-header `Set-Cookie` lines cleanly.
 */
internal object PatchDeviceRegistry {

    private const val PREF_KEY = "v4_playback_device_v1"
    private const val TAG = "PatchDevReg"
    private const val REGISTER_TIMEOUT_MS = 6_000L
    private const val ROTATE_COOLDOWN_MS = 10_000L
    private val EMULATOR_MARKERS = listOf(
        "eng.", "test-keys", "sdk_gphone", "generic", "emulator", "vbox", "nox", "bluestacks"
    )
    private val ALLOWED_COOKIE_KEYS = setOf(
        "install_id", "ttreq", "store-region", "store-region-src", "odin_tt"
    )

    data class HardwareProfile(
        val deviceType: String,
        val deviceBrand: String,
        val deviceManufacturer: String,
        val osVersion: String,
        val osApi: Int,
        val hostAbi: String,
        val resolutionStar: String,
        val dpi: Int,
        val displayDensity: String,
        val dragonDeviceType: String,
        val romVersion: String,
        val buildToken: String
    ) {
        val resolutionX: String get() = resolutionStar.replace('*', 'x')
    }

    data class DeviceSession(
        val deviceId: String,
        val installId: String,
        val cdid: String,
        val cookieHeader: String,
        val storeRegion: String,
        val storeRegionSrc: String,
        val registeredAtMs: Long,
        val deviceType: String,
        val deviceBrand: String,
        val deviceManufacturer: String,
        val osVersion: String,
        val osApi: Int,
        val hostAbi: String,
        val resolutionStar: String,
        val dpi: Int,
        val dragonDeviceType: String,
        val romVersion: String,
        val buildToken: String
    )

    private val lock = Any()
    @Volatile
    private var cachedSession: DeviceSession? = null
    @Volatile
    private var lastRotateMs: Long = 0L

    private fun isFresh(session: DeviceSession, cfg: HongguoHotfixConfig, nowMs: Long): Boolean {
        val maxAgeMs = cfg.sessionMaxAgeHours.coerceIn(1, 168) * 3_600_000L
        return session.registeredAtMs > 0L && (nowMs - session.registeredAtMs) < maxAgeMs
    }

    fun ensureSession(host: HongguoHostBridge, forceRefresh: Boolean = false): DeviceSession? {
        val cfg = host.getCurrentConfig()
        val nowMs = host.nowMs()
        if (!forceRefresh) {
            cachedSession?.takeIf { isFresh(it, cfg, nowMs) }?.let { return it }
            loadFromPrefs(host)?.takeIf { isFresh(it, cfg, nowMs) }?.let { loaded ->
                cachedSession = loaded
                return loaded
            }
        }
        synchronized(lock) {
            val checkNow = host.nowMs()
            val freshCfg = host.getCurrentConfig()
            val fallbackCandidate = cachedSession ?: loadFromPrefs(host)?.also { cachedSession = it }
            if (!forceRefresh && fallbackCandidate != null && isFresh(fallbackCandidate, freshCfg, checkNow)) {
                return fallbackCandidate
            }
            val reg = registerFresh(host, freshCfg) ?: return fallbackCandidate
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
            val reg = registerFresh(host, host.getCurrentConfig()) ?: return null
            cachedSession = reg
            saveToPrefs(host, reg)
            return reg
        }
    }

    fun sanitizeBuildToken(rawRom: String): String {
        val trimmed = rawRom.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        for (marker in EMULATOR_MARKERS) {
            if (marker in lower) return "UKQ1.230804.001"
        }
        return trimmed.substringBefore(' ').ifBlank { "UKQ1.230804.001" }
    }

    private fun readProfile(host: HongguoHostBridge): HardwareProfile {
        val fp = host.getHardwareFingerprint()
        val devType = fp["deviceType"]?.takeIf { it.isNotBlank() } ?: "2311DRK48C"
        val brand = fp["deviceBrand"]?.takeIf { it.isNotBlank() } ?: "Redmi"
        val manufacturer = fp["deviceManufacturer"]?.takeIf { it.isNotBlank() }
            ?: if (brand.equals("Redmi", ignoreCase = true)) "Xiaomi" else brand
        val osVer = fp["osVersion"]?.takeIf { it.isNotBlank() } ?: "14"
        val osApi = fp["osApi"]?.toIntOrNull()?.coerceIn(24, 40) ?: 34
        val hostAbi = fp["hostAbi"]?.takeIf { it.isNotBlank() } ?: "arm64-v8a"
        val resStar = fp["resolutionStar"]?.takeIf { it.isNotBlank() } ?: "1080*2400"
        val dpi = fp["dpi"]?.toIntOrNull()?.coerceIn(120, 960) ?: 440
        val density = fp["displayDensity"]?.takeIf { it.isNotBlank() } ?: "xxhdpi"
        val dragonType = fp["dragonDeviceType"]?.takeIf { it.isNotBlank() } ?: "phone"
        val romVer = fp["romVersion"]?.takeIf { it.isNotBlank() } ?: "UKQ1.230804.001 release-keys"
        val buildToken = sanitizeBuildToken(romVer)
        return HardwareProfile(
            deviceType = devType,
            deviceBrand = brand,
            deviceManufacturer = manufacturer,
            osVersion = osVer,
            osApi = osApi,
            hostAbi = hostAbi,
            resolutionStar = resStar,
            dpi = dpi,
            displayDensity = density,
            dragonDeviceType = dragonType,
            romVersion = romVer,
            buildToken = buildToken
        )
    }

    private fun registerFresh(host: HongguoHostBridge, cfg: HongguoHotfixConfig): DeviceSession? {
        val now = host.nowMs()
        val fp = readProfile(host)
        val cdid = UUID.randomUUID().toString()
        val openudid = UUID.randomUUID().toString().replace("-", "").take(16)
        val clientudid = UUID.randomUUID().toString()
        val reqId = UUID.randomUUID().toString()

        val verCodeStr = cfg.officialVersionCode.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_VERSION_CODE }
        val verCodeInt = verCodeStr.toIntOrNull() ?: 74532
        val verName = cfg.officialVersionName.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_VERSION_NAME }
        val channel = cfg.officialChannel.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_CHANNEL }
        val aid = cfg.officialAid.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_AID }
        val aidInt = aid.toIntOrNull() ?: 8662

        val regUa = if (cfg.registerUserAgent.isNotBlank() &&
            cfg.registerUserAgent != HongguoHotfixConfig.DEFAULT_REGISTER_USER_AGENT
        ) {
            cfg.registerUserAgent
        } else {
            "com.phoenix.read/$verCodeStr (Linux; U; Android ${fp.osVersion}; zh_CN; ${fp.deviceType}; Build/${fp.buildToken})"
        }

        val headerJson = JSONObject().apply {
            put("display_name", "红果免费短剧")
            put("update_version_code", verCodeInt)
            put("manifest_version_code", verCodeInt)
            put("app_version_minor", verName)
            put("aid", aidInt)
            put("channel", channel)
            put("package", "com.phoenix.read")
            put("app_version", verName)
            put("version_code", verCodeInt)
            put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo")
            put("sdk_target_version", 29)
            put("git_hash", "3a88f4e")
            put("os", "Android")
            put("os_version", fp.osVersion)
            put("os_api", fp.osApi)
            put("device_model", fp.deviceType)
            put("device_brand", fp.deviceBrand)
            put("device_manufacturer", fp.deviceManufacturer)
            put("cpu_abi", fp.hostAbi)
            put("release_build", "b5e187f")
            put("density_dpi", fp.dpi)
            put("display_density", fp.displayDensity)
            put("resolution", fp.resolutionX)
            put("language", "zh")
            put("timezone", 8)
            put("access", "wifi")
            put("not_request_sender", 0)
            put("carrier", "CHINA MOBILE")
            put("mcc_mnc", "46000")
            put("rom", fp.buildToken)
            put("rom_version", "${fp.buildToken}+release-keys")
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
                    put("dragon_device_type", fp.dragonDeviceType)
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
            val candidates = listOf(
                cfg.registerUrl,
                cfg.fallbackRegisterUrl,
                HongguoHotfixConfig.DEFAULT_REGISTER_URL,
                HongguoHotfixConfig.DEFAULT_FALLBACK_REGISTER_URL
            )
            for (u in candidates) {
                if (u.isNotBlank() && !contains(u)) add(u)
            }
        }

        for (regUrl in regUrls) {
            val req = HongguoHttpRequest(
                method = "POST",
                url = regUrl,
                headers = linkedMapOf(
                    "User-Agent" to regUa,
                    "Accept" to "application/json",
                    "log-encode-type" to "gzip",
                    "x-ss-dp" to aid,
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
            val obj = runCatching { JSONObject(resp.bodyStringUtf8()) }.getOrNull() ?: continue
            val did = extractId(obj, "device_id")
            val iid = extractId(obj, "install_id")
            if (did.isEmpty() || iid.isEmpty()) continue

            val cookieMap = parseCookies(resp.headers, iid)
            val cookieStr = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val region = cookieMap["store-region"] ?: "cn-zj"
            val regionSrc = cookieMap["store-region-src"] ?: "did"
            activateBestEffort(host, cfg, aid, channel, verCodeStr, verName, did, iid, regUa)
            host.log(
                HongguoBridgeContract.LOG_INFO,
                TAG,
                "✅ 热更新注册新播放身份: dev=$did, model=${fp.deviceType}, cookies=${cookieMap.keys}"
            )
            return DeviceSession(
                deviceId = did,
                installId = iid,
                cdid = cdid,
                cookieHeader = cookieStr,
                storeRegion = region,
                storeRegionSrc = regionSrc,
                registeredAtMs = now,
                deviceType = fp.deviceType,
                deviceBrand = fp.deviceBrand,
                deviceManufacturer = fp.deviceManufacturer,
                osVersion = fp.osVersion,
                osApi = fp.osApi,
                hostAbi = fp.hostAbi,
                resolutionStar = fp.resolutionStar,
                dpi = fp.dpi,
                dragonDeviceType = fp.dragonDeviceType,
                romVersion = fp.romVersion,
                buildToken = fp.buildToken
            )
        }
        host.log(HongguoBridgeContract.LOG_WARN, TAG, "⚠️ 热更新设备注册全部失败")
        return null
    }

    private fun activateBestEffort(
        host: HongguoHostBridge,
        cfg: HongguoHotfixConfig,
        aid: String,
        channel: String,
        verCode: String,
        verName: String,
        did: String,
        iid: String,
        userAgent: String
    ) {
        val base = cfg.activateUrlBase.ifBlank { HongguoHotfixConfig.DEFAULT_ACTIVATE_URL_BASE }
        val appName = cfg.officialAppName.ifBlank { HongguoHotfixConfig.DEFAULT_OFFICIAL_APP_NAME }
        val url = "$base?aid=$aid&app_name=$appName&channel=$channel" +
            "&device_id=$did&iid=$iid&device_platform=android&os=android" +
            "&version_code=$verCode&version_name=$verName&_rticket=${host.nowMs()}"
        runCatching {
            host.executeHttp(
                HongguoHttpRequest(
                    method = "GET",
                    url = url,
                    headers = mapOf("User-Agent" to userAgent, "Accept" to "application/json"),
                    connectTimeoutMs = 2_500L,
                    readTimeoutMs = 2_500L,
                    callTimeoutMs = 3_000L
                ),
                null
            )
        }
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
            .firstOrNull { it.key.equals("set-cookie", ignoreCase = true) }
            ?.value
            .orEmpty()
        if (rawSetCookie.isNotEmpty()) {
            for (line in rawSetCookie.split('\n')) {
                val pair = line.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val k = pair.substring(0, eq).trim()
                val v = pair.substring(eq + 1).trim()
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
        val fp = readProfile(host)
        val romVer = obj.optString("romVersion", "").ifBlank { fp.romVersion }
        return DeviceSession(
            deviceId = did,
            installId = iid,
            cdid = cdid,
            cookieHeader = obj.optString("cookieHeader", "install_id=$iid; store-region=cn-zj; store-region-src=did"),
            storeRegion = obj.optString("storeRegion", "cn-zj"),
            storeRegionSrc = obj.optString("storeRegionSrc", "did"),
            registeredAtMs = obj.optLong("registeredAtMs", 0L),
            deviceType = obj.optString("deviceType", "").ifBlank { fp.deviceType },
            deviceBrand = obj.optString("deviceBrand", "").ifBlank { fp.deviceBrand },
            deviceManufacturer = obj.optString("deviceManufacturer", "").ifBlank { fp.deviceManufacturer },
            osVersion = obj.optString("osVersion", "").ifBlank { fp.osVersion },
            osApi = obj.optInt("osApi", fp.osApi).coerceIn(24, 40),
            hostAbi = obj.optString("hostAbi", "").ifBlank { fp.hostAbi },
            resolutionStar = obj.optString("resolutionStar", "").ifBlank { fp.resolutionStar },
            dpi = obj.optInt("dpi", fp.dpi).coerceIn(120, 960),
            dragonDeviceType = obj.optString("dragonDeviceType", "").ifBlank { fp.dragonDeviceType },
            romVersion = romVer,
            buildToken = sanitizeBuildToken(romVer)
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
            put("deviceType", session.deviceType)
            put("deviceBrand", session.deviceBrand)
            put("deviceManufacturer", session.deviceManufacturer)
            put("osVersion", session.osVersion)
            put("osApi", session.osApi)
            put("hostAbi", session.hostAbi)
            put("resolutionStar", session.resolutionStar)
            put("dpi", session.dpi)
            put("dragonDeviceType", session.dragonDeviceType)
            put("romVersion", session.romVersion)
        }
        host.putPrefString(PREF_KEY, obj.toString())
    }
}
