package st.moe.mimoe.media

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Full-size media over Wi-Fi Direct (P2P), matching the reference implementation architecture.
 * Phone = group owner; glasses join after EnableWiFiP2PGC (System 99) and serve HTTP on port 8080.
 */
@RequiresApi(29)
@SuppressLint("MissingPermission")
class MediaSync(private val context: Context) {
    data class Group(val ssid: String, val password: String, val frequency: Int)
    data class RemoteFile(
        val identifier: String, val fileName: String, val url: String, val mimeType: String,
        val size: Long, val md5: String, val fileAdded: Long,
    ) {
        val plain: Boolean get() = !mimeType.endsWith("/zip") && !mimeType.endsWith("/folder")
        val isAudio: Boolean get() = mimeType == "audio/ogg"
        val name: String get() = fileName.ifEmpty { url.substringAfterLast('/') }
            .let { if (isAudio && !it.endsWith(".ogg", ignoreCase = true)) "$it.ogg" else it }
    }

    private val manager = context.getSystemService(WifiP2pManager::class.java) ?: error("Wi-Fi Direct not supported")
    private val channel = manager.initialize(context, Looper.getMainLooper(), null)
        ?: error("Wi-Fi Direct channel unavailable (check Wi-Fi/location permissions)")

    private suspend fun action(block: (WifiP2pManager.ActionListener) -> Unit) = suspendCancellableCoroutine { c ->
        block(object : WifiP2pManager.ActionListener {
            override fun onSuccess() = c.resume(Unit)
            override fun onFailure(reason: Int) = c.resumeWithException(IllegalStateException("Wi-Fi P2P failure reason=$reason"))
        })
    }

    suspend fun removeGroup() = runCatching { action { manager.removeGroup(channel, it) } }

    suspend fun createGroup(): Group {
        removeGroup()
        val chars = ('A'..'Z') + ('a'..'z') + ('0'..'9')
        val group = Group(
            ssid = "DIRECT-" + java.util.UUID.randomUUID().toString().take(8),
            password = (1..8).map { chars.random() }.joinToString(""),
            frequency = listOf(5745, 5765, 5785, 5805).random(),
        )
        val config = WifiP2pConfig.Builder()
            .setNetworkName(group.ssid).setPassphrase(group.password)
            .setGroupOperatingFrequency(group.frequency).build()
        action { manager.createGroup(channel, config, it) }
        return group
    }

    fun close() { if (Build.VERSION.SDK_INT >= 27) channel.close() }

    /** Save input stream to phone's public MediaStore or App Media Dir. */
    fun saveToGallery(name: String, timestamp: Long, input: InputStream) {
        val resolver = context.contentResolver
        val isVideo = name.endsWith(".mp4", ignoreCase = true)
        val isAudio = name.endsWith(".ogg", ignoreCase = true)

        val uri = when {
            isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            isAudio -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, when {
                isVideo -> "video/mp4"
                isAudio -> "audio/ogg"
                name.endsWith(".heic", ignoreCase = true) -> "image/heic"
                else -> "image/jpeg"
            })
            if (timestamp > 0) {
                put(MediaStore.MediaColumns.DATE_ADDED, timestamp / 1000)
                put(MediaStore.MediaColumns.DATE_MODIFIED, timestamp / 1000)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, when {
                    isVideo -> Environment.DIRECTORY_MOVIES + "/XiaomiGlasses"
                    isAudio -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Environment.DIRECTORY_RECORDINGS + "/XiaomiGlasses"
                    } else {
                        Environment.DIRECTORY_MUSIC + "/XiaomiGlasses"
                    }
                    else -> Environment.DIRECTORY_PICTURES + "/XiaomiGlasses"
                })
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val itemUri = resolver.insert(uri, values) ?: return
        try {
            val out = resolver.openOutputStream(itemUri)
                ?: throw IOException("openOutputStream returned null for $itemUri")
            out.use { input.copyTo(it) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
            }
        } catch (e: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw e
        }
    }

    companion object {
        private fun get(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000; readTimeout = 15_000
        }

        fun getText(url: String) = get(url).run {
            try {
                val code = responseCode
                if (code !in 200..299) throw IOException("HTTP $code for $url")
                inputStream.bufferedReader().readText()
            } finally {
                disconnect()
            }
        }

        /** GET /v1/filelists: JSON array of 参考实现. */
        fun listFiles(ip: String): List<RemoteFile> = parseList(getText("http://$ip:8080/v1/filelists"))

        /** Folder bundle (image/folder, video/folder): GET /v1/<url> returns the children list. */
        fun listFolder(ip: String, folder: RemoteFile): List<RemoteFile> = parseList(getText("http://$ip:8080/v1/${folder.url}"))

        private fun parseList(text: String): List<RemoteFile> {
            val array = JSONArray(text)
            return (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                RemoteFile(o.optString("identifier"), o.optString("fileName"), o.optString("url"), o.optString("mimeType"),
                    o.optLong("size"), o.optString("md5sum"), o.optLong("fileAdded"))
            }
        }

        /**
         * Picks the usable file inside a folder bundle (device 2026-10-12):
         * video/folder = one .mp4 + EIS gyro/meta (stabilisation skipped);
         * image/folder = N full-res .heic frames for Xiaomi multi-frame merge (we keep one ev0 frame).
         * Returns the child and the gallery name.
         */
        fun pickFromFolder(folder: RemoteFile, children: List<RemoteFile>): Pair<RemoteFile, String>? {
            val ext = { f: RemoteFile -> f.url.substringAfterLast('.', "").lowercase() }
            return if (folder.mimeType.startsWith("video")) {
                children.firstOrNull { ext(it) == "mp4" }?.let { it to "${folder.name}.mp4" }
            } else {
                val frames = children.filter { ext(it) in setOf("heic", "jpg", "jpeg") }.sortedBy { it.url }
                val frame = frames.firstOrNull { "ev0_" in it.url } ?: frames.firstOrNull()
                frame?.let { it to "${folder.name}.${ext(it)}" }
            }
        }

        /** Downloads to [dest] and verifies md5sum (when given). Throws on mismatch. */
        fun download(ip: String, file: RemoteFile, dest: File, progress: (Long) -> Unit) {
            val url = "http://$ip:8080/v1/files/${file.url}"
            val connection = get(url)
            try {
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("HTTP $code for $url")
                val digest = MessageDigest.getInstance("MD5")
                try {
                    connection.inputStream.use { input ->
                        dest.outputStream().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buffer); if (n < 0) break
                                out.write(buffer, 0, n); digest.update(buffer, 0, n); total += n; progress(total)
                            }
                        }
                    }
                } catch (e: Exception) {
                    dest.delete()
                    throw e
                }
                val md5 = digest.digest().joinToString("") { "%02x".format(it) }
                if (file.md5.isNotEmpty() && !file.md5.equals(md5, ignoreCase = true)) {
                    dest.delete(); error("MD5 mismatch for ${file.name}: got $md5, expected ${file.md5}")
                }
            } finally { connection.disconnect() }
        }
    }
}
