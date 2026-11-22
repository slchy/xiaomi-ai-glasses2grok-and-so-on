package st.moe.mimoe

import android.content.Context
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * 客户端 TLS：信任锚可以是打进 `assets/local-ca.pem` 的自签 CA，也可以是用户在
 * 「云端通道」里手填的 PEM（存 prefs，优先级更高）。
 *
 * 自带 CA + 严格校验 = **证书 pinning**，不需要自研应用层加密：
 * 只有持有对应私钥的服务端能完成握手，中间人换上自己的证书会直接失败。
 *
 * 三种形态共用同一份代码：
 * - 手填 PEM：只信它（不用改包就能换部署）
 * - `assets/local-ca.pem` 存在：只信它
 * - 都没有：退回系统信任库（正式 CA 签发时用）
 */
internal object Tls {

    private const val ASSET = "local-ca.pem"

    fun open(
        host: String,
        port: Int,
        useTls: Boolean,
        context: Context,
        log: (String) -> Unit,
        caPem: String? = null,
    ): Socket {
        if (!useTls) {
            val plain = Socket()
            plain.tcpNoDelay = true // 小帧 + 实时语音，别让 Nagle 攒包
            plain.connect(InetSocketAddress(host, port), 5_000)
            return plain
        }

        val factory = socketFactory(context, log, caPem)
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), 5_000)
        val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
        // SSLSocket 默认**不校验主机名**，必须显式打开 —— 否则任何持有该 CA 的
        // 证书都能冒充。IP 连接靠证书里的 SAN=IP 通过校验。
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        ssl.startHandshake()
        log("TLS 握手完成 ${ssl.session.protocol} / ${ssl.session.cipherSuite}")
        return ssl
    }

    private fun socketFactory(context: Context, log: (String) -> Unit, caPem: String?): SSLSocketFactory {
        val sslContext = SSLContext.getInstance("TLS")
        val source = if (!caPem.isNullOrBlank()) {
            log("TLS：只信任手填的 CA（${caPem.length} 字符）")
            caPem.byteInputStream()
        } else {
            readAsset(context).also {
                if (it == null) {
                    log("TLS：没有手填 CA 也没有 assets/$ASSET，改用系统信任库")
                }
            }
        }
        if (source == null) {
            sslContext.init(null, null, null)
            return sslContext.socketFactory
        }

        val certificates = source.use { stream ->
            CertificateFactory.getInstance("X.509").generateCertificates(stream)
        }
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certificates.forEachIndexed { index, certificate ->
            keyStore.setCertificateEntry("ca-$index", certificate)
        }
        val trust = TrustManagerFactory.getInstance("X509").apply { init(keyStore) }
        sslContext.init(null, trust.trustManagers, null)
        if (caPem.isNullOrBlank()) {
            log("TLS：只信任 assets/$ASSET 里的 ${certificates.size} 张证书")
        }
        return sslContext.socketFactory
    }

    private fun readAsset(context: Context): InputStream? = try {
        context.assets.open(ASSET)
    } catch (e: Exception) {
        null
    }
}
