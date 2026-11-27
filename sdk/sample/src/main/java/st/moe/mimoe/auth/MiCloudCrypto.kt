package st.moe.mimoe.auth

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.security.MessageDigest
import java.util.Locale

/**
 * 一次密钥派生对应一个请求方向的 RC4 流。
 *
 * 构造时完成标准 KSA 并丢弃前 1024 字节密钥流。每次密钥派生后只创建一个实例，
 * 用于整次请求的加密；解密响应必须用同一密钥新建独立实例，绝不能复用加密实例，
 * 否则密钥流位置错位会导致明文损坏。
 */
class Rc4Drop1024(key: ByteArray) {

    private val s = IntArray(256) { it }
    private var x = 0
    private var y = 0

    init {
        require(key.isNotEmpty()) { "RC4 密钥不能为空" }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        crypt(ByteArray(1024))
    }

    fun crypt(input: ByteArray): ByteArray {
        val output = ByteArray(input.size)
        for (index in input.indices) {
            x = (x + 1) and 0xFF
            y = (y + s[x]) and 0xFF
            val tmp = s[x]
            s[x] = s[y]
            s[y] = tmp
            val keyByte = s[(s[x] + s[y]) and 0xFF]
            output[index] = (input[index].toInt() xor keyByte).toByte()
        }
        return output
    }
}

/**
 * 云端接口使用的签名、流加密与字段解码工具。
 *
 * 仅依赖 JVM 标准库与 okio，不引用任何 Android 平台类型，便于在纯 JVM 单测中验证。
 */
object MiCloudCrypto {

    data class SignedRequest(
        val formFields: Map<String, String>,
        val signedKey: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SignedRequest) return false
            return formFields == other.formFields && signedKey.contentEquals(other.signedKey)
        }

        override fun hashCode(): Int = 31 * formFields.hashCode() + signedKey.contentHashCode()

        override fun toString(): String =
            "SignedRequest(formFields=$formFields, signedKey=<redacted>)"
    }

    fun b64e(bytes: ByteArray): String = bytes.toByteString().base64()

    fun b64d(text: String): ByteArray? {
        val cleaned = StringBuilder(text.length)
        for (ch in text) {
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\u000B' || ch == '\u000C') continue
            cleaned.append(ch)
        }
        if (cleaned.isEmpty()) return ByteArray(0)

        var normalized = cleaned.toString()
        val rem = normalized.length % 4
        // 合法 Base64 的长度不可能余 1；余 2/3 只可能是省略了尾部 '=' 的输入。
        if (rem == 1) return null
        if (rem != 0) normalized += "=".repeat(4 - rem)

        val decoded = try {
            normalized.decodeBase64()
        } catch (e: IllegalArgumentException) {
            null
        } ?: return null
        return decoded.toByteArray()
    }

    fun buildNonce(random8: ByteArray, nowMs: Long, offsetMs: Long = 0L): ByteArray {
        require(random8.size == 8) { "随机数必须为 8 字节" }
        val nowMin = Math.floorDiv(nowMs + offsetMs, 60_000L).toInt()
        val nonce = ByteArray(12)
        random8.copyInto(nonce, 0)
        nonce[8] = (nowMin ushr 24).toByte()
        nonce[9] = (nowMin ushr 16).toByte()
        nonce[10] = (nowMin ushr 8).toByte()
        nonce[11] = nowMin.toByte()
        return nonce
    }

    fun deriveSignedKey(ssecurityB64: String, nonce: ByteArray): ByteArray {
        val securityBytes = b64d(ssecurityB64) ?: throw IllegalArgumentException("无效的 ssecurity Base64")
        require(nonce.size == 12) { "nonce 必须为 12 字节" }
        return sha256(securityBytes + nonce)
    }

    fun sign(method: String, path: String, params: Map<String, String>, keyStr: String): ByteArray {
        val parts = ArrayList<String>(params.size + 3)
        parts.add(method.uppercase(Locale.US))
        parts.add(path)
        for (key in params.keys.sorted()) {
            parts.add("$key=${params.getValue(key)}")
        }
        parts.add(keyStr)
        return sha1(parts.joinToString("&").toByteArray(Charsets.UTF_8))
    }

    fun buildSignedForm(
        method: String,
        path: String,
        rawParams: Map<String, String>,
        ssecurityB64: String,
        nonce: ByteArray,
    ): SignedRequest {
        val params = LinkedHashMap<String, String>()
        for ((key, value) in rawParams) {
            if (key.isEmpty() || value.isEmpty()) continue
            params[key] = value
        }

        val signed = deriveSignedKey(ssecurityB64, nonce)
        val keyStr = b64e(signed)
        params["rc4_hash__"] = b64e(sign(method, path, params, keyStr))

        // 单次请求只创建一个加密实例；按字典序连续加密所有字段，
        // 保证 keystream 的分配顺序与参考实现（sortedMapOf）完全一致，不依赖调用方传入顺序。
        val rc4 = Rc4Drop1024(signed)
        val encrypted = LinkedHashMap<String, String>(params.size + 2)
        for (key in params.keys.sorted()) {
            encrypted[key] = b64e(rc4.crypt(params.getValue(key).toByteArray(Charsets.UTF_8)))
        }

        encrypted["signature"] = b64e(sign(method, path, encrypted, keyStr))
        encrypted["_nonce"] = b64e(nonce)
        return SignedRequest(formFields = encrypted, signedKey = signed)
    }

    fun decryptResponse(signedKey: ByteArray, bodyBase64: String): String {
        val cleaned = bodyBase64.trim()
        if (cleaned.isEmpty()) throw IllegalArgumentException("响应不是合法 Base64")
        val cipherBytes = b64d(cleaned) ?: throw IllegalArgumentException("响应不是合法 Base64")
        if (cipherBytes.isEmpty()) throw IllegalArgumentException("响应不是合法 Base64")
        // 解密必须新建实例，绝不复用加密端的密钥流位置。
        val rc4 = Rc4Drop1024(signedKey)
        return String(rc4.crypt(cipherBytes), Charsets.UTF_8)
    }

    fun decodeEncryptKey(raw: String): ByteArray {
        val text = raw.trim()
        if (text.isEmpty()) return ByteArray(0)

        val fromBase64 = b64d(text)
        if (fromBase64 != null && fromBase64.size == 16) return fromBase64

        val hex = text.replace(" ", "").replace(":", "")
        if (hex.length == 32) {
            val fromHex = hexToBytesOrNull(hex)
            if (fromHex != null) return fromHex
        }
        return ByteArray(0)
    }

    fun decodeOptionalBase64(raw: String): ByteArray =
        if (raw.isBlank()) ByteArray(0) else b64d(raw) ?: ByteArray(0)

    fun stripJsonPrefix(raw: String, prefix: String = "&&&START&&&"): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(prefix)) return trimmed
        return trimmed.substring(prefix.length).trim()
    }

    fun md5HexUpper(password: String): String =
        bytesToHexLower(MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8)))
            .uppercase(Locale.US)

    fun redactSecret(secret: String): String =
        if (secret.isEmpty()) "(empty)" else "${secret.take(4)}...(len=${secret.length})"

    fun bytesToHexLower(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    private fun hexToBytesOrNull(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(text[i * 2])
            val lo = hexDigit(text[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun sha1(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(data)

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private const val HEX_DIGITS = "0123456789abcdef"
}
