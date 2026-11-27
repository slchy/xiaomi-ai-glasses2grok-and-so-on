package st.moe.mimoe.auth

import android.content.SharedPreferences
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import st.moe.mimoe.auth.MiniJson.arr
import st.moe.mimoe.auth.MiniJson.boolOrNull
import st.moe.mimoe.auth.MiniJson.intOrNull
import st.moe.mimoe.auth.MiniJson.longOrNull
import st.moe.mimoe.auth.MiniJson.obj
import st.moe.mimoe.auth.MiniJson.str
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

data class Auth(
    val userId: String,
    val cUserId: String,
    val ssecurity: String,
    val serviceToken: String,
) {
    override fun toString(): String =
        "Auth(userId=$userId, cUserId=$cUserId, ssecurity=${MiCloudCrypto.redactSecret(ssecurity)}, serviceToken=${MiCloudCrypto.redactSecret(serviceToken)})"
}

data class GlassesCredential(
    val did: String,
    val model: String,
    val name: String,
    val mac: String,
    val tokenKey: ByteArray, // 期望 16 字节
    val irKey: ByteArray,
) {
    val hasValidToken: Boolean get() = tokenKey.size == 16
    val tokenHex: String get() = if (tokenKey.size == 16) MiCloudCrypto.bytesToHexLower(tokenKey) else ""

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GlassesCredential) return false
        return did == other.did &&
            model == other.model &&
            name == other.name &&
            mac == other.mac &&
            tokenKey.contentEquals(other.tokenKey) &&
            irKey.contentEquals(other.irKey)
    }

    override fun hashCode(): Int {
        var result = did.hashCode()
        result = 31 * result + model.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + mac.hashCode()
        result = 31 * result + tokenKey.contentHashCode()
        result = 31 * result + irKey.contentHashCode()
        return result
    }

    override fun toString(): String =
        "GlassesCredential(did=$did, model=$model, name=$name, mac=$mac, tokenKey=${MiCloudCrypto.redactSecret(tokenHex)}, irKeyLen=${irKey.size})"
}

sealed interface LoginResult {
    data class Done(val auth: Auth) : LoginResult
    data class NeedsCode(val email: Boolean, val sms: Boolean) : LoginResult
}

enum class AuthErrorKind {
    AUTH_REJECTED,
    CHALLENGE_REQUIRED,
    NETWORK,
    DECRYPT_FAILED,
    NO_DEVICE,
}

