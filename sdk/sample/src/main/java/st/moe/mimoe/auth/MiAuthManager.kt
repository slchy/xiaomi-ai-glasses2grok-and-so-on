package st.moe.mimoe.auth

import android.content.SharedPreferences
import android.util.Base64
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * 账号授权与已绑定眼镜密钥查询客户端。
 * 遵循标准 Web 协议交互实现，不依赖参考实现客户端协议分析代码。
 */
class MiAuthManager(private val preferences: SharedPreferences) {

    data class SessionTokens(
        val accountId: String,
        val cUserId: String,
        val securityKey: String,
        val serviceToken: String
    )

    data class GlassesDeviceCredential(
        val deviceId: String,
        val deviceName: String,
        val macAddress: String,
        val tokenHex: String,
        val model: String
    )

    sealed interface AuthStep {
        data class Completed(val credentials: List<GlassesDeviceCredential>) : AuthStep
        data class ChallengeRequired(val smsAvailable: Boolean, val emailAvailable: Boolean) : AuthStep
    }

    class AuthException(message: String) : Exception(message)

    private val pseudoDeviceId: String = preferences.getString(PREF_DEVICE_ID, null)
        ?: buildRandomIdentifier().also { preferences.edit().putString(PREF_DEVICE_ID, it).apply() }

    private val cookieStore = PersistentCookieJar()

