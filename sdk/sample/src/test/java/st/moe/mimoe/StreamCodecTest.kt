package st.moe.mimoe

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import st.moe.mimoe.stream.Amf0
import st.moe.mimoe.stream.Flv

/**
 * `Amf0` 与 `Flv` 的单测：RTMP 侧只做「字节 → 结构」的纯转换，
 * 所以喂合成的 tag 就能覆盖 AVC / HEVC / Enhanced RTMP 三种封装。
 */
class StreamCodecTest {

    // ------------------------------------------------------------------- 工具

    private fun b(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    private fun u16(n: Int): ByteArray = b((n ushr 8) and 0xFF, n and 0xFF)

    /** 旧式 tag：`[frameType<<4 | codecId][packetType][cts:3][body]` */
    private fun legacy(b0: Int, packetType: Int, body: ByteArray = ByteArray(0)): ByteArray =
        b(b0, packetType, 0, 0, 0) + body

    /** Enhanced RTMP tag：`[0x80|frameType<<4|packetType][FourCC][body]` */
    private fun enhanced(packetType: Int, fourCc: String, body: ByteArray, key: Boolean = true): ByteArray =
        b(0x80 or (if (key) 0x10 else 0x20) or packetType) +
            fourCc.toByteArray(Charsets.US_ASCII) + body

    /** AVCDecoderConfigurationRecord：lengthSizeMinusOne=3、1 组 SPS、1 组 PPS */
    private fun avcConfig(sps: ByteArray, pps: ByteArray): ByteArray =
        b(1, 0x64, 0x00, 0x1F, 0xFF, 0xE1) + u16(sps.size) + sps + b(1) + u16(pps.size) + pps

    /** HEVCDecoderConfigurationRecord：21 字节固定头之后是 NALU 数组 */
    private fun hevcConfig(nalus: List<ByteArray>): ByteArray {
        var out = b(
            1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 93,
            0xF0, 0x00, 0xFC, 0xFD, 0xF8, 0xF8, 0x00, 0x00,
            0x03, // lengthSizeMinusOne = 3
            nalus.size,
        )
        for ((index, nalu) in nalus.withIndex()) {
            // 每个数组：array header、numNalus、然后是长度前缀 + 数据
            out += b(0x20 + index) + u16(1) + u16(nalu.size) + nalu
        }
        return out
    }

    // ------------------------------------------------------------------- Amf0

    @Test
    fun `Amf0 往返：Double Boolean String null`() {
        val decoded = Amf0.decode(Amf0.encode(3.5, true, "hello 世界", null))
        assertEquals(listOf<Any?>(3.5, true, "hello 世界", null), decoded)
    }

    @Test
    fun `Amf0 往返：connect 与 onStatus 的对象参数`() {
        val connect = mapOf<String, Any?>(
            "app" to "live",
            "tcUrl" to "rtmp://127.0.0.1/live",
            "fpad" to false,
            "objectEncoding" to 0.0,
        )
        assertEquals(listOf<Any?>(connect), Amf0.decode(Amf0.encode(connect)))

        val onStatus = mapOf<String, Any?>(
            "level" to "status",
            "code" to "NetStream.Publish.Start",
            "description" to "开始推流",
            "details" to mapOf<String, Any?>("width" to 1280.0, "height" to 720.0, "empty" to null),
        )
        assertEquals(listOf<Any?>(onStatus), Amf0.decode(Amf0.encode(onStatus)))
    }

    @Test
    fun `Amf0 decode 支持非零 offset`() {
        val payload = Amf0.encode("cmd", 1.0)
        val data = b(0x77, 0x77, 0x77) + payload
        assertEquals(listOf<Any?>("cmd", 1.0), Amf0.decode(data, 3))
        // offset 为 0 时第一个字节是未知标记，解不出东西
        assertEquals(emptyList(), Amf0.decode(data))
    }

    @Test
    fun `Amf0 截断输入只返回解出来的部分，不抛异常`() {
        val full = Amf0.encode("hello", 3.5)
        // 砍掉 Double 的尾巴
        val cut = full.copyOf(full.size - 3)
        assertEquals(listOf<Any?>("hello"), Amf0.decode(cut))

        // 字符串声明了长度但没有字节
        assertEquals(emptyList(), Amf0.decode(b(2, 0, 9)))
        assertEquals(emptyList(), Amf0.decode(ByteArray(0)))
    }

    // -------------------------------------------------------------------- Flv

    @Test
    fun `旧式 AVC SequenceHeader 解出 SPS PPS 与 lengthSize=4`() {
        val sps = b(0x67, 0x64, 0x00, 0x1F, 0xAC)
        val pps = b(0x68, 0xEE, 0x3C)
        val video = Flv.parseVideo(legacy(0x17, 0, avcConfig(sps, pps)))

        assertTrue(video is Flv.Config, "应当解出 Config，实际 $video")
        assertEquals(Flv.Codec.AVC, video.codec)
        assertEquals(4, video.lengthSize)
        assertEquals(2, video.nalus.size)
        assertContentEquals(sps, video.nalus[0])
        assertContentEquals(pps, video.nalus[1])
    }

    @Test
    fun `旧式 AVC 关键帧与中间帧的数据从第 5 字节开始`() {
        val data = b(0, 0, 0, 2, 0x65, 0x88)

        val key = Flv.parseVideo(legacy(0x17, 1, data)) as Flv.Frame
        assertEquals(Flv.Codec.AVC, key.codec)
        assertTrue(key.key)
        assertContentEquals(data, key.data)

        val inter = Flv.parseVideo(legacy(0x27, 1, data)) as Flv.Frame
        assertEquals(Flv.Codec.AVC, inter.codec)
        assertFalse(inter.key)
        assertContentEquals(data, inter.data)
    }

    @Test
    fun `旧式 HEVC codecId=12 的 config 与 frame`() {
        val vps = b(0x40, 0x01, 0x0C)
        val sps = b(0x42, 0x01, 0x01)
        val pps = b(0x44, 0x01, 0xC0)
        val video = Flv.parseVideo(legacy(0x1C, 0, hevcConfig(listOf(vps, sps, pps))))

        assertTrue(video is Flv.Config, "应当解出 Config，实际 $video")
        assertEquals(Flv.Codec.HEVC, video.codec)
        assertEquals(4, video.lengthSize)
        assertEquals(3, video.nalus.size)
        assertContentEquals(vps, video.nalus[0])
        assertContentEquals(sps, video.nalus[1])
        assertContentEquals(pps, video.nalus[2])

        val data = b(0, 0, 0, 2, 0x26, 0x01)
        val frame = Flv.parseVideo(legacy(0x1C, 1, data)) as Flv.Frame
        assertEquals(Flv.Codec.HEVC, frame.codec)
        assertTrue(frame.key)
        assertContentEquals(data, frame.data)
    }

    @Test
    fun `Enhanced RTMP avc1 SequenceStart 与其他 packet type`() {
        val sps = b(0x67, 0x64, 0x00, 0x1F)
        val pps = b(0x68, 0xEE)
        val config = Flv.parseVideo(enhanced(0, "avc1", avcConfig(sps, pps))) as Flv.Config
        assertEquals(Flv.Codec.AVC, config.codec)
        assertEquals(4, config.lengthSize)
        assertEquals(2, config.nalus.size)
        assertContentEquals(sps, config.nalus[0])
        assertContentEquals(pps, config.nalus[1])

        val data = b(0, 0, 0, 3, 0x65, 0x11, 0x22)
        // CodedFrames：FourCC 之后还有 3 字节 composition time
        val coded = Flv.parseVideo(enhanced(1, "avc1", b(0, 0, 0) + data)) as Flv.Frame
        assertEquals(Flv.Codec.AVC, coded.codec)
        assertTrue(coded.key)
        assertContentEquals(data, coded.data)

        // CodedFramesX：没有 composition time
        val codedX = Flv.parseVideo(enhanced(3, "avc1", data)) as Flv.Frame
        assertEquals(Flv.Codec.AVC, codedX.codec)
        assertContentEquals(data, codedX.data)
    }

    @Test
    fun `Enhanced RTMP hvc1 SequenceStart 走 HEVC 记录`() {
        val vps = b(0x40, 0x01, 0x0C)
        val sps = b(0x42, 0x01, 0x01)
        val config = Flv.parseVideo(enhanced(0, "hvc1", hevcConfig(listOf(vps, sps)))) as Flv.Config
        assertEquals(Flv.Codec.HEVC, config.codec)
        assertEquals(4, config.lengthSize)
        assertEquals(2, config.nalus.size)
        assertContentEquals(vps, config.nalus[0])
        assertContentEquals(sps, config.nalus[1])
    }

    @Test
    fun `Enhanced RTMP 未知 FourCC 返回 Unsupported`() {
        val video = Flv.parseVideo(enhanced(0, "vp09", b(1, 2, 3)))
        assertTrue(video is Flv.Unsupported, "应当报 Unsupported，实际 $video")
        assertEquals("FourCC vp09", video.what)
    }

    @Test
    fun `annexB 给每个 NALU 加 4 字节起始码`() {
        val first = b(0x67, 0x01, 0x02)
        val second = b(0x68, 0x03)
        assertContentEquals(
            b(0, 0, 0, 1) + first + b(0, 0, 0, 1) + second,
            Flv.annexB(listOf(first, second)),
        )
        assertContentEquals(ByteArray(0), Flv.annexB(emptyList()))
    }

    @Test
    fun `annexB 把 4 字节长度前缀换成起始码`() {
        val first = b(0x65, 0x11, 0x22)
        val second = b(0x41, 0x33)
        val data = b(0, 0, 0, first.size) + first + b(0, 0, 0, second.size) + second
        assertContentEquals(
            b(0, 0, 0, 1) + first + b(0, 0, 0, 1) + second,
            Flv.annexB(data, 4),
        )
    }

    @Test
    fun `annexB 支持 2 字节长度前缀`() {
        val first = b(0x65, 0x11)
        val second = b(0x41, 0x33, 0x44)
        val data = u16(first.size) + first + u16(second.size) + second
        assertContentEquals(
            b(0, 0, 0, 1) + first + b(0, 0, 0, 1) + second,
            Flv.annexB(data, 2),
        )
    }

    @Test
    fun `annexB 遇到截断的 NALU 就停，不越界读`() {
        val first = b(0x65, 0x11, 0x22)
        // 第二个 NALU 声明 5 字节，实际只有 1 字节
        val data = b(0, 0, 0, first.size) + first + b(0, 0, 0, 5) + b(0x41)
        assertContentEquals(b(0, 0, 0, 1) + first, Flv.annexB(data, 4))

        // 只剩半截长度前缀
        val halfPrefix = b(0, 0, 0, first.size) + first + b(0, 0)
        assertContentEquals(b(0, 0, 0, 1) + first, Flv.annexB(halfPrefix, 4))
    }
}
