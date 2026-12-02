package com.luobo.fanqie.patch

import android.util.Base64
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object FanqiePatchCrypto {

    private val RNG = SecureRandom()
    private val TAG_REGEX = Regex("""<[^>]+>""")
    private val STYLE_REGEX = Regex("""<style[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HEAD_REGEX = Regex("""<head[^>]*>.*?</head>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val H1_REGEX = Regex("""<h1[^>]*>(.*?)</h1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val P_REGEX = Regex("""<p(?:\s[^>]*)?>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val BLK_REGEX = Regex("""<blk(?:\s[^>]*)?>(.*?)</blk>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HORIZONTAL_WS_REGEX = Regex("""[ \t\r\f\u000B\u00a0]+""")
    private val ENTITY_NUMERIC_HEX_REGEX = Regex("""&#x([0-9a-fA-F]{1,6});""")
    private val ENTITY_NUMERIC_DEC_REGEX = Regex("""&#(\d{1,7});""")
    private val CHAPTER_PREFIX_REGEX = Regex("""^第[零一二两三四五六七八九十百千万0-9]+[章节回集卷]\s*""")

    fun decodeBase64(b64: String): ByteArray {
        val norm = b64.trim().replace('-', '+').replace('_', '/')
        val pad = norm.padEnd((norm.length + 3) / 4 * 4, '=')
        return Base64.decode(pad, Base64.DEFAULT)
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length: ${clean.length}" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, cipherText: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(cipherText)
    }

    fun gunzipIfNeeded(bytes: ByteArray): ByteArray {
        if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
        return GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
    }

    fun reverseDeviceIdBytes(deviceId: String): ByteArray {
        val numeric = BigInteger(deviceId.trim())
        require(numeric > BigInteger.ZERO) { "Non-positive device_id" }
        val paddedHex = numeric.toString(16).padStart(32, '0')
        val reversed = StringBuilder(paddedHex.length)
        var i = paddedHex.length
        while (i > 0) {
            reversed.append(paddedHex, i - 2, i)
            i -= 2
        }
        return hexToBytes(reversed.toString()).copyOfRange(0, 8)
    }

    fun buildRegisterKeyContent(deviceId: String, staticKeyBase64: String): String {
        val staticKey = decodeBase64(staticKeyBase64)
        val iv = randomAlphaNum16().toByteArray(StandardCharsets.US_ASCII)
        val enc = aesCbcEncrypt(staticKey, iv, reverseDeviceIdBytes(deviceId))
        return encodeBase64(iv + enc)
    }

    fun decryptRegisterKeyResponse(responseKeyBase64: String, staticKeyBase64: String): ByteArray {
        val staticKey = decodeBase64(staticKeyBase64)
        val raw = decodeBase64(responseKeyBase64)
        require(raw.size > 16) { "registerkey response payload too short" }
        return aesCbcDecrypt(staticKey, raw.copyOfRange(0, 16), raw.copyOfRange(16, raw.size))
    }

    fun decryptPrimaryChapterContent(
        contentBase64: String,
        v1Key: ByteArray,
        compressStatus: Int
    ): String {
        val raw = decodeBase64(contentBase64)
        require(raw.size > 16) { "encrypted chapter payload too short" }
        val plain = aesCbcDecrypt(v1Key, raw.copyOfRange(0, 16), raw.copyOfRange(16, raw.size))
        val unzipped = if (compressStatus == 1) gunzipIfNeeded(plain) else plain
        return String(unzipped, StandardCharsets.UTF_8)
    }

    class Dh3071Handshake(
        primeDecimal: String,
        private val staticKeyBase64: String
    ) {
        private val prime = BigInteger(primeDecimal.trim(), 10)
        private val subOrder = prime.subtract(BigInteger.ONE).shiftRight(1)
        private val secretExp = BigInteger(1, ByteArray(32).also { RNG.nextBytes(it) })

        fun createClientHeaderY(): String {
            val publicVal = BigInteger.valueOf(2L).modPow(secretExp, prime)
            val aBytes = publicVal.toByteArray()
            val iv = ByteArray(16).also { RNG.nextBytes(it) }
            val enc = aesCbcEncrypt(decodeBase64(staticKeyBase64), iv, aBytes)
            return encodeBase64(iv + enc)
        }

        fun decryptContent(serverYBase64: String, contentBase64: String): String {
            val serverY = BigInteger(1, decodeBase64(serverYBase64))
            validatePeerPublicValue(serverY, prime, subOrder)
            val shared = toUnsignedBigEndian(serverY.modPow(secretExp, prime))
            require(shared.size >= 32) { "DH shared secret too short: ${shared.size}" }
            val raw = decodeBase64(contentBase64)
            require(raw.size > 16) { "DH encrypted content too short" }
            val plain = aesCbcDecrypt(shared.copyOfRange(0, 32), raw.copyOfRange(0, 16), raw.copyOfRange(16, raw.size))
            return String(gunzipIfNeeded(plain), StandardCharsets.UTF_8)
        }
    }

    class Cm3072Handshake(
        primeHex: String,
        private val staticKeyBase64: String
    ) {
        private val prime = BigInteger(primeHex.trim(), 16)
        private val subOrder = prime.subtract(BigInteger.ONE).shiftRight(1)
        private val pMinusOne = prime.subtract(BigInteger.ONE)
        private val secretExp = BigInteger(1, ByteArray(32).also { RNG.nextBytes(it) }).mod(pMinusOne)

        fun createClientHandshakeKey(): String {
            val pubBytes = toUnsignedBigEndian(BigInteger.valueOf(2L).modPow(secretExp, prime))
            val iv = ByteArray(16).also { RNG.nextBytes(it) }
            val enc = aesCbcEncrypt(decodeBase64(staticKeyBase64), iv, pubBytes)
            return encodeBase64(iv + enc)
        }

        fun decryptChapterContent(serverKeyBase64: String, contentBase64: String, compressStatus: Int = 0): String {
            val serverPub = BigInteger(1, decodeBase64(serverKeyBase64))
            validatePeerPublicValue(serverPub, prime, subOrder)
            val shared = toUnsignedBigEndian(serverPub.modPow(secretExp, prime))
            require(shared.size >= 32) { "CM shared secret too short: ${shared.size}" }
            val raw = decodeBase64(contentBase64)
            require(raw.size > 16) { "CM encrypted content too short" }
            val plain = aesCbcDecrypt(shared.copyOfRange(0, 32), raw.copyOfRange(0, 16), raw.copyOfRange(16, raw.size))
            return String(if (compressStatus == 1) gunzipIfNeeded(plain) else plain, StandardCharsets.UTF_8)
        }
    }

    fun extractPlainTextFromXhtml(rawBody: String, expectedChapterTitle: String = ""): Pair<String, String> {
        if (rawBody.isBlank()) return "" to ""
        var cleaned = STYLE_REGEX.replace(rawBody, "")
        cleaned = HEAD_REGEX.replace(cleaned, "")
        val headingTitle = H1_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { cleanFragment(it) }.orEmpty()
        cleaned = H1_REGEX.replace(cleaned, "")

        val paragraphs = ArrayList<String>(48)
        for (match in P_REGEX.findAll(cleaned)) {
            val text = cleanFragment(match.groupValues[1])
            if (text.isNotEmpty()) paragraphs.add(text)
        }
        if (paragraphs.isEmpty()) {
            for (match in BLK_REGEX.findAll(cleaned)) {
                val text = cleanFragment(match.groupValues[1])
                if (text.isNotEmpty() && text != headingTitle) paragraphs.add(text)
            }
        }
        if (paragraphs.isEmpty()) {
            val fallback = cleanFragment(cleaned)
            if (fallback.isNotEmpty()) {
                fallback.split('\n').forEach { line ->
                    val t = line.trim()
                    if (t.isNotEmpty()) paragraphs.add(t)
                }
            }
        }
        if (paragraphs.isNotEmpty()) {
            val firstNorm = normalizeTitleForCompare(paragraphs.first())
            val titleCandidates = listOf(headingTitle, expectedChapterTitle)
                .map(::normalizeTitleForCompare).filter { it.isNotEmpty() }
            if (firstNorm.isNotEmpty() && titleCandidates.any { firstNorm == it }) {
                paragraphs.removeAt(0)
            }
        }
        return headingTitle.ifEmpty { expectedChapterTitle } to paragraphs.joinToString("\n")
    }

    private fun cleanFragment(fragment: String): String {
        var text = BR_REGEX.replace(fragment, " ")
        text = TAG_REGEX.replace(text, "")
        text = unescapeHtmlEntities(text)
            .replace("\u200b", "").replace("\u200c", "").replace("\u200d", "").replace("\ufeff", "").replace('\u3000', ' ')
        return HORIZONTAL_WS_REGEX.replace(text, " ").trim()
    }

    private fun unescapeHtmlEntities(text: String): String {
        if ('&' !in text) return text
        var out = text.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&#39;", "'").replace("&mdash;", "—").replace("&hellip;", "…")
        out = ENTITY_NUMERIC_DEC_REGEX.replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && cp in 1..0x10FFFF) String(Character.toChars(cp)) else m.value
        }
        out = ENTITY_NUMERIC_HEX_REGEX.replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 1..0x10FFFF) String(Character.toChars(cp)) else m.value
        }
        return out
    }

    private fun normalizeTitleForCompare(raw: String): String {
        val noWs = raw.replace(Regex("""\s+"""), "")
        return CHAPTER_PREFIX_REGEX.replace(noWs, "").ifEmpty { noWs }
    }

    private fun validatePeerPublicValue(y: BigInteger, p: BigInteger, q: BigInteger) {
        require(y > BigInteger.ONE && y < p.subtract(BigInteger.ONE)) { "Peer DH/CM value out of range" }
        require(y.modPow(q, p) == BigInteger.ONE) { "Peer DH/CM value failed subgroup check" }
    }

    private fun toUnsignedBigEndian(n: BigInteger): ByteArray {
        val raw = n.toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }

    private fun randomAlphaNum16(): String {
        val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        return buildString(16) {
            repeat(16) { append(alphabet[RNG.nextInt(alphabet.length)]) }
        }
    }
}
