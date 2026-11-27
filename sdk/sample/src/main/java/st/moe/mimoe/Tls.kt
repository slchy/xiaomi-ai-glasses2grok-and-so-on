package st.moe.mimoe

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 客户端 TLS：**默认 fail-closed**，信任锚与公钥指纹（SPKI pin）双层收口。
 *
 * 信任锚优先级：
 * 1. 设置里手填的 [caPem]（非空时**只信它**，不碰系统库）
 * 2. 打包进 `assets/local-ca.pem` 的自签 CA（存在时**只信它**，不碰系统库）
 * 3. 显式允许系统 CA：设置开启 [trustSystemCa] 或存在 `assets/trust-system-ca.txt`
 * 4. 其余情况：**拒绝连接**（不静默降级到系统信任库）
 *
 * 公钥指纹：`assets/server-pin.txt` 存在且非空时，会在握手内校验叶子证书 SPKI SHA-256
 * （支持多行轮换，`#` 开头为注释）；公共 CA 模式下不强制 pin。
 */
internal object Tls {

    private const val CA_ASSET = "local-ca.pem"
    private const val PIN_ASSET = "server-pin.txt"
    private const val SYSTEM_CA_ASSET = "trust-system-ca.txt"
    private const val CONNECT_TIMEOUT_MS = 5_000

    /** 本地 TLS 配置错误（如 fail-closed 缺 CA、手填 PEM 无效/为空）：重连无意义，调用方应停止重试。 */
    class ConfigException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    fun open(
        host: String,
        port: Int,
        useTls: Boolean,
        context: Context,
        log: (String) -> Unit,
        caPem: String? = null,
        trustSystemCa: Boolean = false,
    ): Socket {
        if (!useTls) {
            val plain = Socket()
            plain.tcpNoDelay = true // 小帧 + 实时语音，别让 Nagle 攒包
            try {
                plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            } catch (e: Exception) {
                runCatching { plain.close() }
                throw e
            }
            return plain
        }

        val factory = socketFactory(context, log, caPem, trustSystemCa)
        val raw = Socket()
        raw.tcpNoDelay = true
        try {
            raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }

        val ssl = try {
            factory.createSocket(raw, host, port, true) as SSLSocket
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }

        try {
            // SSLSocket 默认不校验主机名，必须显式打开 —— 否则任何持有该 CA 的证书都能冒充。
            ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            ssl.startHandshake()
            // endpointIdentificationAlgorithm 要 API 24+ 才被 Conscrypt 认，边界实现可能忽略；
            // 握手后再自行核对一遍 SAN，不把主机名校验完全外包给平台。
            verifyPeerHost(ssl, host)
            log("TLS 握手完成 ${ssl.session.protocol} / ${ssl.session.cipherSuite}")
            return ssl
        } catch (e: Exception) {
            runCatching { ssl.close() }
            throw e
        }
    }

    /**
     * 核对对端证书里的 SAN 是否包含 [host]（IP 比较 IP 条目，域名比较 DNS 条目）。
     * 只有完全没有 SAN 的老式证书才回退到 CN。
     */
    private fun verifyPeerHost(ssl: SSLSocket, host: String) {
        val leaf = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
            ?: throw SSLException("TLS：服务端没给证书")
        val alt = try {
            leaf.subjectAlternativeNames
        } catch (e: CertificateParsingException) {
            throw SSLException("TLS：读不出证书的 SAN（${e.message}）", e)
        }
        verifyHostAgainstCert(host, alt, commonNameOf(leaf))
    }

    /** 严格按 RFC 2818：有 SAN 就只认 SAN；只有 SAN 扩展整个缺失时才回退检查 CN。 */
    internal fun verifyHostAgainstCert(
        host: String,
        altNames: Collection<List<*>>?,
        commonName: String?,
    ) {
        val normalizedHost = normalizeHost(host)
        if (altNames.isNullOrEmpty()) {
            if (commonName != null && matchesHost(commonName.lowercase(), normalizedHost)) return
            throw SSLException("TLS：证书没有 SAN，且 CN 不匹配 $host")
        }
        val isIp = isIpLiteral(host)
        // subjectAlternativeNames 的 type：2=DNS，7=IP
        val wantType = if (isIp) 7 else 2
        val names = altNames
            .filter { it.size >= 2 && (it[0] as? Int) == wantType }
            .mapNotNull { (it[1] as? String)?.trim()?.lowercase() }
        if (names.isEmpty()) {
            // 有 SAN 但类型对不上：不能回退 CN，否则 DNS 证书能冒充 IP
            throw SSLException("TLS：证书的 SAN 中没有 $host 对应的 ${if (isIp) "IP" else "DNS"} 条目")
        }
        if (names.none { matchesHost(it, normalizedHost) }) {
            throw SSLException("TLS：证书里的名称 $names 都不匹配 $host")
        }
    }

    /** 只认通配符最左一段（`*.example.com`），与 TLS 惯例一致；IP 不允许通配。 */
    internal fun matchesHost(pattern: String, host: String): Boolean {
        val p = normalizeHost(pattern)
        val h = normalizeHost(host)
        if (p == h) return true
        if (isIpLiteral(h) || !p.startsWith("*.")) return false
        val dot = h.indexOf('.')
        return dot > 0 && p.substring(2) == h.substring(dot + 1)
    }