class AuthException(
    val kind: AuthErrorKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal interface AuthStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

private class SharedPreferencesAuthStore(private val prefs: SharedPreferences) : AuthStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * 账号登录与云端已绑定设备查询客户端。
 *
 * 登录流程走账号服务的 Web 接口契约；设备列表接口使用 RC4 签名请求。
 * Cookie 持久化在独立的存储层中，设备标识与 Cookie 分离保存，登出只清 Cookie。
 */
class MiAuthManager internal constructor(
    private val store: AuthStore,
    private val accountOrigin: String = ACCOUNT_ORIGIN,
    private val iotOrigin: String = IOT_ORIGIN,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {

    constructor(preferences: SharedPreferences) : this(SharedPreferencesAuthStore(preferences))

    private val deviceId: String = resolveDeviceId(store, random)

    private val userAgent: String =
        "Android-7.1.1-1.0.0-ONEPLUS A3010-136-${deviceId} APP/xiaomi.smarthome APPV/62830"

    private val cookieStore: PersistentXiaomiCookieJar =
        PersistentXiaomiCookieJar(store, clockMs, accountOrigin.toHttpUrl().host, deviceId)

    private val accountClient: OkHttpClient = createHttpClient(cookieStore, userAgent)

    private val iotClient: OkHttpClient = createHttpClient(CookieJar.NO_COOKIES, userAgent)

    @Volatile
    private var pendingChallengeContext: String? = null

    fun login(account: String, password: String): LoginResult {
        val handshake = initiateServiceLogin()
        if (handshake.str("ssecurity").isNotEmpty() && handshake.str("location").isNotEmpty()) {
            pendingChallengeContext = null
            return LoginResult.Done(completeLogin(handshake))
        }

        if (account.isBlank() || password.isEmpty()) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, "账号或密码不能为空")
        }

        val form = FormBody.Builder()
            .add("sid", SID)
            .add("user", account.trim())
            .add("hash", MiCloudCrypto.md5HexUpper(password))
            .add("callback", handshake.str("callback"))
            .add("qs", handshake.str("qs"))
            .add("_sign", handshake.str("_sign"))
            .add("_json", "true")
            .build()

        val response = parseJson(executeAccountPost("$accountOrigin/pass/serviceLoginAuth2".toHttpUrl(), form))

        val notificationUrl = response.str("notificationUrl")
        if (notificationUrl.isNotEmpty()) {
            return prepareChallenge(notificationUrl)
        }

        val code = response.intOrNull("code")
        if (response.str("ssecurity").isEmpty() ||
            response.str("location").isEmpty() ||
            (code != null && code != 0)
        ) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, response.str("desc").ifEmpty { "登录未通过" })
        }

        pendingChallengeContext = null
        return LoginResult.Done(completeLogin(response))
    }

    fun requestChallengeCode(viaEmail: Boolean) {
        val context = pendingChallengeContext
            ?: throw AuthException(AuthErrorKind.CHALLENGE_REQUIRED, "当前无挂起的二次验证")

        val channel = if (viaEmail) "Email" else "Phone"
        val url = identityUrl("/identity/auth/send${channel}Ticket", context)

        val form = FormBody.Builder()
            .add("retry", "0")
            .add("icode", "")
            .add("_json", "true")
            .add("ick", cookieStore.readAnyCookie("identity_session"))
            .build()

        val response = parseJson(executeAccountPost(url, form))
        val code = response.intOrNull("code")
        if (code != null && code != 0) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, "发送验证码失败：${response.str("desc")}")
        }
    }

    fun verifyChallengeCode(code: String, viaEmail: Boolean): Auth {
        val context = pendingChallengeContext
            ?: throw AuthException(AuthErrorKind.CHALLENGE_REQUIRED, "当前无挂起的二次验证")

        val channel = if (viaEmail) "Email" else "Phone"
        val flag = if (viaEmail) "8" else "4"
        val url = identityUrl(
            "/identity/auth/verify$channel",
            context,
            extraParams = linkedMapOf("_flag" to flag, "_json" to "true"),
        )

        val form = FormBody.Builder()
            .add("_flag", flag)
            .add("ticket", code.trim())
            .add("trust", "true")
            .add("_json", "true")
            .add("ick", cookieStore.readAnyCookie("identity_session"))
            .build()

        val response = parseJson(executeAccountPost(url, form))
        val location = response.str("location")
        val resultCode = response.intOrNull("code")
        if ((resultCode != null && resultCode != 0) || location.isEmpty()) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, response.str("desc").ifEmpty { "验证码校验失败" })
        }

        val resolved = accountOrigin.toHttpUrl().resolve(location)
            ?: throw AuthException(AuthErrorKind.AUTH_REJECTED, "验证跳转地址无效")
        consumeGet(resolved)
        pendingChallengeContext = null

        val secondary = initiateServiceLogin()
        if (secondary.str("ssecurity").isEmpty() || secondary.str("location").isEmpty()) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, "验证通过后未能获取登录会话")
        }
        return completeLogin(secondary)
    }

    /**
     * 二次验证（identity）接口的公共查询参数。
     *
     * `sid` 与 `context` 必须来自真实的挂起会话，缺一不可；`extraParams` 用于追加
     * 各端点专有的参数（如 `_flag`）。
     */
    private fun identityUrl(
        path: String,
        context: String,
        extraParams: Map<String, String> = emptyMap(),
    ): HttpUrl {
        val builder = "$accountOrigin$path".toHttpUrl().newBuilder()
        for ((key, value) in extraParams) {
            builder.addQueryParameter(key, value)
        }
        return builder
            .addQueryParameter("_dc", clockMs().toString())
            .addQueryParameter("sid", SID)
            .addQueryParameter("context", context)
            .addQueryParameter("mask", "0")
            .addQueryParameter("_locale", "en_US")
            .build()
    }

    fun fetchGlasses(auth: Auth, offsetMs: Long = 0L): List<GlassesCredential> {
        val randomBytes = ByteArray(8).also { random.nextBytes(it) }
        val nonce = MiCloudCrypto.buildNonce(randomBytes, clockMs(), offsetMs)
        val signed = MiCloudCrypto.buildSignedForm(
            method = "POST",
            path = LIST_PATH,
            rawParams = mapOf("data" to LIST_PAYLOAD),
            ssecurityB64 = auth.ssecurity,
            nonce = nonce,
        )

        val formBuilder = FormBody.Builder()
        for ((key, value) in signed.formFields) {
            formBuilder.add(key, value)
        }

        val request = Request.Builder()
            .url("$iotOrigin$LIST_PATH".toHttpUrl())
            .header(
                "Cookie",
                "serviceToken=${auth.serviceToken}; userId=${auth.userId}; cUserId=${auth.cUserId}; " +
                    "auth_key=$AUTH_KEY_COOKIE; locale=$DEFAULT_LOCALE",
            )
            .post(formBuilder.build())
            .build()

        val rawBody = try {
            iotClient.newCall(request).execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 ->
                        throw AuthException(AuthErrorKind.AUTH_REJECTED, "云端鉴权已失效（HTTP ${response.code}）")
                    !response.isSuccessful ->
                        throw AuthException(AuthErrorKind.NETWORK, "设备列表接口异常（HTTP ${response.code}）")
                    else -> response.body?.bytes() ?: ByteArray(0)
                }
            }
        } catch (e: IOException) {
            throw networkFailure(e)
        }

        val json = try {
            val plaintext = MiCloudCrypto.decryptResponse(signed.signedKey, String(rawBody, Charsets.UTF_8))
            MiniJson.parseObject(plaintext)
        } catch (e: IllegalArgumentException) {
            throw AuthException(AuthErrorKind.DECRYPT_FAILED, "设备列表响应解密失败（未重试）", e)
        }

        val code = json.intOrNull("code")
        if (code != null && code != 0) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, "设备列表查询失败：${json.str("message")}")
        }

        val container = json.obj("result") ?: json.obj("data")
        val items = container?.arr("list") ?: return emptyList()

        val credentials = ArrayList<GlassesCredential>(items.size)
        for (item in items) {
            if (item !is Map<*, *>) continue
            @Suppress("UNCHECKED_CAST")
            val entry = item as Map<String, Any?>
            val detail = entry.obj("detail") ?: emptyMap()
            credentials.add(
                GlassesCredential(
                    did = entry.str("sid"),
                    model = entry.str("model"),
                    name = entry.str("name"),
                    mac = detail.str("mac"),
                    tokenKey = MiCloudCrypto.decodeEncryptKey(detail.str("encrypt_key")),
                    irKey = MiCloudCrypto.decodeOptionalBase64(detail.str("irq_key")),
                ),
            )
        }
        return credentials
    }

    fun logout() {
        cookieStore.clear()
        pendingChallengeContext = null
    }

    private fun initiateServiceLogin(): Map<String, Any?> {
        val url = "$accountOrigin/pass/serviceLogin".toHttpUrl().newBuilder()
            .addQueryParameter("sid", SID)
            .addQueryParameter("_json", "true")
            .build()
        return parseJson(executeGetText(url))
    }

    private fun completeLogin(session: Map<String, Any?>): Auth {
        val location = session.str("location")
        val resolved = accountOrigin.toHttpUrl().resolve(location)
            ?: throw AuthException(AuthErrorKind.AUTH_REJECTED, "登录跳转地址无效")
        // 跳转终点可能落在非 xiaomi.com 域（如 sts 侧），这些 cookie 会进内存，但不会落盘
        val redirectCookies = consumeGetCollectingCookies(resolved)

        val ssecurity = session.str("ssecurity")
        val userId = session.str("userId").ifEmpty { cookieStore.readXiaomiCookie("userId") }
        val cUserId = session.str("cUserId").ifEmpty { cookieStore.readXiaomiCookie("cUserId") }
        val serviceToken = cookieStore.readXiaomiCookie("serviceToken")
            .ifEmpty { redirectCookies.firstOrNull { it.name == "serviceToken" }?.value.orEmpty() }
        if (ssecurity.isEmpty() || userId.isEmpty() || cUserId.isEmpty() || serviceToken.isEmpty()) {
            throw AuthException(
                AuthErrorKind.AUTH_REJECTED,
                "登录未获得完整会话凭据（缺少 serviceToken 或账号标识）",
            )
        }
        return Auth(userId = userId, cUserId = cUserId, ssecurity = ssecurity, serviceToken = serviceToken)
    }

    private fun prepareChallenge(notificationUrl: String): LoginResult.NeedsCode {
        val resolved = accountOrigin.toHttpUrl().resolve(notificationUrl)
            ?: throw AuthException(AuthErrorKind.AUTH_REJECTED, "二次验证地址无效")
        val context = resolved.queryParameter("context").orEmpty()
        consumeGet(resolved)

        val listUrl = "$accountOrigin/identity/list".toHttpUrl().newBuilder()
            .addQueryParameter("sid", SID)
            .addQueryParameter("supportedMask", "0")
            .addQueryParameter("context", context)
            .build()
        val json = parseJson(executeGetText(listUrl))

        val options = json.arr("options").orEmpty().mapNotNull { option ->
            when (option) {
                is Number -> option.toInt()
                is String -> option.toIntOrNull()
                else -> null
            }
        }.toSet()
        val flag = json.intOrNull("flag") ?: 0
        val email = options.contains(8) || (flag and 8) != 0
        // 服务端未给出任何明确通道时按短信通道处理，与 "4 in methods || 8 !in methods" 一致。
        val sms = options.contains(4) || (flag and 4) != 0 || !email

        pendingChallengeContext = context
        return LoginResult.NeedsCode(email = email, sms = sms)
    }

    private fun parseJson(raw: String): Map<String, Any?> {
        val cleaned = MiCloudCrypto.stripJsonPrefix(raw, JSON_PREFIX)
        return try {
            MiniJson.parseObject(cleaned)
        } catch (e: IllegalArgumentException) {
            throw AuthException(AuthErrorKind.AUTH_REJECTED, "服务端返回数据格式异常", e)
        }
    }

    private fun executeGetText(url: HttpUrl): String {
        val request = Request.Builder().url(url).get().build()
        return try {
            accountClient.newCall(request).execute().use { response ->
                if (response.code >= 500) throw serviceUnavailable(response.code)
                response.body?.string().orEmpty()
            }
        } catch (e: IOException) {
            throw networkFailure(e)
        }
    }

    private fun consumeGet(url: HttpUrl) {
        consumeGetCollectingCookies(url)
    }

    /**
     * GET 一次，并沿 `priorResponse` 链收集本次跳转落下的 `Set-Cookie`。
     *
     * 返回的 cookie 供调用方当场读作兜底；[PersistentXiaomiCookieJar] 也会把它们收进内存，
     * 但落盘仍然只认 `xiaomi.com` 域（见 `isAllowedDomain`）。
     */
    private fun consumeGetCollectingCookies(url: HttpUrl): List<Cookie> {
        val request = Request.Builder().url(url).get().build()
        return try {
            accountClient.newCall(request).execute().use { response ->
                if (response.code >= 500) throw serviceUnavailable(response.code)
                generateSequence(response) { it.priorResponse }
                    .flatMap { Cookie.parseAll(it.request.url, it.headers) }
                    .toList()
            }
        } catch (e: IOException) {
            throw networkFailure(e)
        }
    }

    private fun executeAccountPost(url: HttpUrl, form: FormBody): String {
        val request = Request.Builder().url(url).post(form).build()
        return try {
            accountClient.newCall(request).execute().use { response ->
                if (response.code >= 500) throw serviceUnavailable(response.code)
                response.body?.string().orEmpty()
            }
        } catch (e: IOException) {
            throw networkFailure(e)
        }
    }

    private fun serviceUnavailable(code: Int): AuthException =
        AuthException(AuthErrorKind.NETWORK, "账号服务暂时不可用（HTTP $code）")

    private fun networkFailure(cause: IOException): AuthException =
        AuthException(AuthErrorKind.NETWORK, "网络请求失败：${cause.message}", cause)

    companion object {
        const val SID = "health-glasses"
        const val ACCOUNT_ORIGIN = "https://account.xiaomi.com"
        const val IOT_ORIGIN = "https://hlth.io.mi.com"
        const val LIST_PATH = "/glasses/source/get_source_list"
        const val AUTH_KEY_COOKIE = "rwelJuWBFJxmbMKD"
        const val JSON_PREFIX = "&&&START&&&"
        const val DEFAULT_LOCALE = "zh_CN"
        const val SDK_VERSION_COOKIE = "accountsdk-18.8.15"

        internal const val PREF_DEVICE_ID = "auth_device_identifier"
        internal const val PREF_SAVED_COOKIES_JSON = "auth_cookies_json"

        private const val LIST_PAYLOAD = """{"model":"","page_size":100,"status":1}"""
    }
}

