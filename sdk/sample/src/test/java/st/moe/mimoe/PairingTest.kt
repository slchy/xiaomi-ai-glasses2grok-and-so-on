package st.moe.mimoe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * `Pairing` 的单测：配对串是用户从电脑上抄过来的，抄错一位就得说清楚错在哪，
 * 所以除了「成功解析」还要盯住每条失败原因。
 */
class PairingTest {

    private fun ok(raw: String): Pairing.Fields =
        when (val result = Pairing.parse(raw)) {
            is Pairing.Result.Ok -> result.fields
            is Pairing.Result.Err -> fail("应当解析成功，却报了：${result.reason}")
        }

    private fun err(raw: String): String =
        when (val result = Pairing.parse(raw)) {
            is Pairing.Result.Ok -> fail("应当解析失败，却得到：${result.fields}")
            is Pairing.Result.Err -> result.reason
        }

    @Test
    fun `完整配对串：host port tls token device 全部解析`() {
        val fields = ok("dshpet://pair?host=203.0.113.10&port=8766&tls=1&token=cloud-token-abc&device=pixel-9")
        assertEquals("203.0.113.10", fields.host)
        assertEquals(8766, fields.port)
        assertTrue(fields.tls)
        assertEquals("cloud-token-abc", fields.token)
        assertEquals("pixel-9", fields.device)
    }

    @Test
    fun `缺省 tls 与 device：tls=false、device=null`() {
        val fields = ok("dshpet://pair?host=192.0.2.10&port=443&token=cloud-token-abc")
        assertEquals("192.0.2.10", fields.host)
        assertEquals(443, fields.port)
        assertFalse(fields.tls)
        assertNull(fields.device)
    }

    @Test
    fun `tls 只认字符串 1`() {
        assertFalse(ok("dshpet://pair?host=127.0.0.1&port=8766&tls=0&token=t").tls)
        assertFalse(ok("dshpet://pair?host=127.0.0.1&port=8766&tls=true&token=t").tls)
        assertTrue(ok("dshpet://pair?host=127.0.0.1&port=8766&tls=1&token=t").tls)
    }

    @Test
    fun `首尾空白会被忽略`() {
        val fields = ok("  dshpet://pair?host=127.0.0.1&port=8766&token=t  \n")
        assertEquals("127.0.0.1", fields.host)
        assertEquals(8766, fields.port)
    }

    @Test
    fun `前缀大小写不敏感`() {
        val fields = ok("DSHPET://PAIR?host=203.0.113.10&port=8766&tls=1&token=t")
        assertEquals("203.0.113.10", fields.host)
        assertTrue(fields.tls)
    }

    @Test
    fun `不是配对串时报错并指出应有的前缀`() {
        for (raw in listOf("https://pair?host=h&port=1&token=t", "dshpet://connect?host=h", "", "hello")) {
            val reason = err(raw)
            assertTrue(reason.contains("dshpet://pair"), "原因里应写出正确前缀：$reason")
        }
    }

    @Test
    fun `缺 host 时报错`() {
        assertTrue(err("dshpet://pair?port=8766&token=t").contains("host"))
    }

    @Test
    fun `缺 token 时报错`() {
        assertTrue(err("dshpet://pair?host=127.0.0.1&port=8766").contains("token"))
        assertTrue(err("dshpet://pair?host=127.0.0.1&port=8766&token=").contains("token"))
    }

    @Test
    fun `端口 0 与 70000 与非数字都报错`() {
        for (port in listOf("0", "70000", "-1", "abc", "")) {
            val reason = err("dshpet://pair?host=127.0.0.1&port=$port&token=t")
            assertTrue(reason.contains("port"), "端口 $port 应当被拒绝：$reason")
        }
    }

    @Test
    fun `端口边界 1 与 65535 都合法`() {
        assertEquals(1, ok("dshpet://pair?host=127.0.0.1&port=1&token=t").port)
        assertEquals(65535, ok("dshpet://pair?host=127.0.0.1&port=65535&token=t").port)
    }

    @Test
    fun `token 里 URL 编码的特殊字符按原样解回`() {
        // 原始 token：a+b/c=d&e%f，逐个字符百分号编码，`&` 不编码的话会被拆成另一个字段
        val fields = ok("dshpet://pair?host=203.0.113.10&port=8766&token=a%2Bb%2Fc%3Dd%26e%25f")
        assertEquals("a+b/c=d&e%f", fields.token)
    }

    @Test
    fun `host 与 device 里的百分号编码也能解回`() {
        val fields = ok("dshpet://pair?host=127.0.0.1&port=8766&token=t&device=pixel%209")
        assertEquals("pixel 9", fields.device)
    }

    @Test
    fun `没有等号的片段被跳过，不影响其他字段`() {
        val fields = ok("dshpet://pair?junk&host=127.0.0.1&port=8766&token=t&")
        assertEquals("127.0.0.1", fields.host)
        assertEquals("t", fields.token)
    }

    @Test
    fun `looksLikeGlassesToken 只认 32 位 hex`() {
        assertTrue(Pairing.looksLikeGlassesToken("ab".repeat(16)))
        assertTrue(Pairing.looksLikeGlassesToken("AB".repeat(16)))
        assertTrue(Pairing.looksLikeGlassesToken("  " + "ab".repeat(16) + "\n"), "首尾空白应当被忽略")

        assertFalse(Pairing.looksLikeGlassesToken("ab".repeat(32)), "64 位不是眼镜 token")
        assertFalse(Pairing.looksLikeGlassesToken(""))
        assertFalse(Pairing.looksLikeGlassesToken("z".repeat(32)), "非 hex 字符不算")
        assertFalse(Pairing.looksLikeGlassesToken("ab".repeat(15)), "31 位太短")
    }
}