    private val httpClient = OkHttpClient.Builder()
        .cookieJar(cookieStore)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val userAgent = "Android-7.1.1-1.0.0-APP/xiaomi.smarthome-$pseudoDeviceId"
            val request = chain.request().newBuilder().header("User-Agent", userAgent).build()
            chain.proceed(request)
        }
        .build()

    private var activeChallengeUrl: String? = null

    /**
     * 提交账号与密码进行登录。若触发安全挑战则返回 ChallengeRequired。
     */
    fun authenticate(account: String, secret: String): AuthStep {
        val handshake = initiateServiceLogin()
        if (handshake.has("ssecurity") && handshake.has("location")) {
            val tokens = exchangeTokens(handshake)
            return AuthStep.Completed(queryBoundGlasses(tokens))
        }

        if (account.isBlank() || secret.isEmpty()) {
            throw AuthException("账号或密码不能为空")
        }

        val passwordDigest = computeHexDigest("MD5", secret.toByteArray(Charsets.UTF_8)).uppercase()
        val form = FormBody.Builder()
            .add("sid", SERVICE_ID)
            .add("user", account.trim())
            .add("hash", passwordDigest)
            .add("callback", handshake.optString("callback"))
            .add("qs", handshake.optString("qs"))
            .add("_sign", handshake.optString("_sign"))
            .add("_json", "true")
            .build()

        val endpoint = "$PASSPORT_ORIGIN/pass/serviceLoginAuth2".toHttpUrl()
        val response = executePostJson(endpoint, form)

        val challenge = response.optString("notificationUrl")
        if (challenge.isNotEmpty()) {
            return prepareChallenge(challenge)
        }

        if (!response.has("ssecurity")) {
            val desc = response.optString("desc", response.toString())
            throw AuthException("登录鉴权未通过: $desc")
        }

        val tokens = exchangeTokens(response)
        return AuthStep.Completed(queryBoundGlasses(tokens))
    }

    /**
     * 发送二次验证码（短信或邮件）。
     */
    fun requestChallengeCode(viaEmail: Boolean = false) {
        val challenge = activeChallengeUrl ?: throw AuthException("当前无挂起的安全挑战")
        val channel = if (viaEmail) "Email" else "Phone"
        val endpoint = challenge.toHttpUrl().newBuilder().encodedPath("/identity/auth/send${channel}Ticket").build()

        val form = FormBody.Builder()
            .add("retry", "0")
            .add("icode", "")
            .add("_json", "true")
            .add("ick", cookieStore.readCookie("identity_session"))
            .build()

        val response = executePostJson(endpoint, form)
        if (response.optInt("code", -1) != 0) {
            throw AuthException("发送验证码失败: ${response.optString("desc", response.toString())}")
        }
    }

    /**
     * 验证挑战码并完成登录流程。
     */
    fun submitChallengeCode(code: String, viaEmail: Boolean = false): List<GlassesDeviceCredential> {
        val challenge = activeChallengeUrl ?: throw AuthException("当前无挂起的安全挑战")
        val channel = if (viaEmail) "Email" else "Phone"
        val flagValue = if (viaEmail) "8" else "4"

        val endpoint = challenge.toHttpUrl().newBuilder()
            .encodedPath("/identity/auth/verify$channel")
            .addQueryParameter("_flag", flagValue)
            .addQueryParameter("_json", "true")
            .build()

        val form = FormBody.Builder()
            .add("_flag", flagValue)
            .add("ticket", code.trim())
            .add("trust", "true")
            .add("_json", "true")
            .add("ick", cookieStore.readCookie("identity_session"))
            .build()

        val response = executePostJson(endpoint, form)
        val targetLocation = response.optString("location")
        if (response.optInt("code", -1) != 0 || targetLocation.isEmpty()) {
            throw AuthException("安全凭证验证未通过")
        }

        executeGet(targetLocation.toHttpUrl()).close()
        activeChallengeUrl = null

        val secondaryLogin = initiateServiceLogin()
        if (!secondaryLogin.has("ssecurity")) {
            throw AuthException("挑战后获取凭证失败")
        }

        val tokens = exchangeTokens(secondaryLogin)
        return queryBoundGlasses(tokens)
    }

    /**
     * 查询账号下绑定的智能眼镜并提取硬件加密 Token。
     */
    fun queryBoundGlasses(tokens: SessionTokens): List<GlassesDeviceCredential> {
        val payload = """{"model":"","page_size":100,"status":1}"""
        val response = executeSignedRequest(tokens, GLASSES_LIST_PATH, payload)

        if (response.optInt("code", 0) != 0) {
            throw AuthException("设备列表查询失败: ${response.optString("message")}")
        }

        val container = response.optJSONObject("result") ?: response.optJSONObject("data")
        val deviceArray = container?.optJSONArray("list") ?: return emptyList()

        val output = mutableListOf<GlassesDeviceCredential>()
        for (i in 0 until deviceArray.length()) {
            val item = deviceArray.getJSONObject(i)
            val detail = item.optJSONObject("detail") ?: JSONObject()
            val tokenHex = detail.optString("encrypt_key")
            val mac = detail.optString("mac")
            val name = item.optString("name").ifEmpty { "Xiaomi AI Glasses" }
            val model = item.optString("model")
            val did = item.optString("sid")

            if (tokenHex.isNotEmpty() || model.contains("glasses", ignoreCase = true)) {
                output.add(
                    GlassesDeviceCredential(
                        deviceId = did,
                        deviceName = name,
                        macAddress = mac,
                        tokenHex = tokenHex,
                        model = model
                    )
                )
            }
        }
        return output
    }

    private fun initiateServiceLogin(): JSONObject {
        val url = "$PASSPORT_ORIGIN/pass/serviceLogin".toHttpUrl().newBuilder()
            .addQueryParameter("sid", SERVICE_ID)
            .addQueryParameter("_json", "true")
            .build()
        return executeGetJson(url)
    }

    private fun prepareChallenge(url: String): AuthStep.ChallengeRequired {
        val htmlContent = executeGet(url.toHttpUrl()).body?.string().orEmpty()
        val supportsEmail = htmlContent.contains("sendEmailTicket")
        val supportsSms = htmlContent.contains("sendPhoneTicket")
        activeChallengeUrl = url
        return AuthStep.ChallengeRequired(smsAvailable = supportsSms, emailAvailable = supportsEmail)
    }

    private fun exchangeTokens(response: JSONObject): SessionTokens {
        val locationUrl = response.getString("location")
        executeGet(locationUrl.toHttpUrl()).close()

        val securityKey = response.getString("ssecurity")
        val userId = response.optString("userId").ifEmpty { cookieStore.readCookie("userId") }
        val cUserId = response.optString("cUserId").ifEmpty { cookieStore.readCookie("cUserId") }
        val serviceToken = cookieStore.readCookie("serviceToken")

        return SessionTokens(
            accountId = userId,
            cUserId = cUserId,
            securityKey = securityKey,
            serviceToken = serviceToken
        )
    }

    private fun executeSignedRequest(tokens: SessionTokens, path: String, payload: String): JSONObject {
        val randomNonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val epochMinutes = (System.currentTimeMillis() / 60000).toInt()
        val timeNonce = byteArrayOf(
            (epochMinutes shr 24).toByte(),
            (epochMinutes shr 16).toByte(),
            (epochMinutes shr 8).toByte(),
            epochMinutes.toByte()
        )
        val nonceRaw = randomNonce + timeNonce

        val securityBytes = Base64.decode(tokens.securityKey, Base64.DEFAULT)
        val signedNonce = computeHash("SHA-256", securityBytes + nonceRaw)
        val cipherKey = computeHash("SHA-256", signedNonce)

        val cipher = Arc4StreamCipher(cipherKey)
        val encryptedPayload = cipher.process(payload.toByteArray(Charsets.UTF_8))
        val payloadBase64 = Base64.encodeToString(encryptedPayload, Base64.NO_WRAP)

        val form = FormBody.Builder().add("data", payloadBase64).build()
        val paramMap = mapOf("data" to payloadBase64)

        val signatureBytes = computeRequestSignature("POST", path, paramMap, Base64.encodeToString(signedNonce, Base64.NO_WRAP))
        val signatureBase64 = Base64.encodeToString(signatureBytes, Base64.NO_WRAP)

        val targetUrl = (IOT_SERVICE_ORIGIN + path).toHttpUrl().newBuilder()
            .addQueryParameter("_nonce", Base64.encodeToString(nonceRaw, Base64.NO_WRAP))
            .addQueryParameter("signature", signatureBase64)
            .build()

        val request = Request.Builder()
            .url(targetUrl)
            .post(form)
            .header("Cookie", "userId=${tokens.accountId}; cUserId=${tokens.cUserId}; serviceToken=${tokens.serviceToken}")
            .header("X-XIAOMI-PROTOC-FLAG", "1")
            .build()

        val httpResponse = httpClient.newCall(request).execute()
        val responseBytes = httpResponse.body?.bytes() ?: byteArrayOf()
        if (!httpResponse.isSuccessful) {
            throw AuthException("接口请求失败 HTTP ${httpResponse.code}")
        }

        val decryptedText = cipher.process(responseBytes).toString(Charsets.UTF_8)
        return JSONObject(decryptedText)
    }

    private fun computeRequestSignature(method: String, path: String, params: Map<String, String>, nonceB64: String): ByteArray {
        val sortedParams = params.toSortedMap().map { (k, v) -> "$k=$v" }
        val rawSignatureString = (listOf(method.uppercase(), path) + sortedParams + nonceB64).joinToString("&")
        return computeHash("SHA-1", rawSignatureString.toByteArray(Charsets.UTF_8))
    }

    private fun executeGet(url: HttpUrl): Response = httpClient.newCall(Request.Builder().url(url).get().build()).execute()

    private fun executeGetJson(url: HttpUrl): JSONObject = stripSecurityPrefix(executeGet(url).body?.string().orEmpty())

    private fun executePostJson(url: HttpUrl, form: FormBody): JSONObject {
        val response = httpClient.newCall(Request.Builder().url(url).post(form).build()).execute()
        return stripSecurityPrefix(response.body?.string().orEmpty())
    }

    private fun stripSecurityPrefix(rawJson: String): JSONObject {
        val clean = if (rawJson.startsWith("&&&START&&&")) {
            rawJson.substring("&&&START&&&".length).trim()
        } else {
            rawJson.trim()
        }
        return JSONObject(clean)
    }

    private fun computeHash(algorithm: String, data: ByteArray): ByteArray =
        MessageDigest.getInstance(algorithm).digest(data)

    private fun computeHexDigest(algorithm: String, data: ByteArray): String =
        computeHash(algorithm, data).joinToString("") { "%02x".format(it) }

    private fun buildRandomIdentifier(): String {
        val alphabet = "0123456789ABCDEF"
        val rnd = SecureRandom()
        return (1..16).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
    }

    /**
     * RC4 流式加解密，初始化时丢弃前 1024 字节以增强抗相关性（同 WSecurity 规范）。
     */
    class Arc4StreamCipher(key: ByteArray) {
        private val state = IntArray(256) { it }
        private var x = 0
        private var y = 0

        init {
            var j = 0
            for (i in 0 until 256) {
                j = (j + state[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
                val tmp = state[i]
                state[i] = state[j]
                state[j] = tmp
            }
            // 丢弃前 1024 字节 keystream
            process(ByteArray(1024))
        }

        fun process(input: ByteArray): ByteArray {
            val output = ByteArray(input.size)
            for (index in input.indices) {
                x = (x + 1) and 0xFF
                y = (y + state[x]) and 0xFF
                val tmp = state[x]
                state[x] = state[y]
                state[y] = tmp
                val keyByte = state[(state[x] + state[y]) and 0xFF]
                output[index] = (input[index].toInt() xor keyByte).toByte()
            }
            return output
        }
    }

    private inner class PersistentCookieJar : CookieJar {
        private val cookies = mutableListOf<Cookie>()

        init {
            preferences.getString(PREF_SAVED_COOKIES, null)?.split(";")?.forEach { token ->
                val parts = token.split("=", limit = 2)
                if (parts.size == 2) {
                    cookies.add(
                        Cookie.Builder()
                            .domain("xiaomi.com")
                            .path("/")
                            .name(parts[0].trim())
                            .value(parts[1].trim())
                            .build()
                    )
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(cookies) { cookies.toList() }

        override fun saveFromResponse(url: HttpUrl, newCookies: List<Cookie>) = synchronized(cookies) {
            cookies.removeAll { existing -> newCookies.any { it.name == existing.name } }
            cookies.addAll(newCookies)
            preferences.edit().putString(
                PREF_SAVED_COOKIES,
                cookies.joinToString(";") { "${it.name}=${it.value}" }
            ).apply()
        }

        fun readCookie(name: String): String = synchronized(cookies) {
            cookies.find { it.name == name }?.value.orEmpty()
        }
    }

    companion object {
        const val SERVICE_ID = "health-glasses"
        const val IOT_SERVICE_ORIGIN = "https://hlth.io.mi.com"
        const val GLASSES_LIST_PATH = "/glasses/source/get_source_list"
        private const val PASSPORT_ORIGIN = "https://account.xiaomi.com"
        private const val PREF_SAVED_COOKIES = "auth_cookie_cache"
        private const val PREF_DEVICE_ID = "auth_device_identifier"
    }
}