private fun createHttpClient(cookieJar: CookieJar, userAgent: String): OkHttpClient =
    OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", userAgent).build())
        }
        .build()

private fun resolveDeviceId(store: AuthStore, random: SecureRandom): String {
    val existing = store.getString(MiAuthManager.PREF_DEVICE_ID)
    if (existing != null && isHexDeviceId(existing)) return existing

    val bytes = ByteArray(8)
    random.nextBytes(bytes)
    val generated = MiCloudCrypto.bytesToHexLower(bytes).uppercase(Locale.US)
    store.putString(MiAuthManager.PREF_DEVICE_ID, generated)
    return generated
}

private fun isHexDeviceId(value: String): Boolean =
    value.length == 16 && value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }

/**
 * 内存里收全部未过期 cookie，落盘只收受控域。
 *
 * 二次验证的 cookie 可能由非 `xiaomi.com` 域下发，而 `ick` 参数必须能读到它，
 * 所以内存层不做域过滤；持久化仍然只认受控域，避免把第三方域的凭据写进存储。
 */
internal class PersistentXiaomiCookieJar(
    private val store: AuthStore,
    private val clockMs: () -> Long,
    private val accountHost: String,
    private val deviceId: String,
    private val sdkVersion: String = MiAuthManager.SDK_VERSION_COOKIE,
    private val allowedDomainSuffix: String = "xiaomi.com",
) : CookieJar {

    private val lock = Any()
    private val stored = mutableListOf<Cookie>()

    init {
        load()
        ensureBaselineCookiesLocked()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(lock) {
            dropExpiredLocked()
            for (cookie in cookies) {
                val existing = stored.indexOfFirst {
                    it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
                }
                if (cookie.expiresAt <= clockMs()) {
                    if (existing >= 0) stored.removeAt(existing)
                    continue
                }
                if (existing >= 0) stored[existing] = cookie else stored.add(cookie)
            }
            persistLocked()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(lock) {
        val changed = dropExpiredLocked()
        if (changed) persistLocked()
        stored.filter { it.matches(url) }
    }

    /** 只在受控域（`xiaomi.com` 或测试用的账号域）的未过期 cookie 中读取。 */
    fun readXiaomiCookie(name: String): String = synchronized(lock) {
        dropExpiredLocked()
        stored.filter { it.name == name && isAllowedDomain(it.domain) }
            .maxByOrNull { it.path.length }
            ?.value
            .orEmpty()
    }

    /** 在内存全部未过期 cookie 中读取；同名时优先受控域，避免第三方域覆盖账号域。 */
    fun readAnyCookie(name: String): String = synchronized(lock) {
        dropExpiredLocked()
        val candidates = stored.filter { it.name == name }
        val scoped = candidates.filter { isAllowedDomain(it.domain) }
        (scoped.ifEmpty { candidates })
            .maxByOrNull { it.path.length }
            ?.value
            .orEmpty()
    }

    fun clear() {
        synchronized(lock) {
            stored.clear()
            store.remove(MiAuthManager.PREF_SAVED_COOKIES_JSON)
            // 会话清空后固定项仍要留在内存里，否则下一次请求就缺 sdkVersion / deviceId。
            ensureBaselineCookiesLocked()
        }
    }

    /**
     * 注入 `sdkVersion` 与 `deviceId` 两个固定 Cookie（已存在则跳过）。
     *
     * 正式账号域下按域 cookie 下发，测试或自建账号域下退化为 hostOnly。
     */
    private fun ensureBaselineCookiesLocked() {
        val production = isProductionAccount()
        for ((name, value) in listOf("sdkVersion" to sdkVersion, "deviceId" to deviceId)) {
            if (stored.any { it.name == name && it.path == "/" }) continue
            val builder = Cookie.Builder().name(name).value(value).path("/")
            if (production) {
                builder.domain(allowedDomainSuffix)
            } else {
                builder.hostOnlyDomain(accountHost)
            }
            stored.add(builder.build())
        }
    }

    private fun dropExpiredLocked(): Boolean {
        val now = clockMs()
        return stored.removeAll { it.expiresAt <= now }
    }

    private fun isProductionAccount(): Boolean {
        val account = accountHost.lowercase(Locale.US)
        return account == allowedDomainSuffix || account.endsWith(".$allowedDomainSuffix")
    }

    private fun isAllowedDomain(domain: String): Boolean {
        if (domain.isEmpty()) return false
        val host = domain.lowercase(Locale.US)
        return if (isProductionAccount()) {
            host == allowedDomainSuffix || host.endsWith(".$allowedDomainSuffix")
        } else {
            host == accountHost.lowercase(Locale.US)
        }
    }

    private fun persistLocked() {
        // 域过滤只作用于落盘：内存仍需保留跨域的 identity_session。
        val persistable = stored.filter { isAllowedDomain(it.domain) }
        val items = persistable.map { cookie ->
            linkedMapOf<String, Any?>(
                "name" to cookie.name,
                "value" to cookie.value,
                "domain" to cookie.domain,
                "path" to cookie.path,
                "expiresAt" to cookie.expiresAt,
                "secure" to cookie.secure,
                "httpOnly" to cookie.httpOnly,
                "hostOnly" to cookie.hostOnly,
            )
        }
        store.putString(MiAuthManager.PREF_SAVED_COOKIES_JSON, MiniJson.stringify(items))
    }

    private fun load() {
        val raw = store.getString(MiAuthManager.PREF_SAVED_COOKIES_JSON) ?: return
        val items = try {
            MiniJson.parseArray(raw)
        } catch (e: IllegalArgumentException) {
            return
        }
        val now = clockMs()
        for (item in items) {
            if (item !is Map<*, *>) continue
            @Suppress("UNCHECKED_CAST")
            val entry = item as Map<String, Any?>
            val name = entry.str("name")
            val domain = entry.str("domain")
            if (name.isEmpty() || domain.isEmpty()) continue
            val expiresAt = entry.longOrNull("expiresAt") ?: Long.MAX_VALUE
            if (expiresAt <= now) continue
            val path = entry.str("path").ifEmpty { "/" }
            val builder = Cookie.Builder()
                .name(name)
                .value(entry.str("value"))
                .path(path)
            if (entry.boolOrNull("hostOnly") == true) {
                builder.hostOnlyDomain(domain)
            } else {
                builder.domain(domain)
            }
            if (entry.boolOrNull("secure") == true) builder.secure()
            if (entry.boolOrNull("httpOnly") == true) builder.httpOnly()
            if (expiresAt != Long.MAX_VALUE) builder.expiresAt(expiresAt)
            val cookie = try {
                builder.build()
            } catch (e: IllegalArgumentException) {
                continue
            }
            stored.add(cookie)
        }
    }
}
