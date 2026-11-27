package st.moe.mimoe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `Wire` 的单测：帧头字节序、Hello 的能力协商、v2 事件 JSON 与增量解帧。
 *
 * 这些字节会被云端 `src/frame.ts` 直接读，任何一处偏移错都不会在本机报错，
 * 所以断言宁可写死到字节。
 */
class WireTest {

    private fun typeOf(frame: ByteArray): Int = frame[0].toInt() and 0xFF

    private fun bodyOf(frame: ByteArray): String =
        String(frame.copyOfRange(5, frame.size), Charsets.UTF_8)

    // ------------------------------------------------------------------ hello

    @Test
    fun `hello 带能力：proto=2、capabilities 原样内嵌、resumed=true`() {
        val caps = """{"audioIn":"msbc"}"""
        val json = bodyOf(Wire.hello("dev-1", "tok-1", caps, resumed = true))
        assertEquals(
            """{"proto":2,"deviceId":"dev-1","token":"tok-1","capabilities":{"audioIn":"msbc"},"resumed":true}""",
            json,
        )
        // 能力清单是 JSON 对象，不是被转义的字符串
        assertTrue(json.contains(""""capabilities":{"audioIn":"msbc"}"""))
        assertFalse(json.contains("""capabilities":"{"""))
    }

    @Test
    fun `hello 不带能力：proto=1，且省略 token 与 resumed`() {
        assertEquals(
            """{"proto":1,"deviceId":"dev-1"}""",
            bodyOf(Wire.hello("dev-1", "")),
        )
        assertEquals(Wire.UP_HELLO, typeOf(Wire.hello("dev-1", "")))
    }

    @Test
    fun `hello 不带能力但 resumed=true 时仍保留 resumed 字段`() {
        assertEquals(
            """{"proto":1,"deviceId":"dev-1","token":"tok-1","resumed":true}""",
            bodyOf(Wire.hello("dev-1", "tok-1", capabilities = null, resumed = true)),
        )
    }

