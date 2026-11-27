package st.moe.mimoe

import java.io.ByteArrayInputStream
import javax.net.ssl.SSLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `Tls` 里纯计算部分（IP 判定、主机名比对、pin 解析）的单测。
 *
 * 握手路径要真连服务器，跑不进单测；但主机名比对的边界（通配符、方括号 IPv6、
 * 大小写）出错时会静默放过冒充证书，所以这一段必须钉死。
 */
class TlsTest {

    @Test
    fun `isIpLiteral 认 IPv4 与 IPv6`() {
        assertTrue(Tls.isIpLiteral("127.0.0.1"))
        assertTrue(Tls.isIpLiteral("203.0.113.10"))
        assertTrue(Tls.isIpLiteral("::1"))
        assertTrue(Tls.isIpLiteral("[::1]"))
        assertTrue(Tls.isIpLiteral(" 203.0.113.10 "))
    }

    @Test
    fun `isIpLiteral 不认域名`() {
        assertFalse(Tls.isIpLiteral("example.com"))
        assertFalse(Tls.isIpLiteral("3g.example.com"))
        assertFalse(Tls.isIpLiteral(""))
        assertFalse(Tls.isIpLiteral("   "))
        // 只有点、没有数字的串不是 IP
        assertFalse(Tls.isIpLiteral("localhost"))
    }

    @Test
    fun `matchesHost 精确匹配且忽略大小写`() {
        assertTrue(Tls.matchesHost("example.com", "example.com"))
        assertTrue(Tls.matchesHost("Example.COM", "example.com"))
        assertTrue(Tls.matchesHost("example.com", "EXAMPLE.COM"))
    }

    @Test
    fun `matchesHost 精确匹配 IP，含方括号 IPv6`() {
        assertTrue(Tls.matchesHost("127.0.0.1", "127.0.0.1"))
        assertTrue(Tls.matchesHost("203.0.113.10", "203.0.113.10"))
        assertTrue(Tls.matchesHost("::1", "::1"))
        assertTrue(Tls.matchesHost("[::1]", "::1"))
        assertTrue(Tls.matchesHost("::1", "[::1]"))
    }

    @Test
    fun `matchesHost 不同主机不匹配`() {
        assertFalse(Tls.matchesHost("example.com", "example.org"))
        assertFalse(Tls.matchesHost("203.0.113.10", "203.0.113.11"))
        assertFalse(Tls.matchesHost("::1", "::2"))
    }

    @Test
    fun `通配符只匹配一级子域`() {
        assertTrue(Tls.matchesHost("*.example.com", "a.example.com"))
        assertTrue(Tls.matchesHost("*.example.com", "3g.example.com"))
        assertFalse(Tls.matchesHost("*.example.com", "a.b.example.com"))
        // 通配符不覆盖裸域
        assertFalse(Tls.matchesHost("*.example.com", "example.com"))
        assertFalse(Tls.matchesHost("*.example.com", "a.example.org"))
    }

    @Test
    fun `通配符不匹配 IP 字面量`() {
        assertFalse(Tls.matchesHost("*.0.0.1", "127.0.0.1"))
        assertFalse(Tls.matchesHost("*.0.113.10", "203.0.113.10"))
        assertFalse(Tls.matchesHost("*::1", "::1"))
    }

    @Test
    fun `parsePins 去注释、空行、sha256 前缀与等号填充`() {
        val text = """
            # 当前使用的一张
            q1w2e3r4t5y6u7i8o9p0aSdFgHjKlZxC=

            sha256/ZxCvBnMqWeRtYuIoPaSdFgHjKlZxCvBn=
            # 轮换进来的下一张，注释跟在后面
            QqWwEeRrTtYyUuIiOoPpAaSsDdFfGgHh   # 备用
        """.trimIndent()
        assertEquals(
            setOf(
                "q1w2e3r4t5y6u7i8o9p0aSdFgHjKlZxC",
                "ZxCvBnMqWeRtYuIoPaSdFgHjKlZxCvBn",
                "QqWwEeRrTtYyUuIiOoPpAaSsDdFfGgHh",
            ),
            Tls.parsePins(text),
        )
    }

    @Test
    fun `parsePins 忽略只有注释或空白的文件`() {
        assertEquals(emptySet(), Tls.parsePins(""))
        assertEquals(emptySet(), Tls.parsePins("# 只有注释\n\n   \n"))
    }

    @Test
    fun `parsePins 重复的 pin 只留一份`() {
        val pin = "q1w2e3r4t5y6u7i8o9p0aSdFgHjKlZxC"
        assertEquals(setOf(pin), Tls.parsePins("$pin\n$pin\nsha256/$pin=\n"))
    }

    // ---------------------------------------------------------------- CA 解析

    @Test
    fun `parseCaCertificates 空白输入抛配置错误`() {
        assertFailsWith<Tls.ConfigException> {
            Tls.parseCaCertificates("测试 CA", ByteArrayInputStream(ByteArray(0)))
        }
        assertFailsWith<Tls.ConfigException> {
            Tls.parseCaCertificates("测试 CA", ByteArrayInputStream("\n \t \n".toByteArray()))
        }
    }

    @Test
    fun `parseCaCertificates 非法 PEM 抛配置错误`() {
        val bogus = """
            -----BEGIN CERTIFICATE-----
            这不是一份合法的 base64 证书内容
            -----END CERTIFICATE-----
        """.trimIndent()
        assertFailsWith<Tls.ConfigException> {
            Tls.parseCaCertificates("测试 CA", ByteArrayInputStream(bogus.toByteArray()))
        }
    }

    // ---------------------------------------------------------------- 主机名核对

    @Test
    fun `verifyHostAgainstCert DNS SAN 精确与通配符匹配`() {
        val sans = listOf(listOf(2, "example.com"), listOf(2, "*.example.com"))
        Tls.verifyHostAgainstCert("example.com", sans, null)
        Tls.verifyHostAgainstCert("a.example.com", sans, null)
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert("other.example.org", sans, null)
        }
    }

    @Test
    fun `verifyHostAgainstCert IP SAN 匹配 IPv4 与 IPv6`() {
        val sans = listOf(listOf(7, "203.0.113.10"), listOf(7, "::1"))
        Tls.verifyHostAgainstCert("203.0.113.10", sans, null)
        Tls.verifyHostAgainstCert("::1", sans, null)
        Tls.verifyHostAgainstCert("[::1]", sans, null)
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert("203.0.113.11", sans, null)
        }
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert("::2", sans, null)
        }
    }

    @Test
    fun `verifyHostAgainstCert 有 SAN 时不回退 CN`() {
        // 证书只有 DNS SAN，CN 恰好是那个 IP：RFC 2818 不允许拿 CN 兜底
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert(
                host = "203.0.113.10",
                altNames = listOf(listOf(2, "example.com")),
                commonName = "203.0.113.10",
            )
        }
        // SAN 里有别的域名，CN 是本次要连的域名：同样不得回退
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert(
                host = "example.com",
                altNames = listOf(listOf(2, "other.example.com")),
                commonName = "example.com",
            )
        }
    }

    @Test
    fun `verifyHostAgainstCert 无 SAN 时回退 CN`() {
        Tls.verifyHostAgainstCert("example.com", null, "example.com")
        Tls.verifyHostAgainstCert("example.com", emptyList(), "Example.COM")
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert("example.com", emptyList(), "other.example.com")
        }
        assertFailsWith<SSLException> {
            Tls.verifyHostAgainstCert("example.com", null, null)
        }
    }
}
