package st.moe.mimoe

import java.net.URLDecoder

/**
 * 配对串解析：服务端 `npm run pair -- new` 打印的 `dshpet://pair?...`。
 *
 * 只认两端都已实现的字段：`host` / `port` / `tls` / `token` / `device`。
 */
internal object Pairing {

    const val SCHEME = "dshpet://pair"

    data class Fields(
        val host: String,
        val port: Int,
        val tls: Boolean,
        val token: String,
        val device: String?,
    )

    sealed class Result {
        data class Ok(val fields: Fields) : Result()
        data class Err(val reason: String) : Result()
    }

    fun parse(raw: String): Result {
        val text = raw.trim()
        if (!text.startsWith("$SCHEME?", ignoreCase = true)) {
            return Result.Err("不是配对串：应以 $SCHEME? 开头")
        }
        val query = text.substring(SCHEME.length + 1)
        val map = HashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = decode(pair.substring(0, eq))
            val value = decode(pair.substring(eq + 1))
            map[key] = value
        }

        val host = map["host"]?.trim().orEmpty()
        if (host.isEmpty()) {
            return Result.Err("配对串缺 host")
        }
        val portRaw = map["port"]?.trim().orEmpty()
        val port = portRaw.toIntOrNull()
        if (port == null || port !in 1..65535) {
            return Result.Err("配对串的 port 不是合法端口：$portRaw")
        }
        val token = map["token"]?.trim().orEmpty()
        if (token.isEmpty()) {
            return Result.Err("配对串缺 token")
        }
        val device = map["device"]?.trim()?.takeIf { it.isNotEmpty() }
        return Result.Ok(Fields(host, port, map["tls"] == "1", token, device))
    }

    /**
     * 云端 token 与眼镜 token（32 位 hex）用途不同；提前提醒用户别填混。
     */
    fun looksLikeGlassesToken(token: String): Boolean {
        val clean = token.trim()
        return clean.length == 32 && clean.all { it in "0123456789abcdefABCDEF" }
    }

    private fun decode(value: String): String =
        try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: IllegalArgumentException) {
            value
        }
}
