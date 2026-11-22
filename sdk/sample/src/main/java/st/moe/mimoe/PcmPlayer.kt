package st.moe.mimoe

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue

/**
 * 下行语音播放：云端给 PCM16 单声道，这里边收边播。
 *
 * 走 `AudioTrack` 而不是 SPP —— SPP 只承担**上行** mic（mSBC 压缩帧），
 * 下行播报的路子是手机自己发声（参考实现也是这条路，只是它播 URL）。
 *
 * 采样率由云端 TTS provider 声明（内置 `mimo` / `silent` 都是 24 kHz）。
 */
internal class PcmPlayer(
    private val sampleRate: Int = 24_000,
    private val log: (String) -> Unit,
) {

    private companion object {
        /** 积压 / underrun 的采样间隔。一轮播报通常 3–10 s，够看出趋势又不刷屏 */
        const val STATS_EVERY_MS = 5_000L
    }

    private val queue = LinkedBlockingQueue<ByteArray>()
    private var track: AudioTrack? = null
    private var worker: Thread? = null

    @Volatile
    private var running = false

    /** 已写进 AudioTrack 的帧数（含尚在硬件缓冲里的） */
    @Volatile
    private var enqueuedFrames = 0L

    /** 首块**写完**的时刻（`elapsedRealtimeNanos`）与它起始的帧位 */
    private var firstWriteAtNanos = 0L
    private var firstWriteFrames = 0L
    private var firstBlockReported = false
    private var lastStatsAtMs = 0L

    fun start() {
        if (running) return
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            log("播放器：设备不支持 ${sampleRate} Hz 输出（$minBuffer）")
            return
        }
        // 缓冲取系统最小值。
        //
        // 原来这里是 200 ms（`max(minBuffer, sampleRate/5*2)`），理由是「太小会断续」。
        // 实测云端下行是 **4–6 倍速突发**（真机档案：2.9 s 内能把 10.5 s 音频全推下来），
        // 写入线程永远有积压可写，根本不会 underrun —— 那个 200 ms 是白付的。
        // 而这个缓冲恰好是 `flush()` 能丢掉的上限，也就是**打断延迟的下限**：
        // 越小，用户插话时闭嘴越快。手机上还有 A2DP 自己的缓冲托底。
        val bufferBytes = minBuffer
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // 用 MEDIA 而不是 ASSISTANT：后者走的是「助手/通话」那一路音量，
                        // 用户按媒体音量键根本调不到它 —— 这就是「音量偏小」的一半原因。
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            log("播放器创建失败：${e.message}")
            return
        }
        track = created
        running = true
        created.setVolume(1.0f)
        created.play()
        // 请求值与实际值可能不同：A2DP 路径常被系统按 deep buffer 分配更大的缓冲。
        // 只 log 请求值会让人以为缓冲是 43 ms，而实际可能是它的几倍。
        log(
            "播放器就绪 ${sampleRate} Hz / 请求 ${bufferBytes}B / " +
                "实际 ${created.bufferSizeInFrames * 2}B（${created.bufferSizeInFrames} 帧）",
        )
        log("播放器路由 ${deviceLabel(created.routedDevice)}")

        enqueuedFrames = 0
        firstWriteAtNanos = 0
        firstWriteFrames = 0
        firstBlockReported = false
        lastStatsAtMs = 0
        worker = Thread({
            while (running) {
                val chunk = try {
                    queue.take()
                } catch (e: InterruptedException) {
                    break
                }
                if (!running) break
                try {
                    val framesBefore = enqueuedFrames
                    created.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    enqueuedFrames += chunk.size / 2L
                    if (firstWriteAtNanos == 0L) {
                        firstWriteAtNanos = SystemClock.elapsedRealtimeNanos()
                        firstWriteFrames = framesBefore
                    }
                    sampleStats(created)
                } catch (e: Exception) {
                    log("播放失败：${e.message}")
                }
            }
        }, "voice-player").apply { isDaemon = true }
        worker?.start()
    }

    /**
     * 每 [STATS_EVERY_MS] 采一次：AudioTrack 内积压多少、有没有 underrun。
     *
     * 积压 = 已写入 − 已出声。这是「手机侧出口税」里 SDK 能看见的那一段；再往后
     * （A2DP 编码、蓝牙链路、眼镜 sink 与功放）SDK 拿不到，只能靠声学测量。
     */
    private fun sampleStats(track: AudioTrack) {
        val nowMs = SystemClock.elapsedRealtime()
        if (lastStatsAtMs == 0L) {
            lastStatsAtMs = nowMs
            return
        }
        if (nowMs - lastStatsAtMs < STATS_EVERY_MS) return
        lastStatsAtMs = nowMs

        val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val pending = (enqueuedFrames - played).coerceAtLeast(0L)
        log(
            "播放器积压 ${pending * 1000 / sampleRate}ms（$pending 帧）" +
                " 缓冲 ${track.bufferSizeInFrames} 帧 underrun=${track.underrunCount}",
        )
        reportFirstBlock(track)
    }

    /**
     * 首块「写入 → HAL 呈现」的耗时。
     *
     * `getTimestamp` 的 `framePosition` 是 HAL 已经呈现到的帧位，它追上首块起点时，
     * `nanoTime` 与写入时刻之差就是 AudioTrack 这一段的税（含它自己的缓冲）。
     * **A2DP 链路与眼镜 sink 不在这段里** —— 那部分声学测量才看得见。
     */
    private fun reportFirstBlock(track: AudioTrack) {
        if (firstBlockReported || firstWriteAtNanos == 0L) return
        val timestamp = AudioTimestamp()
        if (!track.getTimestamp(timestamp)) return
        if (timestamp.framePosition < firstWriteFrames) return
        firstBlockReported = true
        val deltaMs = (timestamp.nanoTime - firstWriteAtNanos) / 1_000_000
        log("首块出口 ${deltaMs}ms（写入 → HAL 呈现）")
    }

    private fun deviceLabel(info: AudioDeviceInfo?): String {
        if (info == null) return "未知"
        return when (info.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手机外放"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙 A2DP（眼镜）"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙 SCO"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            else -> "type=${info.type} ${info.productName}"
        }
    }

    fun write(pcm: ByteArray) {
        if (running) queue.offer(pcm)
    }

    /** 打断：把还没播的和排队的一起丢掉。 */
    fun flush() {
        queue.clear()
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (e: Exception) {
            log("播放器 flush 失败：${e.message}")
        }
        // flush 会把 playbackHeadPosition 归零，首块探针的帧位基准同时失效
        enqueuedFrames = 0
        firstWriteAtNanos = 0
        firstWriteFrames = 0
        firstBlockReported = false
    }

    /**
     * 还有多少毫秒没播完。
     *
     * 用 `AudioTrack.getPlaybackHeadPosition()`（**已经真正出声**的帧数）而不是
     * 「已写入的字节数」—— 后者在云端一次性把整轮音频推下来时会立刻到顶，
     * 于是指示灯提前熄灭（真机就是这么翻的：常亮只闪了一下）。
     */
    fun remainingMs(): Long {
        val t = track ?: return 0
        val played = try {
            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (e: Exception) {
            return 0
        }
        val pending = enqueuedFrames - played
        return if (pending <= 0) 0 else pending * 1000 / sampleRate
    }

    fun release() {
        running = false
        worker?.interrupt()
        worker = null
        queue.clear()
        try {
            track?.stop()
            track?.release()
        } catch (e: Exception) {
            // 已经释放过
        }
        track = null
    }
}
