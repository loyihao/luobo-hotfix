package com.luobo.hongguo.patch

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin V5 Medusa/Helios/Khronos/SM3 + TTEncrypt codec with zero external dependencies.
 */
internal object V5WireCodec {

    private val MAGIC = hexToBytes("2d4b4fca49750d433fb5ae2c226dcc56")
    private val SIGN_KEY = hexToBytes("b23c2a470a20d105dc3f8c4438f8272ed46d6c89ffdcdedd5108698d26e9489d")
    private val TTE_MAGIC = byteArrayOf(0x74, 0x63, 0x05, 0x10, 0x00, 0x00)
    private val KDF_SALT = hexToBytes(
        "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    )

    private val V5_SBOX: IntArray = hexToBytes(
        "53290fe9e51f316f90f74a7e034d367784ab49237cd0135cdc632c322fd3be0e2624a417ecd9151a7ff64f60730a87f9445ec6ada2f865d22b696c4188f24c0d" +
            "f37b75510b939f6bc2fe6883e68bc8c722181ba0bdb08c9871b50c9a16b46eea8eed20ba4b8a14e0fcf1468dbbef05a93e5a9d7dcf06898635c1fd99f5de287a" +
            "80c594daaab19b6279fbd75070cb52eb2555c456e39e7839853874e2f0013ac0b64742d8ca10e4b79c955de8b843ce4ed464a6a72ed508091c92e7b3eedd1e1d" +
            "d12afac321618fa3d65f9167c982f43d66a53c6a1997585b346dbf9672ff37cdbc073b2dae11453304df00815476b2a13fccdb30b957a8acafe1274002485912" +
            "38922563e36406d37a24100b7902a028044e218453c2a399199c9d13dc40c55ba67e502273850ebdc1a2e2188b8f2d9e3cb909b8c46a2a9f4a6dd93007eafa65" +
            "b7b3a881aa908cc74f0ad76bbbb58617c37012ca05a469fd44e62eecf1e4272ce860c0ae5eadf99b20d8f0234174006f3f110d7657d01645d4eff8f71471cbfe" +
            "1cb2f52648727bf3c9de55153e031b4d61757db63dbf7782eeafe9018a8891362fb14759ac32bab03b349aeb5a377c5156be4c8dfbe13a684bda39cf836697c8" +
            "94545fe0f2491acea9fc6252f4ff1e0fe72bd2df6e67a7f635e5bcc6d1a5dd951d89960887a18eb40c785cdb1f80ed42299333ab98cdd67f316cd54346585dcc" +
            "d759fb722789b08807cc0fda293f7e5e1819bb0353517020b31d3d00374952bea2c421e862040a9ec892a05b266b7a0d0cc316f483b81af39715657ffe32ad8d" +
            "e0c13077646035236ee5363e5f900e9a7cf850a81cd9960b6df73317226f99eaa6fff15cec34acb98246639b918ab2851466a7cdfc4ad1b52c2ae95a58d3734e" +
            "47ddd5b7560193f644ef9c408b7dee39b4d6aabf4de761e3252d4c7ba3843187745d55e6a5db05d42b45caed43c0c5d0b64bfa9d94a4a9d8f2f0e1a108dcfd28" +
            "8fd2bc1fc7bd675412138169cb09249875ba3b68cfb11180afae104fc9789571c6dfce02413886796ae21e3c488cc21b9f423a066c2eabf98e2fdeeb5776e4f5" +
            "d09a515ba58cbbab3e37b09fd4f6d9244df80512e84cd7956be301cf64f1429d58577cc241f3a2c655144f81aaf95a4e108da894b38970561ae9002619fbbac9" +
            "1fa922ed202bfc62cb08e0de2a7f3631435f8b47c8a3c563b4db4071ce74c46da6fa696a9e282d1e825d663b93bfd56c48dce1884bb10fccea063929f746443f" +
            "d830a4232e53da21a1f2d1bdfebc3a02c10a1b8ad31d04fd616590d272ac737e98eb33af60528716bee78ec0ee8699031177277d9cff32542c67caf5f4459168" +
            "1335ae0e178f3409a7803db83892dde5b9b7f0c750e24aef077badd678a09b850b84ec1597e4963cb5e675df1c0d6fb618496ecd76c35c798325590c2fb27a5e"
    ).let { bytes -> IntArray(bytes.size) { bytes[it].toInt() and 0xff } }

    private val HASH_TABLE = intArrayOf(
        0xebb64faf.toInt(), 0x07aadcc2, 0xcf3187bf.toInt(), 0xe01138ff.toInt(),
        0x6d0bfcff, 0x5a30a3be, 0xb41ad638.toInt(), 0x34180eb8,
        0xf233eb6f.toInt(), 0xb1a584cc.toInt(), 0xccc30dc7.toInt(), 0x47d1db51,
        0xd55653de.toInt(), 0x70a84fa1, 0x57473c12, 0xf76f0288.toInt(),
        0x2c077f0a, 0xda0dcad0.toInt(), 0xfbb86f6c.toInt(), 0xfdc4cf00.toInt(),
        0x688a020d, 0xe676c6a6.toInt(), 0x8cd6338b.toInt(), 0x1a3c8d0e,
        0xcce8b06b.toInt(), 0x6ad0ed0b, 0xa0522717.toInt(), 0xdc71ac83.toInt(),
        0x2285db71, 0xd5b4dda6.toInt(), 0x736f8650, 0x6560306c,
        0x617ce2a6, 0xe423417e.toInt(), 0x0a40e143, 0x544e4032,
        0x88dffb2a.toInt(), 0x716c1ae0, 0x4c467a88, 0x05b23bb3,
        0xe1d0b866.toInt(), 0xbaa3dcb8.toInt(), 0xae3374d3.toInt(), 0xc3381a50.toInt(),
        0x1702f75b, 0xfe6da368.toInt(), 0xf0b4cf48.toInt(), 0x4e0ffbb8,
        0x72aad10d, 0x26c53a3d, 0xf2bce0f6.toInt(), 0xb4557581.toInt(),
        0x4a257fdd, 0x8c3182a2.toInt(), 0xab0b3b86.toInt(), 0x3d5dfb14,
        0x4f103634, 0xd37b52d7.toInt(), 0x444eff16, 0xeb0a33d1.toInt(),
        0x6ca86f6e, 0x00284ba7, 0x08387cfa, 0x5fb37586
    )

    private val random = SecureRandom()
    val processNonce: String = Base64.encodeToString(
        ByteArray(18).also(random::nextBytes),
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
    val processStartedMs: Long = System.currentTimeMillis()

    data class SignedResult(
        val url: String,
        val headers: Map<String, String>
    )

    fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    fun md5HexUpper(data: ByteArray): String =
        md5(data).joinToString("") { "%02X".format(it.toInt() and 0xff) }

    fun ttEncrypt(plainBytes: ByteArray): ByteArray {
        val rnd = ByteArray(32).also(random::nextBytes)
        val derived = sha512(sha512(rnd) + KDF_SALT)
        val inner = sha512(plainBytes) + plainBytes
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
        val encrypted = cipher.doFinal(padded)
        return TTE_MAGIC + rnd + encrypted
    }

    fun encodeQuery(values: Map<String, String>): String =
        values.entries.joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")

    fun signV5(
        baseUrl: String,
        values: Map<String, String>,
        bodyBytes: ByteArray?,
        nowMs: Long,
        field21: Int = 312,
        license: String = "646637794",
        envVersion: String = "v04.10.03-ml-android",
        envBuild: String = "v04.10.03.04-bugfix",
        branchTarget: Int = 12,
        deviceManufacturer: String = ""
    ): SignedResult {
        val ts = (nowMs / 1000L).toInt()
        val bodyMd5 = md5(bodyBytes ?: ByteArray(0))
        val cleanBase = baseUrl.substringBefore('?')
        val targetBranch = branchTarget.coerceIn(0, 15)

        for (offset in 0..1023) {
            val ticket = nowMs + offset
            val fullValues = LinkedHashMap(values)
            fullValues["_rticket"] = ticket.toString()
            val queryStr = encodeQuery(fullValues)
            val querySm3 = sm3(queryStr.toByteArray(Charsets.UTF_8))
            if ((iv(querySm3, bodyMd5, ts) and 15) != targetBranch) continue

            val f13 = hashF13(querySm3, bodyMd5, ts)
            val headers = LinkedHashMap<String, String>()
            headers["x-khronos"] = ts.toString()
            headers["x-helios"] = helios(ts, fullValues["aid"] ?: "8662", license)
            headers["x-medusa"] = medusaV5(
                querySm3 = querySm3,
                f13 = f13,
                ts = ts,
                who = fullValues,
                field21 = field21,
                license = license,
                envVersion = envVersion,
                envBuild = envBuild,
                deviceManufacturer = deviceManufacturer
            )
            if (bodyBytes != null) {
                headers["x-ss-stub"] = md5HexUpper(bodyBytes)
            }
            return SignedResult(url = "$cleanBase?$queryStr", headers = headers)
        }
        throw IllegalStateException("V5 branch $targetBranch not found within 1024 tickets")
    }

    private fun medusaV5(
        querySm3: ByteArray,
        f13: ByteArray,
        ts: Int,
        who: Map<String, String>,
        field21: Int,
        license: String,
        envVersion: String,
        envBuild: String,
        deviceManufacturer: String
    ): String {
        val aid = who["aid"] ?: "8662"
        val did = who["device_id"] ?: ""
        val versionName = who["version_name"] ?: "7.4.5.32"
        val osVersion = who["os_version"] ?: "14"
        val deviceType = who["device_type"] ?: "2311DRK48C"
        val deviceBrand = who["device_brand"]?.takeIf { it.isNotEmpty() } ?: "Redmi"
        val manufacturer = deviceManufacturer.takeIf { it.isNotEmpty() }
            ?: if (deviceBrand.equals("Redmi", ignoreCase = true)) "Xiaomi" else deviceBrand
        val channel = who["channel"] ?: "update_64"
        val flags = ByteArray(8)

        val deviceInfo = encodeProto(
            Field.SInt(1, 1L),
            Field.SInt(2, 2L),
            Field.Utf8(3, aid),
            Field.Utf8(4, did),
            Field.Utf8(5, processNonce),
            Field.Utf8(6, "!noperm!"),
            Field.Utf8(12, "Asia/Shanghai,8"),
            Field.Utf8(13, "zh_CN"),
            Field.Utf8(22, osVersion),
            Field.SInt(25, processStartedMs),
            Field.Utf8(30, deviceType),
            Field.Utf8(31, deviceBrand),
            Field.Utf8(32, deviceType),
            Field.Utf8(34, manufacturer)
        )
        val env = encodeProto(
            Field.Utf8(6, envBuild),
            Field.Utf8(8, channel),
            Field.Bytes(12, deviceInfo),
            Field.Utf8(14, versionName)
        )
        val nested = encodeProto(
            Field.SInt(1, 1L),
            Field.SInt(2, 1L),
            Field.SInt(3, 1L),
            Field.SInt(5, 1L)
        )
        val message = encodeProto(
            Field.Bytes(1, MAGIC),
            Field.SInt(2, 5L),
            Field.SInt(3, random.nextInt().toLong() and 0xffff_ffffL),
            Field.Utf8(4, aid),
            Field.Utf8(5, did),
            Field.Utf8(6, license),
            Field.Utf8(7, versionName),
            Field.Utf8(8, envVersion),
            Field.SInt(9, 0x040a0300L),
            Field.Bytes(10, flags),
            Field.SInt(12, ts.toLong()),
            Field.Bytes(13, f13),
            Field.Bytes(14, querySm3.copyOfRange(0, 6)),
            Field.Bytes(15, nested),
            Field.SInt(17, ts.toLong()),
            Field.Utf8(20, "none"),
            Field.SInt(21, field21.toLong()),
            Field.Bytes(23, env),
            Field.Utf8(
                24,
                """{"cmr":16777216,"cmr2":16777216,"un_h":11,"vpn":0,"kd":0,"dyn":"","do":1,"tk":true}"""
            )
        )

        val nonce = random.nextInt()
        val hash = sm3(SIGN_KEY + le32(nonce) + SIGN_KEY)
        val high = (nonce ushr 16) and 255
        val seed = le32((((high shl 11) or (nonce ushr 24)) xor (high ushr 5) xor high).inv())
        val transformed = (flags + xmxor(message, hash)).reversedArray()
        for (i in transformed.indices) {
            val k = seed[i.inv() and 3].toInt() and 0xff
            transformed[i] = ((transformed[i].toInt() and 0xff) xor k).toByte()
        }
        val check = 0x18000001 or
            (((querySm3[0].toInt() and 63)) shl 14) or
            (((f13[0].toInt() and 63)) shl 8)
        val packed = byteArrayOf(0xca.toByte()) +
            le32(random.nextInt()) +
            le32(check) +
            transformed +
            byteArrayOf((nonce ushr 16).toByte(), (nonce ushr 24).toByte())
        val encrypted = CarrierV5(md5(SIGN_KEY.copyOfRange(0, 16)), ts)
            .encrypt(packed, md5(SIGN_KEY.copyOfRange(16, 32)))
        val prefix = le32(5) + MAGIC
        val timeBytes = le32(ts)
        for (i in prefix.indices) {
            prefix[i] = ((prefix[i].toInt() and 0xff) xor (timeBytes[i and 3].toInt() and 0xff)).toByte()
        }
        val finalBytes = prefix +
            byteArrayOf(nonce.toByte(), (nonce ushr 8).toByte(), 0, 1) +
            encrypted
        return Base64.encodeToString(finalBytes, Base64.NO_WRAP)
    }

    private fun helios(ts: Int, aid: String, license: String): String {
        val rnd = le32(random.nextInt())
        val asciiHex = md5(rnd + aid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            .toByteArray(Charsets.UTF_8)
        val words = ArrayList<Long>(38)
        for (i in 0..3) {
            words.add(ByteBuffer.wrap(asciiHex, i * 8, 8).order(ByteOrder.LITTLE_ENDIAN).long)
        }
        val table = ArrayList<Long>(35)
        table.add(words[0])
        var b0 = words.removeAt(0)
        var b8 = words.removeAt(0)
        for (i in 0 until 34) {
            var x8 = (java.lang.Long.rotateRight(b8, 8) + b0) xor i.toLong()
            words.add(x8)
            x8 = x8 xor java.lang.Long.rotateRight(b0, 61)
            table.add(x8)
            b0 = x8
            b8 = words.removeAt(0)
        }
        val text = "$ts-$license-$aid".toByteArray(Charsets.UTF_8)
        val pad = 16 - (text.size % 16)
        val data = ByteArray(text.size + pad)
        System.arraycopy(text, 0, data, 0, text.size)
        for (i in text.size until data.size) {
            data[i] = pad.toByte()
        }
        val out = ByteArrayOutputStream(4 + data.size)
        out.write(rnd)
        val blockBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        for (at in data.indices step 16) {
            var a = ByteBuffer.wrap(data, at, 8).order(ByteOrder.LITTLE_ENDIAN).long
            var b = ByteBuffer.wrap(data, at + 8, 8).order(ByteOrder.LITTLE_ENDIAN).long
            for (i in 0 until 34) {
                b = table[i] xor (a + java.lang.Long.rotateRight(b, 8))
                a = b xor java.lang.Long.rotateRight(a, 61)
            }
            blockBuf.clear(); blockBuf.putLong(a); out.write(blockBuf.array())
            blockBuf.clear(); blockBuf.putLong(b); out.write(blockBuf.array())
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun hashF13(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray {
        val ivV1 = 0x9d4a97c2.toInt()
        val count = ivV1 + ts
        val tt = IntArray(HASH_TABLE.size) { Integer.rotateRight(HASH_TABLE[it], (count + 1) and 255) }
        val shift = (count + 2) and 7
        val rawPad = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
        val pad = ByteArray(4) { (((rawPad[it] or (rawPad[it] shl 8)) ushr shift) and 0xff).toByte() }
        val data = querySm3 + bodyMd5 + le32(ts) + pad + hexToBytes("00000000000001a0")
        val di = IntArray(data.size / 4 + 112)
        val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        for (i in 0 until data.size / 4) {
            di[i] = bb.int
        }
        for (i in 0 until 112) {
            val x = di[i + 1]
            val y = di[i + 14]
            di[data.size / 4 + i] = di[i] +
                di[i + 9] +
                (Integer.rotateLeft(x, 14) xor Integer.rotateLeft(x, 25) xor (x ushr 3)) +
                (Integer.rotateLeft(y, 13) xor Integer.rotateLeft(y, 15) xor (y ushr 10))
        }
        val initial = intArrayOf(
            0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
            984304912, 3005047866L.toInt(), 2874125293L.toInt(), 2152413264L.toInt()
        ).map { Integer.rotateRight(it, count) }.toIntArray()
        val d = initial.copyOf().toMutableList()
        for (i in 0 until 96) {
            val base = ivV1 + i
            val n1 = ((d[4] xor d[0]) and d[1]) xor d[4]
            val n2 = Integer.rotateLeft(d[1], 26) xor Integer.rotateLeft(d[1], 21) xor Integer.rotateLeft(d[1], 7)
            val n4 = di[base and 127] + n1 + n2 + tt[base and 63] + d[6]
            val n5 = Integer.rotateLeft(d[3], 30) xor Integer.rotateLeft(d[3], 19) xor Integer.rotateLeft(d[3], 10)
            val n6 = (d[3] and d[5]) or ((d[3] or d[5]) and d[2])
            val old = d[7]
            d.add(0, d.removeAt(7))
            d[7] = n5 + n6 + n4
            d[0] = old + n4
        }
        val ret = ByteArray(32)
        val outBuf = ByteBuffer.wrap(ret).order(ByteOrder.BIG_ENDIAN)
        for (i in 0..7) {
            outBuf.putInt(d[i] + initial[i])
        }
        val folded = ByteArray(16) {
            ((ret[it].toInt() and 0xff) xor (ret[it + 16].toInt() and 0xff)).toByte()
        }
        return folded + le32(sumMd5(folded) or 0x20)
    }

    private fun sumMd5(data: ByteArray): Int {
        var check = 0x20220420
        for (i in 0 until 12) {
            val b = data[i].toInt() and 0xff
            val temp = (check ushr (if (i and 1 == 0) 3 else 5)) xor check
            check = if (i and 1 == 0) b xor (check shl 7) else (b or (check shl 11)).inv()
            check = check xor temp
        }
        return (check or 4) xor 0x1000000
    }

    private fun getIv(initial: Int, data: ByteArray): Int {
        var value = initial
        for (i in data.indices) {
            val b = data[i].toInt() and 0xff
            value = if (i and 1 == 0) {
                (value ushr 4) xor value xor (value shl 6) xor b
            } else {
                ((value ushr 7) xor value xor (b or (value shl 12))).inv()
            }
        }
        return value
    }

    private fun iv(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): Int =
        getIv(getIv(getIv(0x20230928, querySm3), bodyMd5), le32(ts))

    private fun xmxor(data: ByteArray, key: ByteArray): ByteArray {
        val encoded = IntArray(data.size)
        for (i in data.indices) {
            val at = (i * 4) and 28
            val d0 = key[at].toInt() and 0xff
            val d1 = key[at + 1].toInt() and 0xff
            val v = data[i].toInt() and 0xff
            var d2 = (((v shl 4) or (v ushr 4)) and 255) + d0
            d2 = d2.inv() xor d1
            d2 = (((d2 and 255) shl 3) or ((d2 and 255) ushr 5)) and 255
            d2 = (d2 + d1) and 255
            d2 = (d2 xor d0) and 255
            encoded[data.size - i - 1] = d2.inv() and 255
        }
        val last = encoded[encoded.size - 1] xor encoded[encoded.size - 2]
        val first = encoded[0]
        encoded[0] = (last.inv() + first) and 255
        encoded[1] = ((encoded[0] xor encoded[encoded.size - 1] xor 254) + encoded[1]) and 255
        encoded[2] = (encoded[2] + ((last - first) xor (((encoded[1] shl 3) or (encoded[1] ushr 5)) and 255) xor 2)) and 255
        for (i in 0 until encoded.size - 4) {
            val temp = (((encoded[i + 2] shl 3) or (encoded[i + 2] ushr 5)) and 255) xor
                encoded[i + 1] xor (i + 3)
            encoded[i + 3] = (temp.inv() + encoded[i + 3]) and 255
        }
        encoded[encoded.size - 1] = encoded[encoded.size - 1] xor encoded[encoded.size - 2]
        var tailSum = 0
        for (i in 1 until encoded.size) tailSum += encoded[i]
        encoded[0] = ((encoded[0] xor encoded[1]) + tailSum) and 255
        return ByteArray(encoded.size) { encoded[it].toByte() }
    }

    private fun le32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    fun sm3(input: ByteArray): ByteArray {
        val paddedLen = ((input.size + 9 + 63) / 64) * 64
        val data = ByteArray(paddedLen)
        System.arraycopy(input, 0, data, 0, input.size)
        data[input.size] = 0x80.toByte()
        ByteBuffer.wrap(data, paddedLen - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(input.size.toLong() * 8L)

        val state = intArrayOf(
            0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600.toInt(),
            0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt()
        )
        val w = IntArray(68)
        val view = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        for (offset in 0 until paddedLen step 64) {
            view.position(offset)
            for (i in 0 until 16) w[i] = view.int
            for (i in 16 until 68) {
                val x = w[i - 16] xor w[i - 9] xor Integer.rotateLeft(w[i - 3], 15)
                w[i] = x xor
                    Integer.rotateLeft(x, 15) xor
                    Integer.rotateLeft(x, 23) xor
                    Integer.rotateLeft(w[i - 13], 7) xor
                    w[i - 6]
            }
            var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
            var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
            for (i in 0 until 64) {
                val a12 = Integer.rotateLeft(a, 12)
                val tConst = if (i < 16) 0x79cc4519 else 0x7a879d8a
                val s1 = Integer.rotateLeft(a12 + e + Integer.rotateLeft(tConst, i), 7)
                val s2 = s1 xor a12
                val ff = if (i < 16) (a xor b xor c) else ((a and b) or (a and c) or (b and c))
                val gg = if (i < 16) (e xor f xor g) else ((e and f) or (e.inv() and g))
                val t1 = ff + d + s2 + (w[i] xor w[i + 4])
                val t2 = gg + h + s1 + w[i]
                d = c
                c = Integer.rotateLeft(b, 9)
                b = a
                a = t1
                h = g
                g = Integer.rotateLeft(f, 19)
                f = e
                e = t2 xor Integer.rotateLeft(t2, 9) xor Integer.rotateLeft(t2, 17)
            }
            state[0] = state[0] xor a; state[1] = state[1] xor b
            state[2] = state[2] xor c; state[3] = state[3] xor d
            state[4] = state[4] xor e; state[5] = state[5] xor f
            state[6] = state[6] xor g; state[7] = state[7] xor h
        }
        val out = ByteArray(32)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        for (v in state) outBuf.putInt(v)
        return out
    }

    private class CarrierV5(key: ByteArray, timestamp: Int) {
        private val word = timestamp and 3
        private val box = V5_SBOX.copyOfRange(word * 256, (word + 1) * 256)
        private val con = arrayOf(
            intArrayOf(2, 0, 3, 1),
            intArrayOf(1, 3, 2, 0),
            intArrayOf(3, 2, 1, 0),
            intArrayOf(2, 3, 1, 0)
        )[word]
        private val order = arrayOf(
            intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
            intArrayOf(0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7),
            intArrayOf(0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7),
            intArrayOf(0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7)
        )[word]
        private val keys: Array<IntArray>

        init {
            val initial = intArrayOf(
                0xbbb5de72.toInt(), 0xd4638d5b.toInt(), 0x92a5f73b.toInt(), 0x89f8a1c9.toInt()
            )[word]
            val initBytes = ByteArray(16)
            val lb = le32(initial)
            for (i in 0 until 16) initBytes[i] = ((lb[i and 3].toInt() and 0xff) xor (key[i].toInt() and 0xff)).toByte()
            val expanded = IntArray(48)
            for (i in 0 until 16) expanded[i] = initBytes[i].toInt() and 0xff
            var rounds = 8
            for (i in 4 until 12) {
                val at = 4 * (i - 1)
                var a = expanded[at]; var b = expanded[at + 1]
                var c = expanded[at + 2]; var d = expanded[at + 3]
                if ((i and 3) == 0) {
                    val t = ((initial shr (rounds and 24)) xor box[b]) and 255
                    b = box[c]; c = box[d]; d = box[a]; a = t
                }
                rounds += 2
                expanded[at + 4] = a xor expanded[at - 12]
                expanded[at + 5] = b xor expanded[at - 11]
                expanded[at + 6] = c xor expanded[at - 10]
                expanded[at + 7] = d xor expanded[at - 9]
            }
            keys = Array(12) { expanded.copyOfRange(it * 4, it * 4 + 4) }
        }

        private fun block(value: ByteArray): ByteArray {
            val rows = Array(4) { i -> IntArray(4) { j -> value[i * 4 + j].toInt() and 0xff } }
            fun addCon(offset: Int) {
                for (i in 0..3) for (j in 0..3) rows[i][j] = rows[i][j] xor keys[offset + i][con[j]]
            }
            addCon(0)
            for (round in 1..2) {
                for (i in 0..3) for (j in 0..3) rows[i][j] = box[rows[i][j]]
                val before = Array(4) { rows[it].copyOf() }
                for (i in 0..3) rows[i] = before[con[i]].copyOf()
                val flat = IntArray(16) { rows[it / 4][it % 4] }
                for (i in 0..15) rows[i / 4][i % 4] = flat[order[i]]
                if (round == 1) {
                    for (i in 0..3) {
                        val old = rows[i].copyOf()
                        rows[i] = IntArray(4) { old[con[it]] }
                    }
                    fun xt(x: Int) = ((x shl 1) xor (if ((x and 128) != 0) 0x1b else 0)) and 255
                    for (i in 0..3) {
                        val t = rows[0][i] xor rows[1][i] xor rows[2][i] xor rows[3][i]
                        val u = rows[0][i]
                        rows[0][i] = rows[0][i] xor t xor xt(rows[0][i] xor rows[1][i])
                        rows[1][i] = rows[1][i] xor t xor xt(rows[1][i] xor rows[2][i])
                        rows[2][i] = rows[2][i] xor t xor xt(rows[2][i] xor rows[3][i])
                        rows[3][i] = rows[3][i] xor t xor xt(rows[3][i] xor u)
                    }
                }
                addCon(round * 4)
            }
            for (i in 0..3) for (j in 0..3) rows[i][j] = rows[i][j] xor keys[4 + i][j]
            return ByteArray(16) { rows[it / 4][it % 4].toByte() }
        }

        fun encrypt(source: ByteArray, iv: ByteArray): ByteArray {
            val wire = intArrayOf(6, 5, 3, 4, 2, 7, 1, 0)
            val compact = intArrayOf(1, 7, 3, 6, 2, 0, 4, 5)
            val plaintext = ByteArray(32)
            for (i in 0 until 31) for (j in 0..7) {
                val bit = ((source[i * 8 + j].toInt() and 0xff) ushr wire[j]) and 1
                plaintext[i] = ((plaintext[i].toInt() and 0xff) or (bit shl compact[j])).toByte()
            }
            plaintext[31] = 1
            val x1 = ByteArray(16) { ((plaintext[it].toInt() and 0xff) xor (iv[it].toInt() and 0xff)).toByte() }
            val first = block(x1)
            val x2 = ByteArray(16) { ((plaintext[16 + it].toInt() and 0xff) xor (first[it].toInt() and 0xff)).toByte() }
            val key = first + block(x2)
            val out = source.copyOf()
            for (i in 0 until 31) for (j in 0..7) {
                val at = i * 8 + j
                val bit = ((key[i].toInt() and 0xff) ushr compact[j]) and 1
                out[at] = (((out[at].toInt() and 0xff) and (1 shl wire[j]).inv()) or (bit shl wire[j])).toByte()
            }
            return byteArrayOf(key[key.size - 1]) + out
        }
    }

    private sealed class Field {
        class SInt(val tag: Int, val value: Long) : Field()
        class Bytes(val tag: Int, val data: ByteArray) : Field()
        class Utf8(val tag: Int, text: String) : Field() {
            val data: ByteArray = text.toByteArray(Charsets.UTF_8)
        }
    }

    private fun writeVarint(out: ByteArrayOutputStream, initial: Long) {
        var n = initial
        while (n > 127L) {
            out.write(((n and 127L) or 128L).toInt())
            n = n ushr 7
        }
        out.write(n.toInt())
    }

    private fun encodeProto(vararg fields: Field): ByteArray {
        val out = ByteArrayOutputStream()
        for (f in fields) {
            when (f) {
                is Field.SInt -> {
                    writeVarint(out, f.tag.toLong() shl 3)
                    val zigzag = if (f.value < 0L) -f.value * 2L - 1L else f.value * 2L
                    writeVarint(out, zigzag)
                }
                is Field.Bytes -> {
                    if (f.data.isNotEmpty()) {
                        writeVarint(out, (f.tag.toLong() shl 3) or 2L)
                        writeVarint(out, f.data.size.toLong())
                        out.write(f.data)
                    }
                }
                is Field.Utf8 -> {
                    if (f.data.isNotEmpty()) {
                        writeVarint(out, (f.tag.toLong() shl 3) or 2L)
                        writeVarint(out, f.data.size.toLong())
                        out.write(f.data)
                    }
                }
            }
        }
        return out.toByteArray()
    }
}