    @Test
    fun `hello 的转义：引号、反斜杠、换行、制表符`() {
        val json = bodyOf(Wire.hello("dev\"1\\x", "to\nken\t!"))
        assertTrue(json.contains(""""deviceId":"dev\"1\\x""""))
        assertTrue(json.contains(""""token":"to\nken\t!""""))
        assertFalse(json.contains("\n"))
        assertFalse(json.contains("\t"))
    }

    @Test
    fun `status 的转义：引号与反斜杠`() {
        val frame = Wire.status("hq_armed", "fresh" to "true", "note" to "a\"b\\c")
        assertEquals(Wire.UP_STATUS, typeOf(frame))
        assertEquals("""{"ev":"hq_armed","fresh":"true","note":"a\"b\\c"}""", bodyOf(frame))
    }

    @Test
    fun `status 的事件名与字段名也要转义`() {
        val frame = Wire.status("ev\"1", "k\n1" to "v\t1")
        assertEquals("""{"ev":"ev\"1","k\n1":"v\t1"}""", bodyOf(frame))
    }

    // ------------------------------------------------------------------- frame

    @Test
    fun `frame 头是 type-u8 加 len-u32 LE`() {
        val frame = Wire.frame(Wire.UP_EVENT, ByteArray(300) { it.toByte() })
        assertEquals(305, frame.size)
        assertEquals(Wire.UP_EVENT, typeOf(frame))
        // 300 = 0x0000_012C，小端写成 2C 01 00 00
        assertEquals(0x2C, frame[1].toInt() and 0xFF)
        assertEquals(0x01, frame[2].toInt() and 0xFF)
        assertEquals(0x00, frame[3].toInt() and 0xFF)
        assertEquals(0x00, frame[4].toInt() and 0xFF)
        assertEquals(43, frame[304].toInt() and 0xFF) // 299 and 0xFF
    }

    @Test
    fun `frame 空 payload 只有 5 字节头`() {
        val frame = Wire.frame(Wire.UP_PING, ByteArray(0))
        assertEquals(5, frame.size)
        assertEquals(0, frame[1].toInt())
        assertEquals(0, frame[4].toInt())
    }

    // ------------------------------------------------------------ capabilities

    @Test
    fun `capabilities 覆盖已实现的每一项`() {
        val caps = Wire.capabilities()
        assertTrue(caps.startsWith("{"))
        assertTrue(caps.endsWith("}"))
        assertTrue(caps.contains(""""audioIn":"msbc""""))
        // 随手拍不需要用户动手，高清照要用户按物理快门
        assertTrue(caps.contains(""""glance":{"needsUser":false}"""))
        assertTrue(caps.contains(""""detail":{"needsUser":true}"""))
        assertTrue(caps.contains(""""presence":true"""))
        assertTrue(caps.contains(""""power":true"""))
        assertTrue(caps.contains(""""summon":true"""))
        assertTrue(caps.contains(""""listenStart":true"""))
        assertTrue(caps.contains(""""played":true"""))
    }

    // ------------------------------------------------------------- v2 事件 JSON

    @Test
    fun `v2 事件 JSON：presence、summon、played`() {
        assertEquals("""{"kind":"presence","wearing":true}""", Wire.eventPresenceJson(true))
        assertEquals("""{"kind":"presence","wearing":false}""", Wire.eventPresenceJson(false))
        assertEquals("""{"kind":"summon"}""", Wire.eventSummonJson())
        assertEquals("""{"kind":"played"}""", Wire.eventPlayedJson())
    }

    @Test
    fun `power 事件：有值写数字，没值写 null`() {
        assertEquals(
            """{"kind":"power","percent":80,"charging":false}""",
            Wire.eventPowerJson(80, false),
        )
        assertEquals(
            """{"kind":"power","percent":null,"charging":null}""",
            Wire.eventPowerJson(null, null),
        )
        // 两个字段各自独立，可以只缺一个
        assertEquals(
            """{"kind":"power","percent":42,"charging":null}""",
            Wire.eventPowerJson(42, null),
        )
    }

    @Test
    fun `waiting 事件：say 可缺省，id 与 say 都转义`() {
        assertEquals(
            """{"kind":"capture.waiting","id":"req-1"}""",
            Wire.eventWaitingJson("req-1", null),
        )
        assertEquals(
            """{"kind":"capture.waiting","id":"req-1","say":"请按一下快门"}""",
            Wire.eventWaitingJson("req-1", "请按一下快门"),
        )
        assertEquals(
            """{"kind":"capture.waiting","id":"a\"1","say":"x\ny\tz\\w"}""",
            Wire.eventWaitingJson("a\"1", "x\ny\tz\\w"),
        )
        assertFalse(Wire.eventWaitingJson("req-1", "x\ny").contains("\n"))
    }

    @Test
    fun `failed 事件：失败码固定，细节进 say`() {
        assertEquals(
            """{"kind":"capture.failed","id":"req-2","code":"busy"}""",
            Wire.eventCaptureFailedJson("req-2", "busy", null),
        )
        assertEquals(
            """{"kind":"capture.failed","id":"req-2","code":"timeout","say":"本次超时"}""",
            Wire.eventCaptureFailedJson("req-2", "timeout", "本次超时"),
        )
        assertEquals(
            """{"kind":"capture.failed","id":"q\"1","code":"failed","say":"a\\b"}""",
            Wire.eventCaptureFailedJson("q\"1", "failed", "a\\b"),
        )
    }

    // -------------------------------------------------------- captureImagePayload

    @Test
    fun `captureImagePayload 布局是 idLen + id + JPEG`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val payload = Wire.captureImagePayload("r1", jpeg)
        assertEquals(1 + 2 + jpeg.size, payload.size)
        assertEquals(2, payload[0].toInt() and 0xFF)
        assertEquals("r1", String(payload.copyOfRange(1, 3), Charsets.UTF_8))
        assertTrue(jpeg.contentEquals(payload.copyOfRange(3, payload.size)))
    }

    @Test
    fun `captureImagePayload 的长度是 UTF-8 字节数，不是字符数`() {
        val id = "拍照一"
        val jpeg = byteArrayOf(1, 2, 3)
        val payload = Wire.captureImagePayload(id, jpeg)
        // 3 个汉字 = 9 字节
        assertEquals(9, payload[0].toInt() and 0xFF)
        assertEquals(id, String(payload.copyOfRange(1, 10), Charsets.UTF_8))
        assertTrue(jpeg.contentEquals(payload.copyOfRange(10, payload.size)))
    }

    @Test
    fun `captureImagePayload 拒绝空 id 与超过 255 字节的 id`() {
        assertFailsWith<IllegalArgumentException> {
            Wire.captureImagePayload("", byteArrayOf(1))
        }
        // 256 字节：单字节长度放不下
        assertFailsWith<IllegalArgumentException> {
            Wire.captureImagePayload("a".repeat(256), byteArrayOf(1))
        }
        // 255 字节是上限，应当放行
        val payload = Wire.captureImagePayload("a".repeat(255), byteArrayOf(1))
        assertEquals(255, payload[0].toInt() and 0xFF)
        assertEquals(257, payload.size)
    }

    // ----------------------------------------------------------------- Decoder

    @Test
    fun `Decoder 逐字节喂也能拼出完整帧`() {
        val payload = ByteArray(11) { (it * 3).toByte() }
        val frame = Wire.frame(Wire.UP_CAPTURE_IMAGE, payload)
        val decoder = Wire.Decoder()
        val got = mutableListOf<Pair<Int, ByteArray>>()
        for (b in frame) {
            got += decoder.push(byteArrayOf(b), 0, 1)
        }
        assertEquals(1, got.size)
        assertEquals(Wire.UP_CAPTURE_IMAGE, got[0].first)
        assertTrue(payload.contentEquals(got[0].second))
    }

    @Test
    fun `Decoder 按奇数块喂也能拼出完整帧`() {
        val payload = ByteArray(7) { (it + 100).toByte() }
        val frame = Wire.frame(Wire.UP_STATUS, payload)
        val decoder = Wire.Decoder()
        val got = mutableListOf<Pair<Int, ByteArray>>()
        var offset = 0
        while (offset < frame.size) {
            val size = minOf(3, frame.size - offset)
            got += decoder.push(frame, offset, size)
            offset += size
        }
        assertEquals(1, got.size)
        assertEquals(Wire.UP_STATUS, got[0].first)
        assertTrue(payload.contentEquals(got[0].second))
    }

    @Test
    fun `Decoder 一次喂多帧按顺序返回`() {
        val a = Wire.frame(Wire.UP_AUDIO, byteArrayOf(1, 2))
        val b = Wire.frame(Wire.UP_IMAGE, ByteArray(300) { 9 })
        val c = Wire.frame(Wire.UP_PING, ByteArray(0))
        val decoder = Wire.Decoder()
        val got = decoder.push(a + b + c, 0, a.size + b.size + c.size)
        assertEquals(listOf(Wire.UP_AUDIO, Wire.UP_IMAGE, Wire.UP_PING), got.map { it.first })
        assertTrue(byteArrayOf(1, 2).contentEquals(got[0].second))
        assertEquals(300, got[1].second.size)
        assertEquals(0, got[2].second.size)
    }

    @Test
    fun `Decoder 支持从 chunk 的非零偏移开始读`() {
        val frame = Wire.frame(Wire.UP_WAKE, byteArrayOf(5, 6, 7))
        val chunk = byteArrayOf(0x7F, 0x7F, 0x7F) + frame
        val got = Wire.Decoder().push(chunk, 3, frame.size)
        assertEquals(1, got.size)
        assertTrue(byteArrayOf(5, 6, 7).contentEquals(got[0].second))
    }

    @Test
    fun `Decoder 的 reset 丢掉上一条连接的半帧`() {
        val stale = Wire.frame(Wire.UP_STATUS, ByteArray(8) { 1 })
        val fresh = Wire.frame(Wire.UP_EVENT, ByteArray(4) { 2 })
        val decoder = Wire.Decoder()
        // 上一条连接只发到一半，帧头都不完整
        assertEquals(0, decoder.push(stale, 0, 3).size)
        decoder.reset()
        val got = decoder.push(fresh, 0, fresh.size)
        assertEquals(1, got.size)
        assertEquals(Wire.UP_EVENT, got[0].first)
        assertTrue(ByteArray(4) { 2 }.contentEquals(got[0].second))
    }

    @Test
    fun `Decoder 拒绝负帧长并清空缓冲`() {
        val decoder = Wire.Decoder()
        val bogus = byteArrayOf(1, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertFailsWith<IllegalStateException> { decoder.push(bogus, 0, bogus.size) }

        val frame = Wire.frame(Wire.UP_PING, byteArrayOf(3))
        val got = decoder.push(frame, 0, frame.size)
        assertEquals(1, got.size)
        assertTrue(byteArrayOf(3).contentEquals(got[0].second))
    }

    @Test
    fun `Decoder 拒绝超过 32MB 的帧长并清空缓冲`() {
        val big = 32 * 1024 * 1024 + 1
        val bogus = byteArrayOf(
            Wire.UP_IMAGE.toByte(),
            (big and 0xFF).toByte(),
            ((big ushr 8) and 0xFF).toByte(),
            ((big ushr 16) and 0xFF).toByte(),
            ((big ushr 24) and 0xFF).toByte(),
        )
        val decoder = Wire.Decoder()
        assertFailsWith<IllegalStateException> { decoder.push(bogus, 0, bogus.size) }

        val frame = Wire.frame(Wire.UP_WAKE, byteArrayOf(4, 5))
        val got = decoder.push(frame, 0, frame.size)
        assertEquals(1, got.size)
        assertTrue(byteArrayOf(4, 5).contentEquals(got[0].second))
    }

    @Test
    fun `Decoder 空 push 不产生帧`() {
        val decoder = Wire.Decoder()
        assertEquals(0, decoder.push(ByteArray(4), 0, 0).size)
    }
}
