package st.moe.mimoe

import java.io.ByteArrayOutputStream

/**
 * 云端线协议：`[type:u8][len:u32 LE][payload]`。
 *
 * 与云端 `src/frame.ts` 同构，无第三方依赖：只做字节编解码，不做 IO。
 *
 * v2 只新增帧类型，不改旧帧含义，版本由 `Hello` → `Welcome` 协商：
 * - 收到 `Welcome`：使用 `Call` / `Event` / `CaptureImage`
 * - 未收到 `Welcome`：退回 v1 控制串与状态帧
 */
internal object Wire {

    // 上行
    const val UP_AUDIO = 1
    const val UP_IMAGE = 2
    const val UP_WAKE = 3
    const val UP_PING = 4

    /** v1 状态事件（UTF-8 JSON）：高清照流程的「就绪 / 出图 / 失败」 */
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
    private const val MAX_FRAME_LEN = 32 * 1024 * 1024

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
     * `Hello`。字段都可选；token 为空就不带。
     *
     * [capabilities] 非 null 就按 `proto:2` 自报能力，否则退回 `proto:1`。
     * [resumed] 区分「主动建连」与「supervisor 自动重连」，避免网络抖动触发主动开麦。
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
     * 本端实际实现的能力清单（`Hello.capabilities`）。
     *
     * `detail` 需要用户按物理快门落盘，所以 `needsUser=true`。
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

    private fun escape(text: String): String = buildString(text.length + 4) {
        for (c in text) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (c.code < 0x20) {
                    append("\\u%04x".format(c.code))
                } else {
                    append(c)
                }
            }
        }
    }

    /** v1 状态事件（UTF-8 JSON）。 */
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

        /** 重连时必须清掉上一条连接残留的半帧，避免把新连接首帧拼坏。 */
        fun reset() {
            buffer.reset()
        }

        fun push(chunk: ByteArray, at: Int, size: Int): List<Pair<Int, ByteArray>> {
            if (size <= 0) return emptyList()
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
                if (len < 0 || len > MAX_FRAME_LEN) {
                    buffer.reset()
                    throw IllegalStateException("非法帧长：$len（type=$type）")
                }
                if (all.size - offset - HEADER < len) {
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