    internal fun isIpLiteral(host: String): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty()) return false
        if (h.contains(':')) return true
        return h.all { it.isDigit() || it == '.' } && h.contains('.')
    }

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").lowercase()

    /** 没有 SAN 时的回退：`CN=...`。 */
    private fun commonNameOf(cert: X509Certificate): String? =
        cert.subjectX500Principal.name
            .split(',')
            .map { it.trim() }
            .firstOrNull { it.startsWith("CN=", ignoreCase = true) }
            ?.substring(3)
            ?.takeIf { it.isNotEmpty() }

    private fun socketFactory(
        context: Context,
        log: (String) -> Unit,
        caPem: String?,
        trustSystemCa: Boolean,
    ): SSLSocketFactory {
        val pins = readPins(context, log)
        val sslContext = SSLContext.getInstance("TLS")

        val customPem = caPem?.trim()?.takeIf { it.isNotEmpty() }
        val caSource: Pair<String, InputStream>? = when {
            customPem != null -> "手填 CA" to customPem.byteInputStream(Charsets.UTF_8)
            else -> readAsset(context, CA_ASSET)?.let { "assets/$CA_ASSET" to it }
        }

        if (caSource == null) {
            val markerPresent = readAsset(context, SYSTEM_CA_ASSET)?.use { true } == true
            if (!trustSystemCa && !markerPresent) {
                throw ConfigException(
                    "TLS：未配置手填 CA 且缺少 assets/$CA_ASSET，拒绝连接（fail-closed）。" +
                        "请在「设置 → 云端语音通道」粘贴自签 CA、打入 assets/$CA_ASSET，" +
                        "或使用正式证书时显式开启「信任系统 CA」。",
                )
            }
            val reason = if (trustSystemCa) "已开启「信任系统 CA」" else "assets/$SYSTEM_CA_ASSET 存在"
            log("TLS：$reason → 使用系统信任库（仅限正式 CA 证书场景）")
            if (pins.isEmpty()) {
                log("TLS：未配置 assets/$PIN_ASSET → 仅依赖 CA 链与主机名校验")
            }
            sslContext.init(null, wrap(systemTrustManager(), pins), null)
            return sslContext.socketFactory
        }

        val (sourceLabel, stream) = caSource
        val certificates = parseCaCertificates(sourceLabel, stream)
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certificates.forEachIndexed { index, certificate ->
            keyStore.setCertificateEntry("ca-$index", certificate)
        }
        val trust = TrustManagerFactory.getInstance("X509").apply { init(keyStore) }
        val anchor = trust.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("TLS：拿不到 X509TrustManager")
        log("TLS：只信任 $sourceLabel 里的 ${certificates.size} 张证书")
        sslContext.init(null, wrap(anchor, pins), null)
        return sslContext.socketFactory
    }

    /**
     * 解析 PEM CA。空输入、非法 PEM、解析不出证书都算本地配置错误（fail-closed）——
     * 不能让调用方把它当成网络故障去重连。
     */
    internal fun parseCaCertificates(sourceLabel: String, stream: InputStream): Collection<Certificate> {
        val certificates = stream.use { s ->
            try {
                CertificateFactory.getInstance("X.509").generateCertificates(s)
            } catch (e: CertificateException) {
                throw ConfigException("TLS：$sourceLabel 解析失败（${e.message}）", e)
            }
        }
        if (certificates.isEmpty()) {
            throw ConfigException("TLS：$sourceLabel 里没有解析到有效 X.509 证书")
        }
        return certificates
    }

    private fun systemTrustManager(): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }
            .trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull()
            ?: throw IllegalStateException("TLS：系统信任库没有 X509TrustManager")

    /** 没有 pin 就原样用 anchor；有 pin 就再套一层指纹校验（握手内失败，不放行半秒）。 */
    private fun wrap(anchor: X509TrustManager, pins: Set<String>): Array<TrustManager> =
        if (pins.isEmpty()) arrayOf(anchor) else arrayOf(PinningTrustManager(anchor, pins))

    /**
     * 先委托 [anchor] 完成整条证书链校验（checkServerTrusted），再核对叶子证书 SPKI pin；
     * 只是给标准 TrustManager 加一层指纹约束，不是自建放行逻辑。
     */
    @SuppressLint("CustomX509TrustManager")
    private class PinningTrustManager(
        private val anchor: X509TrustManager,
        private val pins: Set<String>,
    ) : X509TrustManager {

        override fun getAcceptedIssuers(): Array<X509Certificate> = anchor.acceptedIssuers

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            anchor.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            anchor.checkServerTrusted(chain, authType)
            val leaf = chain?.firstOrNull() ?: throw CertificateException("服务端没给证书")
            val actual = spkiSha256(leaf)
            if (!pins.contains(actual)) {
                throw CertificateException(
                    "服务端公钥指纹不在 assets/$PIN_ASSET 里：实际 $actual",
                )
            }
        }
    }

    /** 叶子证书公钥的 SHA-256（base64、无填充）—— SPKI pin。 */
    private fun spkiSha256(cert: X509Certificate): String =
        Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded),
            Base64.NO_WRAP or Base64.NO_PADDING,
        )

    internal fun parsePins(text: String): Set<String> =
        text.lineSequence()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .map { it.removePrefix("sha256/").trimEnd('=') }
            .toSet()

    private fun readPins(context: Context, log: (String) -> Unit): Set<String> {
        val text = readAsset(context, PIN_ASSET)?.bufferedReader()?.use { it.readText() }
            ?: return emptySet()
        val pins = parsePins(text)
        if (pins.isEmpty()) {
            log("TLS：assets/$PIN_ASSET 是空的，只靠 CA 网，没有指纹校验")
            return emptySet()
        }
        log("TLS：要求服务端公钥指纹匹配 ${pins.size} 个 pin 之一")
        return pins
    }

    private fun readAsset(context: Context, name: String): InputStream? = try {
        context.assets.open(name)
    } catch (_: Exception) {
        null
    }
}
