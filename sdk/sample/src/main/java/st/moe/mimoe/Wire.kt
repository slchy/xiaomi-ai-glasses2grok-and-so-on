package st.moe.mimoe

import java.io.ByteArrayOutputStream

/**
 * 云端线协议：[type:u8][len:u32 LE][payload]。
 *
 * 与云端仓 `src/frame.ts` 是同一份约定的两种实现 —— 那边是 TS 的参照版，
 * 这边是手机上真正跑的那份。**没有第三方依赖**：这层只做字节，不做 IO。
 *
 * ## 两个版本
 *
 * v2 只**新增**帧类型，不改旧帧含义，谁说哪个版本由 `Hello` → `Welcome` 定：
 *
 * ```text
 * 设备 ── Hello{proto:2, capabilities} ──▶ 云端
 *      ◀── Welcome{"proto":2} ─────────── 认了：之后用 Call / Event / CaptureImage
 *      （没有 Welcome）                   老服务端或能力不合法：照 v1 说话
 * ```
 *
 * v1 的控制串（`take_photo` …）与状态帧（`hq_armed` …）**保留**：降级时用得上。
 */
internal object Wire {

    // 上行
    const val UP_AUDIO = 1
    const val UP_IMAGE = 2
    const val UP_WAKE = 3
    const val UP_PING = 4

    /** v1 状态事件（UTF-8 JSON）：高清照流程的「就绪 / 出图 / 失败」靠它告诉云端 */
    const val UP_STATUS = 5
    const val UP_HELLO = 6

    /** v2 一条原语事件，UTF-8 JSON `DeviceEvent` */
    const val UP_EVENT = 7

    /** v2 带请求 id 的回图：`[idLen:u8][id:UTF-8][JPEG]` */
    const val UP_CAPTURE_IMAGE = 8

    // 下行
    const val DOWN_AUDIO = 1

    /** v1 控制串 */
    const val DOWN_CONTROL = 2

    /** v2 一个原语操作，UTF-8 JSON `DeviceCall` */
    const val DOWN_CALL = 3

    /** v2 接受 v2 的回执，UTF-8 JSON `{"proto":2}` */
    const val DOWN_WELCOME = 4
    const val DOWN_PONG = 5

    private const val HEADER = 5

    fun frame(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(HEADER + payload.size)
        out[0] = type.toByte()
        out[1] = (payload.size and 0xFF).toByte()
        out[2] = ((payload.size ushr 8) and 0xFF).toByte()
        out[3] = ((payload.size ushr 16) and 0xFF).toByte()
        out[4] = ((payload.size ushr 24) and 0xFF).toByte()
        payload.copyInto(out, HEADER)
        return out
    }

    /**
     * `Hello`。字段都可选；token 为空就不带（服务端没配鉴权时它不关心）。
     *
     * [capabilities] 非 null 就按 `proto:2` 自报能力，否则退回 `proto:1`。
     * [resumed] 让云端区分「用户开的通道」与「supervisor 自动重连」—— 后者不该
     * 触发那次主动开麦，否则网络每抖一下眼镜就被唤醒。
     */
    fun hello(
        deviceId: String,
        token: String,
        capabilities: String? = null,
        resumed: Boolean = false,
    ): ByteArray {
        val json = buildString {
            append('{')
            append("\"proto\":").append(if (capabilities == null) 1 else 2)
            append(",\"deviceId\":\"").append(escape(deviceId)).append('"')
            if (token.isNotEmpty()) {
                append(",\"token\":\"").append(escape(token)).append('"')
            }
            if (capabilities != null) {
                append(",\"capabilities\":").append(capabilities)
            }
            if (resumed) {
                append(",\"resumed\":true")
            }
            append('}')
        }
        return frame(UP_HELLO, json.toByteArray(Charsets.UTF_8))
    }

    /**
     * 这台手机**真的**做得到的能力（`Hello.capabilities`）。
     *
     * 只写有实现的部分：`summon` 来自按键上报（`MisSpecEvent`），`played` 来自
     * 播放队列真播空，`presence` / `power` 是 `id=79` / `id=97` 的转发。
     * `detail` 要用户按快门（程序化快门不落盘），所以 `needsUser=true`。
     */
    fun capabilities(): String = buildString {
        append("{\"audioIn\":\"msbc\"")
        append(",\"capture\":{\"glance\":{\"needsUser\":false},\"detail\":{\"needsUser\":true}}")
        append(",\"presence\":true,\"power\":true,\"summon\":true")
        append(",\"listenStart\":true,\"played\":true")
        // 固件唤醒词会被 ASR 识别成一整句，它不是对话
        append(",\"ignorePhrases\":[\"小爱同学\"]}")
    }

