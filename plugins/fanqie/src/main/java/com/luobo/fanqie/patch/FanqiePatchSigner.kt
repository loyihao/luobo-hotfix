package com.luobo.fanqie.patch

import android.util.Base64
import com.luobo.fanqie.bridge.FanqieHotfixConfig
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Self-contained pure-Kotlin request signer (`x-gorgon`, `x-khronos`, `x-argus`, `x-ladon`, `x-ss-stub`)
 * and `ttEncrypt` codec for Fanqie DEX patches. Zero dependencies outside Android SDK & `:hotfix-bridge`.
 */
internal object FanqiePatchSigner {

    data class SignedRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: ByteArray?
    )

    private const val GORGON_MAGIC = 67503104
    private const val SIMON_Z_CONST = 0x3dc94c3a046d678bL
    private const val ARGUS_DEVICE_MODEL = "NX551J"

    private val RNG = SecureRandom()
    private val ARGUS_MASK = byteArrayOf(
        0xf2.toByte(), 0xf7.toByte(), 0xfc.toByte(), 0xff.toByte(),
        0xf2.toByte(), 0xf7.toByte(), 0xfc.toByte(), 0xff.toByte()
    )
    private val ARGUS_TAIL = byteArrayOf(
        0xea.toByte(), 0xfb.toByte(), 0x2c, 0xfe.toByte(), 0x85.toByte(), 0x68, 0x51, 0x91.toByte(), 0x54
    )
    private val TTE_MAGIC = byteArrayOf(0x74, 0x63, 0x05, 0x10, 0x00, 0x00)
    private val KDF_SALT = hexToBytes(
        "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    )
    private val HASH_TABLE = intArrayOf(
        -340373585, 128638146, -818837569, -535742209, 1829502207, 1513137086, -1273309640, 873991864,
        -231478417, -1314552628, -859632185, 1204935505, -715762722, 1890078625, 1464286226, -143719800,
        738688778, -636630320, -71798932, -37433600, 1753874957, -428423514, -1932119157, 440175886,
        -857165717, 1792077067, -1605228777, -596530045, 579197809, -709567066, 1936688720, 1700802668,
        1635574438, -467451522, 172024131, 1414414386, -1998587094, 1902910176, 1279687304, 95566771,
        -506415002, -1163666248, -1372359469, -1019733424, 386070363, -26369176, -256585912, 1309670328,
        1923797261, 650459709, -222502666, -1269467775, 1243971549, -1942912350, -1425327226, 1029569300,
        1326462516, -746892585, 1146027798, -351652911, 1822977902, 2640807, 137919738, 1605596550
    )
    private val SM3_TJ = IntArray(64) { j ->
        if (j < 16) Integer.rotateLeft(0x79CC4519, j) else Integer.rotateLeft(0x7A879D8A, j % 32)
    }
    private val simonKeyCache = ConcurrentHashMap<String, LongArray>()

    fun signPlayback(
        baseUrl: String,
        queryParams: Map<String, String>,
        body: ByteArray?,
        cfg: FanqieHotfixConfig,
        did: String,
        nowMs: Long,
        aidOverride: String? = null
    ): SignedRequest {
        val paramsWithAid = if (!aidOverride.isNullOrBlank()) {
            LinkedHashMap(queryParams).apply { put("aid", aidOverride) }
        } else {
            queryParams
        }
        val ts = (nowMs / 1000L).toInt()
        val bodyMd516 = if (body != null) md5(body) else ByteArray(16)

        for (offset in 0 until 128) {
            val rticket = nowMs + offset
            val merged = LinkedHashMap<String, String>(paramsWithAid.size + 2)
            merged.putAll(paramsWithAid)
            merged["ts"] = ts.toString()
            merged["_rticket"] = rticket.toString()

            val encodedQuery = encodeQuery(merged)
            val querySm3 = sm3(encodedQuery.toByteArray(StandardCharsets.UTF_8))
            if ((computeBranchHash(querySm3, bodyMd516, ts) and 15) % 3 == 0) {
                val signedUrl = "$baseUrl?$encodedQuery"
                val randWord = RNG.nextInt() and 0xFFFF
                val aid = merged["aid"]?.takeIf { it.isNotBlank() } ?: cfg.aid
                val devId = merged["device_id"] ?: did
                val installId = merged["iid"].orEmpty()
                val ver = merged["version_name"]?.takeIf { it.isNotBlank() } ?: cfg.versionName
                val deviceModel = merged["device_type"]?.takeIf { it.isNotBlank() } ?: ARGUS_DEVICE_MODEL

                val headers = LinkedHashMap<String, String>(16)
                headers["Accept"] = "application/json; charset=utf-8,application/x-protobuf"
                headers["x-ss-req-ticket"] = rticket.toString()
                headers["x-tt-request-tag"] = "t=0;n=0"
                headers["sdk-version"] = "2"
                headers["passport-sdk-version"] = "50561"
                headers["x-xs-from-web"] = "0"
                headers["x-khronos"] = ts.toString()
                headers["x-gorgon"] = computeGorgon(encodedQuery, body, ts, randWord)
                headers["x-argus"] = computeArgusHeader(
                    encodedQuery = encodedQuery,
                    bodyMd516 = bodyMd516,
                    ts = ts,
                    nonce = RNG.nextInt(),
                    aid = aid,
                    deviceId = devId,
                    installId = installId,
                    versionName = ver,
                    deviceModel = deviceModel,
                    cfg = cfg
                )
                headers["x-ladon"] = computeLadonHeader(
                    ts = ts,
                    nonce = RNG.nextInt(),
                    aid = aid,
                    licenseId = cfg.argusLicenseId
                )
                headers["x-tt-dt"] = ""
                if (body != null) {
                    headers["Content-Type"] = "application/json; charset=UTF-8"
                    headers["x-vc-bdturing-sdk-version"] = "3.7.2.cn"
                    headers["x-ss-stub"] = bodyMd516.toHex().uppercase(Locale.ROOT)
                }
                return SignedRequest(signedUrl, headers, body)
            }
        }
        throw IllegalStateException("Fanqie patch signing constraint timeout")
    }

    fun md5HexUpper(data: ByteArray): String = md5(data).toHex().uppercase(Locale.ROOT)

    fun ttEncrypt(rawBytes: ByteArray): ByteArray {
        val dataGz = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { it.write(rawBytes) }
            bos.toByteArray()
        }
        val rnd = ByteArray(32).also { RNG.nextBytes(it) }
        val sha512 = MessageDigest.getInstance("SHA-512")
        val derived = sha512.digest(sha512.digest(rnd) + KDF_SALT)
        val inner = sha512.digest(dataGz) + dataGz
        val padLen = 16 - (inner.size % 16)
        val padded = ByteArray(inner.size + padLen)
        System.arraycopy(inner, 0, padded, 0, inner.size)
        for (i in inner.size until padded.size) {
            padded[i] = padLen.toByte()
        }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(derived.copyOfRange(0, 16), "AES"),
            IvParameterSpec(derived.copyOfRange(16, 32))
        )
        return TTE_MAGIC + rnd + cipher.doFinal(padded)
    }

    private fun computeBranchHash(querySm3: ByteArray, bodyMd516: ByteArray, ts: Int): Int {
        val data = ByteArray(querySm3.size + bodyMd516.size + 4)
        System.arraycopy(querySm3, 0, data, 0, querySm3.size)
        System.arraycopy(bodyMd516, 0, data, querySm3.size, bodyMd516.size)
        val tsLe = le32(ts)
        System.arraycopy(tsLe, 0, data, querySm3.size + bodyMd516.size, 4)

        var hash = 0x20230928
        for (i in data.indices) {
            val v = u8(data[i])
            hash = if (i % 2 == 0) {
                (hash ushr 4) xor hash xor (hash shl 6) xor v
            } else {
                ((hash ushr 7) xor hash xor (v or (hash shl 12))).inv()
            }
        }
        return hash
    }

    private fun computeGorgon(
        encodedQuery: String,
        body: ByteArray?,
        ts: Int,
        randWord: Int
    ): String {
        val queryPart = md5(encodedQuery.toByteArray(StandardCharsets.UTF_8)).copyOf(4)
        val bodyPart = if (body != null) md5(body).copyOf(4) else ByteArray(4)

        val payload = ByteArray(20)
        System.arraycopy(queryPart, 0, payload, 0, 4)
        System.arraycopy(bodyPart, 0, payload, 4, 4)
        System.arraycopy(le32(GORGON_MAGIC), 0, payload, 12, 4)
        System.arraycopy(be32(ts), 0, payload, 16, 4)

        val hiByte = randWord ushr 8
        val seed = intArrayOf(74, 64, 22, hiByte and 0xFF, 71, 108, 1, randWord and 0xFF)
        val state = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + state[i] + seed[i % 8]) and 0xFF
            state[i] = state[j]
        }

        val enc = ByteArray(payload.size)
        var i9 = 0
        for (i in payload.indices) {
            val nextIdx = i + 1
            i9 += state[nextIdx]
            val v = state[i9 and 0xFF]
            state[nextIdx] = v
            enc[i] = (state[(v + v) and 0xFF] xor u8(payload[i])).toByte()
        }

        for (i in enc.indices) {
            val cur = u8(enc[i])
            val swapped = ((cur ushr 4) or (cur shl 4)) and 0xFF
            val next = u8(enc[if (i + 1 < enc.size) i + 1 else 0])
            val reversed = Integer.reverse((swapped xor next) and 0xFF) ushr 24
            enc[i] = ((reversed xor 20).inv()).toByte()
        }

        val out = ByteArray(6 + enc.size)
        out[0] = 0x84.toByte()
        out[1] = 0x04
        out[2] = randWord.toByte()
        out[3] = hiByte.toByte()
        out[4] = 64
        out[5] = 1
        System.arraycopy(enc, 0, out, 6, enc.size)
        return out.toHex()
    }

    private fun simonRoundKeysFor(signKeyHex: String): LongArray {
        val clean = signKeyHex.trim().lowercase(Locale.ROOT)
        simonKeyCache[clean]?.let { return it }
        val keyBytes = hexToBytes(clean)
        val generated = LongArray(72).also { k ->
            for (i in 0 until 4) {
                k[i] = readLe64(keyBytes, i * 8)
            }
            for (i in 4 until 72) {
                var x = java.lang.Long.rotateRight(k[i - 1], 3) xor k[i - 3]
                x = x xor java.lang.Long.rotateRight(x, 1)
                val zBit = (SIMON_Z_CONST ushr ((i - 4) % 62)) and 1L
                k[i] = k[i - 4].inv() xor x xor zBit xor 3L
            }
        }
        simonKeyCache.putIfAbsent(clean, generated)
        return simonKeyCache[clean] ?: generated
    }

    private fun computeArgusHeader(
        encodedQuery: String,
        bodyMd516: ByteArray,
        ts: Int,
        nonce: Int,
        aid: String,
        deviceId: String,
        installId: String,
        versionName: String,
        deviceModel: String,
        cfg: FanqieHotfixConfig
    ): String {
        val bodyHash = sm3(bodyMd516)
        val queryBytes = if (encodedQuery.isEmpty()) ByteArray(16) else encodedQuery.toByteArray(StandardCharsets.UTF_8)
        val queryHash = sm3(queryBytes)

        val counters = ByteArrayOutputStream(24).apply {
            writeArgusVarint(this, 1, 1L)
            writeArgusVarint(this, 2, 1L)
            writeArgusVarint(this, 3, 1L)
            writeArgusVarint(this, 7, 0xc792ecccL)
        }.toByteArray()

        val device = ByteArrayOutputStream(32).apply {
            writeArgusString(this, 1, deviceModel.ifBlank { ARGUS_DEVICE_MODEL })
            writeArgusVarint(this, 2, 8196L)
            writeArgusVarint(this, 4, 0x80e0d800L)
        }.toByteArray()

        val bean = ByteArrayOutputStream(256).apply {
            writeArgusVarint(this, 1, 1077940818L)
            writeArgusVarint(this, 2, 2L)
            writeArgusVarint(this, 3, nonce.toLong() and 0xFFFFFFFFL)
            writeArgusString(this, 4, aid)
            writeArgusString(this, 5, deviceId)
            writeArgusString(this, 6, cfg.argusLicenseId)
            writeArgusString(this, 7, versionName)
            writeArgusString(this, 8, cfg.argusSdkVersion)
            writeArgusVarint(this, 9, cfg.argusSdkVersionInt)
            writeArgusBytes(this, 10, ByteArray(8))
            writeArgusVarint(this, 11, 0L)
            writeArgusVarint(this, 12, (ts.toLong() and 0xFFFFFFFFL) shl 1)
            writeArgusBytes(this, 13, bodyHash.copyOf(6))
            writeArgusBytes(this, 14, queryHash.copyOf(6))
            writeArgusBytes(this, 15, counters)
            writeArgusString(this, 16, installId)
            writeArgusString(this, 20, "none")
            writeArgusVarint(this, 21, cfg.argusCallType)
            writeArgusBytes(this, 23, device)
            writeArgusVarint(this, 25, 2L)
        }.toByteArray()

        val plain = pkcs7Pad16(bean)
        simonEncrypt16(plain, simonRoundKeysFor(cfg.argusSignKeyHex))

        val frame = ByteArray(ARGUS_MASK.size + plain.size + ARGUS_TAIL.size)
        System.arraycopy(ARGUS_MASK, 0, frame, 0, ARGUS_MASK.size)
        System.arraycopy(plain, 0, frame, ARGUS_MASK.size, plain.size)
        System.arraycopy(ARGUS_TAIL, 0, frame, ARGUS_MASK.size + plain.size, ARGUS_TAIL.size)
        for (i in ARGUS_MASK.size until frame.size) {
            frame[i] = (frame[i].toInt() xor ARGUS_MASK[i % ARGUS_MASK.size].toInt()).toByte()
        }
        frame.reverse()

        val withAo = ByteArray(frame.size + 2)
        System.arraycopy(frame, 0, withAo, 0, frame.size)
        withAo[frame.size] = 0x61
        withAo[frame.size + 1] = 0x6f
        val aesInput = pkcs7Pad16(withAo)

        val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(hexToBytes(cfg.argusAesKeyHex), "AES"),
                IvParameterSpec(hexToBytes(cfg.argusAesIvHex))
            )
        }
        val encrypted = cipher.doFinal(aesInput)
        val result = ByteArray(encrypted.size + 2)
        result[0] = 0xf2.toByte()
        result[1] = 0x81.toByte()
        System.arraycopy(encrypted, 0, result, 2, encrypted.size)
        return Base64.encodeToString(result, Base64.NO_WRAP)
    }

    private fun computeLadonHeader(
        ts: Int,
        nonce: Int,
        aid: String,
        licenseId: String
    ): String {
        val seed = le32(nonce)
        val aidBytes = aid.toByteArray(StandardCharsets.UTF_8)
        val md5Input = ByteArray(seed.size + aidBytes.size)
        System.arraycopy(seed, 0, md5Input, 0, seed.size)
        System.arraycopy(aidBytes, 0, md5Input, seed.size, aidBytes.size)
        val hexKey = md5(md5Input).toHex().toByteArray(StandardCharsets.US_ASCII)

        val roundKeys = LongArray(34)
        var k = readLe64(hexKey, 0)
        var p0 = readLe64(hexKey, 8)
        var p1 = readLe64(hexKey, 16)
        var p2 = readLe64(hexKey, 24)
        for (i in 0 until 34) {
            roundKeys[i] = k
            val x = (java.lang.Long.rotateRight(p0, 8) + k) xor i.toLong()
            p0 = p1
            p1 = p2
            p2 = x
            k = x xor java.lang.Long.rotateLeft(k, 3)
        }

        val tsUint = ts.toLong() and 0xFFFFFFFFL
        val plain = pkcs7Pad16("$tsUint-$licenseId-$aid".toByteArray(StandardCharsets.US_ASCII))
        var at = 0
        while (at < plain.size) {
            var a = readLe64(plain, at)
            var b = readLe64(plain, at + 8)
            for (rk in roundKeys) {
                b = rk xor (a + java.lang.Long.rotateRight(b, 8))
                a = b xor java.lang.Long.rotateLeft(a, 3)
            }
            writeLe64(plain, at, a)
            writeLe64(plain, at + 8, b)
            at += 16
        }
        val out = ByteArray(seed.size + plain.size)
        System.arraycopy(seed, 0, out, 0, seed.size)
        System.arraycopy(plain, 0, out, seed.size, plain.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun simonEncrypt16(plain: ByteArray, keys: LongArray) {
        var at = 0
        while (at < plain.size) {
            var a = readLe64(plain, at)
            var b = readLe64(plain, at + 8)
            for (rk in keys) {
                val f = (java.lang.Long.rotateLeft(b, 1) and java.lang.Long.rotateLeft(b, 8)) xor
                    java.lang.Long.rotateLeft(b, 2)
                val next = a xor f xor rk
                a = b
                b = next
            }
            writeLe64(plain, at, a)
            writeLe64(plain, at + 8, b)
            at += 16
        }
    }

    private fun pkcs7Pad16(data: ByteArray): ByteArray {
        val pad = 16 - (data.size % 16)
        val out = ByteArray(data.size + pad)
        System.arraycopy(data, 0, out, 0, data.size)
        for (i in data.size until out.size) {
            out[i] = pad.toByte()
        }
        return out
    }

    private fun writeArgusVarint(out: ByteArrayOutputStream, tag: Int, value: Long) {
        writeRawVarint(out, tag.toLong() shl 3)
        writeRawVarint(out, value)
    }

    private fun writeArgusBytes(out: ByteArrayOutputStream, tag: Int, data: ByteArray) {
        writeRawVarint(out, (tag.toLong() shl 3) or 2L)
        writeRawVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun writeArgusString(out: ByteArrayOutputStream, tag: Int, text: String) {
        writeArgusBytes(out, tag, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeRawVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v ushr 7) != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write((v and 0x7FL).toInt())
    }

    private fun sm3(data: ByteArray): ByteArray {
        val bitLen = data.size.toLong() * 8L
        val padZeroLen = ((56 - ((data.size + 1) % 64)) + 64) % 64
        val padded = ByteArray(data.size + 1 + padZeroLen + 8)
        System.arraycopy(data, 0, padded, 0, data.size)
        padded[data.size] = 0x80.toByte()
        val lenPos = padded.size - 8
        for (i in 0 until 8) {
            padded[lenPos + i] = (bitLen ushr (56 - i * 8)).toByte()
        }

        var v0 = 0x7380166F
        var v1 = 0x4914B2B9
        var v2 = 0x172442D7
        var v3 = 0xDA8A0600.toInt()
        var v4 = 0xA96F30BC.toInt()
        var v5 = 0x163138AA
        var v6 = 0xE38DEE4D.toInt()
        var v7 = 0xB0FB0E4E.toInt()

        val w = IntArray(68)
        var blockOff = 0
        while (blockOff < padded.size) {
            for (i in 0 until 16) w[i] = readBe32(padded, blockOff + i * 4)
            for (j in 16 until 68) {
                val t = w[j - 16] xor w[j - 9] xor Integer.rotateLeft(w[j - 3], 15)
                val p1 = t xor Integer.rotateLeft(t, 15) xor Integer.rotateLeft(t, 23)
                w[j] = p1 xor Integer.rotateLeft(w[j - 13], 7) xor w[j - 6]
            }
            var a = v0; var b = v1; var c = v2; var d = v3
            var e = v4; var f = v5; var g = v6; var h = v7
            for (j in 0 until 64) {
                val rotA12 = Integer.rotateLeft(a, 12)
                val ss1 = Integer.rotateLeft(rotA12 + e + SM3_TJ[j], 7)
                val ss2 = ss1 xor rotA12
                val ff = if (j < 16) (a xor b xor c) else ((a and b) or (a and c) or (b and c))
                val gg = if (j < 16) (e xor f xor g) else ((e and f) or (e.inv() and g))
                val tt1 = ff + d + ss2 + (w[j] xor w[j + 4])
                val tt2 = gg + h + ss1 + w[j]
                d = c; c = Integer.rotateLeft(b, 9); b = a; a = tt1
                h = g; g = Integer.rotateLeft(f, 19); f = e
                e = tt2 xor Integer.rotateLeft(tt2, 9) xor Integer.rotateLeft(tt2, 17)
            }
            v0 = v0 xor a; v1 = v1 xor b; v2 = v2 xor c; v3 = v3 xor d
            v4 = v4 xor e; v5 = v5 xor f; v6 = v6 xor g; v7 = v7 xor h
            blockOff += 64
        }
        val out = ByteArray(32)
        val state = intArrayOf(v0, v1, v2, v3, v4, v5, v6, v7)
        for (i in 0 until 8) System.arraycopy(be32(state[i]), 0, out, i * 4, 4)
        return out
    }

    private fun encodeQuery(values: Map<String, String>): String =
        values.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8").replace("+", "%20").replace("%7E", "~")}=" +
                URLEncoder.encode(v, "UTF-8").replace("+", "%20").replace("%7E", "~")
        }

    private fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)
    private fun u8(b: Byte): Int = b.toInt() and 0xFF
    private fun le32(v: Int): ByteArray = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
    private fun be32(v: Int): ByteArray = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun readBe32(data: ByteArray, off: Int): Int =
        (u8(data[off]) shl 24) or (u8(data[off + 1]) shl 16) or (u8(data[off + 2]) shl 8) or u8(data[off + 3])
    private fun readLe64(data: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or (u8(data[off + i]).toLong() shl (i * 8))
        return v
    }
    private fun writeLe64(buf: ByteArray, off: Int, value: Long) {
        for (i in 0 until 8) buf[off + i] = (value ushr (i * 8)).toByte()
    }
    private fun ByteArray.toHex(): String {
        val hex = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = u8(this[i])
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }
}