    // ---------------------------------------------------------------- v2 事件

    fun eventPresenceJson(wearing: Boolean): String =
        "{\"kind\":\"presence\",\"wearing\":$wearing}"

    fun eventPowerJson(percent: Int?, charging: Boolean?): String = buildString {
        append("{\"kind\":\"power\",\"percent\":")
        append(percent?.toString() ?: "null")
        append(",\"charging\":")
        append(charging?.toString() ?: "null")
        append('}')
    }

    fun eventSummonJson(): String = "{\"kind\":\"summon\"}"

    fun eventPlayedJson(): String = "{\"kind\":\"played\"}"

    /** 这次拍照要等用户动手；`say` 是给用户听的一句人话 */
    fun eventWaitingJson(id: String, say: String?): String = buildString {
        append("{\"kind\":\"capture.waiting\",\"id\":\"").append(escape(id)).append('"')
        if (say != null) append(",\"say\":\"").append(escape(say)).append('"')
        append('}')
    }

    /** 失败码只有 5 个：`unsupported` `busy` `timeout` `cancelled` `failed`；细节进 `say` */
    fun eventCaptureFailedJson(id: String, code: String, say: String?): String = buildString {
        append("{\"kind\":\"capture.failed\",\"id\":\"").append(escape(id)).append('"')
        append(",\"code\":\"").append(escape(code)).append('"')
        if (say != null) append(",\"say\":\"").append(escape(say)).append('"')
        append('}')
    }

    /** `CaptureImage` 的 payload：`[idLen:u8][id][JPEG]`。id 上限 255 字节。 */
    fun captureImagePayload(id: String, jpeg: ByteArray): ByteArray {
        val idBytes = id.toByteArray(Charsets.UTF_8)
        require(idBytes.isNotEmpty() && idBytes.size <= 255) {
            "capture id 长度必须在 1..255 字节：${idBytes.size}"
        }
        val out = ByteArray(1 + idBytes.size + jpeg.size)
        out[0] = idBytes.size.toByte()
        idBytes.copyInto(out, 1)
        jpeg.copyInto(out, 1 + idBytes.size)
        return out
    }

    private fun escape(text: String): String =
        text.replace("\\", "\\\\").replace("\"", "\\\"")

    /**
     * 状态事件。高清照只有在**人按下快门**之后才会有图，这中间要几十秒，
     * 云端必须知道「就绪了，等他按」和「他没按，别等了」，否则只能盲目超时。
     */
    fun status(event: String, vararg fields: Pair<String, String>): ByteArray {
        val json = buildString {
            append("{\"ev\":\"").append(escape(event)).append('"')
            for ((key, value) in fields) {
                append(",\"").append(escape(key)).append("\":\"").append(escape(value)).append('"')
            }
            append('}')
        }
        return frame(UP_STATUS, json.toByteArray(Charsets.UTF_8))
    }

    /** 增量解帧。一次 `push` 可能拿到半帧，也可能拿到好几帧。 */
    class Decoder {
        private val buffer = ByteArrayOutputStream()

        fun push(chunk: ByteArray, at: Int, size: Int): List<Pair<Int, ByteArray>> {
            buffer.write(chunk, at, size)
            val all = buffer.toByteArray()
            val frames = ArrayList<Pair<Int, ByteArray>>(2)
            var offset = 0
            while (all.size - offset >= HEADER) {
                val type = all[offset].toInt() and 0xFF
                val len = (all[offset + 1].toInt() and 0xFF) or
                    ((all[offset + 2].toInt() and 0xFF) shl 8) or
                    ((all[offset + 3].toInt() and 0xFF) shl 16) or
                    ((all[offset + 4].toInt() and 0xFF) shl 24)
                if (len < 0 || all.size - offset - HEADER < len) {
                    break
                }
                frames += type to all.copyOfRange(offset + HEADER, offset + HEADER + len)
                offset += HEADER + len
            }
            buffer.reset()
            if (offset < all.size) {
                buffer.write(all, offset, all.size - offset)
            }
            return frames
        }
    }
}
