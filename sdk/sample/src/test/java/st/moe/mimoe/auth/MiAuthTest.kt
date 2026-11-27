package st.moe.mimoe.auth

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import st.moe.mimoe.auth.MiniJson.arr
import st.moe.mimoe.auth.MiniJson.boolOrNull
import st.moe.mimoe.auth.MiniJson.longOrNull
import st.moe.mimoe.auth.MiniJson.obj
import st.moe.mimoe.auth.MiniJson.str

// ---------------------------------------------------------------------------
// 共享夹具：账号/设备接口的假数据全部在运行时拼出来，源码里不出现真实密钥、
// 固定 32 位十六进制串或 MAC 形态的字面量。
// ---------------------------------------------------------------------------

private const val NOW_MS = 1_700_000_040_000L // 分钟整点，便于验证 nonce 的取整
private const val USER_ID = "1001"
private const val CUSER_ID = "c-1001"
private const val SERVICE_TOKEN = "secret_service_token_value"
private const val PASS_TOKEN = "secret_acct_only"
private const val IDENTITY_SESSION = "should_not_leak"
private const val ICK_VALUE = "ick_identity_session"
private const val DID = "did-0001"
private const val MODEL = "MJT-01"
private const val NAME = "Smart Glasses"
private const val AUTH_KEY = "rwelJuWBFJxmbMKD"
private const val LIST_PATH = "/glasses/source/get_source_list"
private const val LIST_PAYLOAD = """{"model":"","page_size":100,"status":1}"""
private const val JSON_PREFIX = "&&&START&&&"

/** 朴素 KSA + PRGA，只用于和 [Rc4Drop1024] 逐字节对照。 */
private fun naiveRc4(key: ByteArray, data: ByteArray, drop: Int): ByteArray {
    val state = IntArray(256) { it }
    var j = 0
    for (i in 0 until 256) {
        j = (j + state[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
        val tmp = state[i]
        state[i] = state[j]
        state[j] = tmp
    }
    var x = 0
    var y = 0
    fun nextKeyByte(): Int {
        x = (x + 1) and 0xFF
        y = (y + state[x]) and 0xFF
        val tmp = state[x]
        state[x] = state[y]
        state[y] = tmp
        return state[(state[x] + state[y]) and 0xFF]
    }
    repeat(drop) { nextKeyByte() }
    return ByteArray(data.size) { index -> (data[index].toInt() xor nextKeyByte()).toByte() }
}

private fun sha1(text: String): ByteArray =
    MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))

private fun readBe32(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

private fun parsePairs(raw: String): Map<String, String> {
    if (raw.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (part in raw.split("&")) {
        if (part.isEmpty()) continue
        val key = URLDecoder.decode(part.substringBefore('='), "UTF-8")
        val value = URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
        out[key] = value
    }
    return out
}

/** 内存版 AuthStore，与 Android 的 SharedPreferences 无耦合。 */
private class MemoryStore : AuthStore {
    private val values = LinkedHashMap<String, String>()

    override fun getString(key: String): String? = values[key]

    override fun putString(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

private class Reply(
    val code: Int,
    val body: String = "",
    val cookies: List<String> = emptyList(),
)

private class RecordedRequest(
    val method: String,
    val path: String,
    val rawQuery: String,
    private val headers: Map<String, List<String>>,
    val body: String,
) {
    val query: Map<String, String> = parsePairs(rawQuery)
    val form: Map<String, String> = parsePairs(body)

    fun header(name: String): String? = headers[name.lowercase(Locale.US)]?.firstOrNull()
}

/**
 * 回环 HTTP 服务端：记录每个请求，由测试用 [router] 决定响应。
 *
 * 只认「一个连接一个请求」，响应一定带 `Connection: close`，把 keep-alive 的复杂度挡在外面。
 * 服务端断言跑在接收线程上，抛出的异常不会直接让测试失败，所以先收集到 [failures]，
 * 再由 runScenario 在测试线程上重新抛出。
 */
private class TestServer {
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val failures = CopyOnWriteArrayList<Throwable>()
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val worker = Thread({ acceptLoop() }, "mi-auth-test-server")
    val origin: String = "http://127.0.0.1:${socket.localPort}"

    @Volatile
    var router: (RecordedRequest) -> Reply = { Reply(404) }

    init {
        worker.isDaemon = true
        worker.start()
    }

    fun checkFailures() {
        failures.firstOrNull()?.let { throw it }
    }

    fun close() {
        runCatching { socket.close() }
        worker.join(1_000)
    }

    private fun acceptLoop() {
        while (!socket.isClosed) {
            val connection = try {
                socket.accept()
            } catch (e: IOException) {
                return
            }
            connection.use { handle(it) }
        }
    }

    private fun handle(connection: Socket) {
        try {
            val input = connection.getInputStream()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val first = lines.first().split(" ")
            val target = first.getOrElse(1) { "/" }
            val headers = LinkedHashMap<String, MutableList<String>>()
            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                val name = line.substringBefore(':').trim().lowercase(Locale.US)
                val value = line.substringAfter(':').trim()
                headers.getOrPut(name) { mutableListOf() }.add(value)
            }
            val length = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
            val body = String(readFully(input, length), Charsets.UTF_8)

            val request = RecordedRequest(
                method = first.firstOrNull() ?: "",
                path = target.substringBefore('?'),
                rawQuery = target.substringAfter('?', ""),
                headers = headers,
                body = body,
            )
            requests.add(request)
            writeReply(connection.getOutputStream(), router(request))
        } catch (e: Throwable) {
            failures.add(e)
            runCatching { writeReply(connection.getOutputStream(), Reply(500, "{}")) }
        }
    }

    private fun readHead(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        val window = IntArray(4) { -1 }
        while (true) {
            val next = input.read()
            if (next < 0) {
                return if (out.size() == 0) null else String(out.toByteArray(), Charsets.ISO_8859_1)
            }
            out.write(next)
            window[0] = window[1]
            window[1] = window[2]
            window[2] = window[3]
            window[3] = next
            if (window[0] == 13 && window[1] == 10 && window[2] == 13 && window[3] == 10) {
                return String(out.toByteArray(), Charsets.ISO_8859_1)
            }
        }
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(out, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == length) out else out.copyOf(offset)
    }

    private fun writeReply(out: OutputStream, reply: Reply) {
        val bytes = reply.body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
            .append("HTTP/1.1 ").append(reply.code).append(' ').append(reasonOf(reply.code)).append("\r\n")
            .append("Content-Type: application/json; charset=utf-8\r\n")
            .append("Content-Length: ").append(bytes.size).append("\r\n")
            .append("Connection: close\r\n")
        for (cookie in reply.cookies) {
            head.append("Set-Cookie: ").append(cookie).append("\r\n")
        }
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun reasonOf(code: Int): String = when (code) {
        200 -> "OK"
        404 -> "Not Found"
        500 -> "Internal Server Error"
        else -> "Status"
    }
}

class MiAuthTest {

    private val securityBytes = ByteArray(16) { (it + 1).toByte() }
    private val securityB64 = MiCloudCrypto.b64e(securityBytes)
    private val tokenBytes = ByteArray(16) { (it + 0x40).toByte() }
    private val irBytes = ByteArray(8) { (it + 0x11).toByte() }
    private val testMac = listOf("0A", "1B", "2C", "3D", "4E", "5F").joinToString(":")
    private val userAgentPattern = Regex(
        """^Android-7\.1\.1-1\.0\.0-ONEPLUS A3010-136-[0-9a-fA-F]{16} APP/xiaomi\.smarthome APPV/62830$""",
    )

    private fun json(vararg pairs: Pair<String, Any?>): String =
        MiniJson.stringify(linkedMapOf<String, Any?>(*pairs))

    private fun requireB64(text: String): ByteArray =
        MiCloudCrypto.b64d(text) ?: throw IllegalStateException("不是合法 Base64")

    private fun newManager(server: TestServer, store: MemoryStore = MemoryStore()): MiAuthManager =
        MiAuthManager(
            store = store,
            accountOrigin = server.origin,
            iotOrigin = server.origin,
            clockMs = { NOW_MS },
        )

    private fun sessionJson(origin: String, location: String): String =
        JSON_PREFIX + json(
            "ssecurity" to securityB64,
            "location" to "$origin$location",
            "userId" to USER_ID,
            "cUserId" to CUSER_ID,
            "code" to 0,
        )

    private fun loginParamsJson(): String =
        JSON_PREFIX + json("callback" to "cb", "qs" to "q=1", "_sign" to "sg")

    private fun credentialJson(): Map<String, Any?> = linkedMapOf(
        "sid" to DID,
        "model" to MODEL,
        "name" to NAME,
        "detail" to linkedMapOf<String, Any?>(
            "mac" to testMac,
            "encrypt_key" to MiCloudCrypto.b64e(tokenBytes),
            "irq_key" to MiCloudCrypto.b64e(irBytes),
        ),
    )

    private fun auth(): Auth = Auth(
        userId = USER_ID,
        cUserId = CUSER_ID,
        ssecurity = securityB64,
        serviceToken = SERVICE_TOKEN,
    )

    private fun expectedIotCookie(): String =
        "serviceToken=$SERVICE_TOKEN; userId=$USER_ID; cUserId=$CUSER_ID; auth_key=$AUTH_KEY; locale=zh_CN"

    /** 按请求里的 `_nonce` 复算密钥，再用新实例加密响应。 */
    private fun encryptedReply(request: RecordedRequest, plaintext: String): Reply {
        val nonce = requireB64(request.form.getValue("_nonce"))
        val key = MiCloudCrypto.deriveSignedKey(securityB64, nonce)
        val cipher = Rc4Drop1024(key).crypt(plaintext.toByteArray(Charsets.UTF_8))
        return Reply(200, MiCloudCrypto.b64e(cipher))
    }

    /** 设备列表服务端的独立验签 + 解密 + 加密切回。 */
    private fun listReply(request: RecordedRequest): Reply {
        val fields = request.form
        val signedKey = MiCloudCrypto.deriveSignedKey(securityB64, requireB64(fields.getValue("_nonce")))
        val keyStr = MiCloudCrypto.b64e(signedKey)
        val encData = fields.getValue("data")
        val encHash = fields.getValue("rc4_hash__")

        // 1) signature 覆盖密文 data + rc4_hash__
        assertEquals(
            MiCloudCrypto.b64e(
                MiCloudCrypto.sign(
                    "POST",
                    LIST_PATH,
                    mapOf("data" to encData, "rc4_hash__" to encHash),
                    keyStr,
                ),
            ),
            fields.getValue("signature"),
        )

        // 2) 同一实例按连续密钥流顺序解密 data → rc4_hash__
        val rc4 = Rc4Drop1024(signedKey)
        val plainData = String(rc4.crypt(requireB64(encData)), Charsets.UTF_8)
        val plainHash = String(rc4.crypt(requireB64(encHash)), Charsets.UTF_8)
        assertEquals(LIST_PAYLOAD, plainData)

        // 3) rc4_hash__ 是明文参数表的签名
        assertEquals(
            MiCloudCrypto.b64e(MiCloudCrypto.sign("POST", LIST_PATH, mapOf("data" to plainData), keyStr)),
            plainHash,
        )

        return encryptedReply(
            request,
            json("code" to 0, "result" to linkedMapOf("list" to listOf(credentialJson()))),
        )
    }

    private fun runScenario(block: (TestServer) -> Unit) {
        val server = TestServer()
        try {
            try {
                block(server)
            } finally {
                server.checkFailures()
            }
        } finally {
            server.close()
        }
    }

    // ------------------------------------------------------------------ A. MiniJson

    @Test
    fun `A1 MiniJson 往返解析与序列化`() {
        val raw = """{"s":"quote=\" back=\\ nl=\n tab=\t uni=\u4E2D","i":42,"neg":-7,"d":3.5,"b":true,"f":false,"n":null,"arr":[1,2,3],"obj":{"k":"v"},"empty":{}}"""
        val parsed = MiniJson.parseObject(raw)

        assertEquals("quote=\" back=\\ nl=\n tab=\t uni=\u4E2D", parsed.str("s"))
        assertEquals(42L, parsed.longOrNull("i"))
        assertEquals(-7L, parsed.longOrNull("neg"))
        assertEquals(3.5, parsed["d"])
        assertEquals(true, parsed.boolOrNull("b"))
        assertEquals(false, parsed.boolOrNull("f"))
        assertTrue(parsed.containsKey("n"))
        assertNull(parsed["n"])
        assertEquals(listOf<Any?>(1L, 2L, 3L), parsed.arr("arr"))
        assertEquals("v", parsed.obj("obj")?.str("k"))
        assertTrue(parsed.obj("empty")!!.isEmpty())

        // 解析 → 序列化 → 再解析，结构必须完全一致
        assertEquals(parsed, MiniJson.parseObject(MiniJson.stringify(parsed)))
        assertEquals(listOf<Any?>(1L, 2L, 3L), MiniJson.parseArray("[1,2,3]"))
        assertEquals("""{"k":"v"}""", MiniJson.stringify(mapOf("k" to "v")))
        assertEquals("""{"k":"a\"b\\c\nd\te"}""", MiniJson.stringify(mapOf("k" to "a\"b\\c\nd\te")))
    }

    @Test
    fun `A2 MiniJson 拒绝非法输入`() {
        assertFailsWith<IllegalArgumentException> { MiniJson.parse("") }
        assertFailsWith<IllegalArgumentException> { MiniJson.parse("""{"a":1""") }
        assertFailsWith<IllegalArgumentException> { MiniJson.parse("""{"a":"b}""") }
        assertFailsWith<IllegalArgumentException> { MiniJson.parse("""[1,2""") }
        assertFailsWith<IllegalArgumentException> { MiniJson.parse("""{"a":1} junk""") }
        assertFailsWith<IllegalArgumentException> { MiniJson.parseArray("""{"a":1}""") }
    }

    // ------------------------------------------------- B. 密码学契约（）

    @Test
    fun `B3 Rc4Drop1024 丢弃前 1024 字节密钥流且必须换新实例解密`() {
        val key = ByteArray(16) { (it + 0x31).toByte() }

        // 与朴素实现逐字节比对：丢弃 1024 与不丢弃必须不同
        val stream = Rc4Drop1024(key).crypt(ByteArray(64))
        assertTrue(stream.contentEquals(naiveRc4(key, ByteArray(64), drop = 1024)))
        assertFalse(stream.contentEquals(naiveRc4(key, ByteArray(64), drop = 0)))

        val plain = "the quick brown fox jumps over the lazy dog".toByteArray(Charsets.UTF_8)
        val cipher = Rc4Drop1024(key).crypt(plain)
        assertFalse(cipher.contentEquals(plain))
        // 新实例解密才能还原（加密和解密各自的密钥流都从 1024 之后开始）
        assertTrue(Rc4Drop1024(key).crypt(cipher).contentEquals(plain))

        // 复用同一实例必然错位，回归验证避坑 #2
        val reused = Rc4Drop1024(key)
        val cipherFromReused = reused.crypt(plain)
        assertFalse(reused.crypt(cipherFromReused).contentEquals(plain))

        assertFailsWith<IllegalArgumentException> { Rc4Drop1024(ByteArray(0)) }
    }

    @Test
    fun `B4 buildNonce 生成 8 加 4 字节大端分钟数`() {
        val random8 = ByteArray(8) { (it * 3 + 1).toByte() }
        val baseMinute = (NOW_MS / 60_000L).toInt()

        val nonce = MiCloudCrypto.buildNonce(random8, NOW_MS)
        assertEquals(12, nonce.size)
        assertTrue(nonce.copyOfRange(0, 8).contentEquals(random8))
        assertEquals(baseMinute, readBe32(nonce, 8))

        // 正偏移跨分钟：分钟数 +1，且大端写入
        val later = MiCloudCrypto.buildNonce(random8, NOW_MS, 60_000L)
        assertEquals(baseMinute + 1, readBe32(later, 8))
        assertEquals((baseMinute + 1) ushr 24 and 0xFF, later[8].toInt() and 0xFF)
        assertEquals((baseMinute + 1) ushr 16 and 0xFF, later[9].toInt() and 0xFF)
        assertEquals((baseMinute + 1) ushr 8 and 0xFF, later[10].toInt() and 0xFF)
        assertEquals((baseMinute + 1) and 0xFF, later[11].toInt() and 0xFF)

        // 负偏移跨分钟：分钟数 -1
        assertEquals(baseMinute - 1, readBe32(MiCloudCrypto.buildNonce(random8, NOW_MS, -1L), 8))

        // 负时间按 floorDiv 取整，而不是截断到 0
        val beforeEpoch = MiCloudCrypto.buildNonce(random8, -1L)
        assertTrue(beforeEpoch.copyOfRange(8, 12).contentEquals(byteArrayOf(-1, -1, -1, -1)))

        assertFailsWith<IllegalArgumentException> { MiCloudCrypto.buildNonce(ByteArray(7), NOW_MS) }
    }

    @Test
    fun `B5 deriveSignedKey 只做一次 SHA-256`() {
        val nonce = ByteArray(12) { (it * 7 + 3).toByte() }
        val derived = MiCloudCrypto.deriveSignedKey(securityB64, nonce)

        val once = MessageDigest.getInstance("SHA-256").digest(securityBytes + nonce)
        val twice = MessageDigest.getInstance("SHA-256").digest(once)

        assertEquals(32, derived.size)
        assertTrue(derived.contentEquals(once))
        // 回归验证避坑 #3：不是二次 SHA-256
        assertFalse(derived.contentEquals(twice))

        assertFailsWith<IllegalArgumentException> { MiCloudCrypto.deriveSignedKey(securityB64, ByteArray(11)) }
        assertFailsWith<IllegalArgumentException> { MiCloudCrypto.deriveSignedKey("not base64 ***", nonce) }
    }

    @Test
    fun `B6 sign 按字典序拼接后取原始 SHA-1`() {
        val params = linkedMapOf("b" to "2", "a" to "1")

        assertTrue(
            sha1("POST&$LIST_PATH&a=1&b=2&key-material")
                .contentEquals(MiCloudCrypto.sign("POST", LIST_PATH, params, "key-material")),
        )
        // method 统一大写，参数按字典序，path 原样
        assertTrue(
            sha1("POST&$LIST_PATH&a=1&b=2&key-material")
                .contentEquals(MiCloudCrypto.sign("post", LIST_PATH, params, "key-material")),
        )
        assertTrue(sha1("GET&/x&k").contentEquals(MiCloudCrypto.sign("GET", "/x", emptyMap(), "k")))
        assertEquals(20, MiCloudCrypto.sign("GET", "/x", emptyMap(), "k").size)
    }

    @Test
    fun `B7 buildSignedForm 六步契约`() {
        val nonce = ByteArray(12) { (it + 5).toByte() }
        val raw = linkedMapOf("data" to LIST_PAYLOAD, "" to "dropped", "blank" to "")
        val signed = MiCloudCrypto.buildSignedForm("POST", LIST_PATH, raw, securityB64, nonce)
        val fields = signed.formFields

        // 空 key / 空 value 被丢弃，字段集合恰好四个
        assertEquals(setOf("data", "rc4_hash__", "signature", "_nonce"), fields.keys)
        assertEquals(listOf("data", "rc4_hash__", "signature", "_nonce"), fields.keys.toList())
        assertFalse(raw.containsKey("rc4_hash__"))

        val keyStr = MiCloudCrypto.b64e(signed.signedKey)
        assertTrue(signed.signedKey.contentEquals(MiCloudCrypto.deriveSignedKey(securityB64, nonce)))

        // 独立用新实例按连续密钥流顺序解密 data → rc4_hash__
        val rc4 = Rc4Drop1024(signed.signedKey)
        val plainData = String(rc4.crypt(requireB64(fields.getValue("data"))), Charsets.UTF_8)
        val plainHash = String(rc4.crypt(requireB64(fields.getValue("rc4_hash__"))), Charsets.UTF_8)
        assertEquals(LIST_PAYLOAD, plainData)
        assertEquals(
            MiCloudCrypto.b64e(MiCloudCrypto.sign("POST", LIST_PATH, mapOf("data" to LIST_PAYLOAD), keyStr)),
            plainHash,
        )

        // signature 覆盖密文 data + rc4_hash__，不含 signature 自身与 _nonce
        assertEquals(
            MiCloudCrypto.b64e(
                MiCloudCrypto.sign(
                    "POST",
                    LIST_PATH,
                    mapOf("data" to fields.getValue("data"), "rc4_hash__" to fields.getValue("rc4_hash__")),
                    keyStr,
                ),
            ),
            fields.getValue("signature"),
        )
        assertEquals(MiCloudCrypto.b64e(nonce), fields.getValue("_nonce"))
    }

    @Test
    fun `B7b buildSignedForm 多键乱序输入仍按排序键连续加密`() {
        val nonce = ByteArray(12) { (it * 2 + 9).toByte() }
        // 故意按非字典序传入，加密顺序必须仍由排序键决定
        val raw = linkedMapOf("z_key" to "val-z", "a_key" to "val-a")
        val signed = MiCloudCrypto.buildSignedForm("POST", LIST_PATH, raw, securityB64, nonce)
        val fields = signed.formFields

        assertEquals(listOf("a_key", "rc4_hash__", "z_key", "signature", "_nonce"), fields.keys.toList())
        assertFalse(raw.containsKey("rc4_hash__"))

        val keyStr = MiCloudCrypto.b64e(signed.signedKey)

        // 第一轮：rc4_hash__ 是明文参数表的签名
        val rc4 = Rc4Drop1024(signed.signedKey)
        val plainA = String(rc4.crypt(requireB64(fields.getValue("a_key"))), Charsets.UTF_8)
        val plainHash = String(rc4.crypt(requireB64(fields.getValue("rc4_hash__"))), Charsets.UTF_8)
        val plainZ = String(rc4.crypt(requireB64(fields.getValue("z_key"))), Charsets.UTF_8)
        assertEquals("val-a", plainA)
        assertEquals("val-z", plainZ)
        assertEquals(
            MiCloudCrypto.b64e(
                MiCloudCrypto.sign(
                    "POST",
                    LIST_PATH,
                    mapOf("a_key" to "val-a", "z_key" to "val-z"),
                    keyStr,
                ),
            ),
            plainHash,
        )

        // 第二轮：signature 覆盖三个密文字段
        assertEquals(
            MiCloudCrypto.b64e(
                MiCloudCrypto.sign(
                    "POST",
                    LIST_PATH,
                    mapOf(
                        "a_key" to fields.getValue("a_key"),
                        "rc4_hash__" to fields.getValue("rc4_hash__"),
                        "z_key" to fields.getValue("z_key"),
                    ),
                    keyStr,
                ),
            ),
            fields.getValue("signature"),
        )
    }

    @Test
    fun `B8 decryptResponse 用独立实例还原 JSON`() {
        val key = ByteArray(16) { (it + 0x21).toByte() }
        val plain = """{"code":0,"result":{"list":[]}}"""
        val cipher = MiCloudCrypto.b64e(Rc4Drop1024(key).crypt(plain.toByteArray(Charsets.UTF_8)))

        assertEquals(plain, MiCloudCrypto.decryptResponse(key, cipher))
        assertEquals("""{"a":1}""", MiCloudCrypto.decryptResponse(
            key,
            MiCloudCrypto.b64e(Rc4Drop1024(key).crypt("""{"a":1}""".toByteArray(Charsets.UTF_8))),
        ))

        assertFailsWith<IllegalArgumentException> { MiCloudCrypto.decryptResponse(key, "@@@@") }
        assertFailsWith<IllegalArgumentException> { MiCloudCrypto.decryptResponse(key, "   ") }
    }

    @Test
    fun `B9 decodeEncryptKey 支持 Base64 与十六进制回退`() {
        val key = ByteArray(16) { (it * 5 + 1).toByte() }

        assertTrue(MiCloudCrypto.decodeEncryptKey(MiCloudCrypto.b64e(key)).contentEquals(key))

        // 十六进制串由程序生成，源码里不写 32 位十六进制字面量
        val hex = MiCloudCrypto.bytesToHexLower(key)
        assertEquals(32, hex.length)
        assertTrue(MiCloudCrypto.decodeEncryptKey(hex).contentEquals(key))
        assertTrue(MiCloudCrypto.decodeEncryptKey(hex.uppercase(Locale.US)).contentEquals(key))

        // 长度不对 / 非法字符一律返回空 ByteArray
        assertEquals(0, MiCloudCrypto.decodeEncryptKey(MiCloudCrypto.b64e(ByteArray(8))).size)
        assertEquals(0, MiCloudCrypto.decodeEncryptKey("z".repeat(32)).size)
        assertEquals(0, MiCloudCrypto.decodeEncryptKey("   ").size)
    }

    @Test
    fun `B10 md5HexUpper 与 stripJsonPrefix`() {
        val password = "correct horse battery staple"
        val expected = MiCloudCrypto.bytesToHexLower(
            MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8)),
        ).uppercase(Locale.US)

        assertEquals(expected, MiCloudCrypto.md5HexUpper(password))
        assertEquals(32, expected.length)
        assertTrue(MiCloudCrypto.md5HexUpper("a").all { it in '0'..'9' || it in 'A'..'F' })

        assertEquals("""{"a":1}""", MiCloudCrypto.stripJsonPrefix("""&&&START&&&{"a":1}"""))
        assertEquals("""{"a":1}""", MiCloudCrypto.stripJsonPrefix("""  {"a":1}  """))
        assertEquals("body", MiCloudCrypto.stripJsonPrefix("prefix-body", prefix = "prefix-"))
    }

    @Test
    fun `B10b redactSecret 只留前四位与长度`() {
        assertEquals("(empty)", MiCloudCrypto.redactSecret(""))
        assertEquals("abcd...(len=10)", MiCloudCrypto.redactSecret("abcdefghij"))
        assertEquals("abc...(len=3)", MiCloudCrypto.redactSecret("abc"))
    }

    @Test
    fun `B11 无 padding Base64 可解码且长度余一视为非法`() {
        val key = ByteArray(16) { (it * 11 + 3).toByte() }
        val padded = MiCloudCrypto.b64e(key)
        val unpadded = padded.trimEnd('=')
        assertEquals(22, unpadded.length)
        assertEquals(2, padded.length - unpadded.length)

        assertTrue(requireB64(unpadded).contentEquals(key))
        assertEquals(0, requireB64("").size)
        assertEquals(0, requireB64(" \r\n\t").size)

        // deriveSignedKey 与 decodeEncryptKey 也必须容忍被裁掉 padding 的输入
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val unpaddedSecurity = securityB64.trimEnd('=')
        assertTrue(
            MiCloudCrypto.deriveSignedKey(unpaddedSecurity, nonce)
                .contentEquals(MiCloudCrypto.deriveSignedKey(securityB64, nonce)),
        )
        assertTrue(MiCloudCrypto.decodeEncryptKey(unpadded).contentEquals(key))

        // 合法 Base64 的长度不可能余 1
        assertNull(MiCloudCrypto.b64d("A"))
        assertNull(MiCloudCrypto.b64d("AAAAA"))
        assertEquals(0, MiCloudCrypto.decodeEncryptKey("A").size)
    }

    // ------------------------------------------------ C. 端到端协议（）

    @Test
    fun `C11 阶段 A 到阶段 B 闭环：Cookie 白名单与验签`() {
        runScenario { server ->
            server.router = { req ->
                when (req.path) {
                    "/pass/serviceLogin" -> {
                        assertEquals("GET", req.method)
                        assertEquals("health-glasses", req.query["sid"])
                        assertEquals("true", req.query["_json"])
                        Reply(200, loginParamsJson())
                    }

                    "/pass/serviceLoginAuth2" -> {
                        assertEquals("POST", req.method)
                        assertTrue(req.rawQuery.isEmpty())
                        assertEquals("health-glasses", req.form["sid"])
                        assertEquals("user@example.com", req.form["user"])
                        assertEquals(
                            MiCloudCrypto.bytesToHexLower(
                                MessageDigest.getInstance("MD5")
                                    .digest("pw-123456".toByteArray(Charsets.UTF_8)),
                            ).uppercase(Locale.US),
                            req.form["hash"],
                        )
                        assertEquals("cb", req.form["callback"])
                        assertEquals("q=1", req.form["qs"])
                        assertEquals("sg", req.form["_sign"])
                        assertEquals("true", req.form["_json"])
                        assertTrue(userAgentPattern.matches(req.header("User-Agent").orEmpty()))
                        Reply(
                            200,
                            json(
                                "code" to 0,
                                "ssecurity" to securityB64,
                                "location" to "${server.origin}/login/ok",
                                "userId" to USER_ID,
                                "cUserId" to CUSER_ID,
                            ),
                        )
                    }

                    "/login/ok" -> {
                        assertEquals("GET", req.method)
                        Reply(
                            200,
                            json("code" to 0),
                            listOf(
                                "serviceToken=$SERVICE_TOKEN; Path=/; Max-Age=3600",
                                "passToken=$PASS_TOKEN; Path=/; Max-Age=3600",
                                "identity_session=$IDENTITY_SESSION; Path=/; Max-Age=3600",
                                "foreign=example; Domain=example.com; Path=/; Max-Age=3600",
                            ),
                        )
                    }

                    LIST_PATH -> {
                        assertEquals("POST", req.method)
                        // 不含任何查询串
                        assertTrue(req.rawQuery.isEmpty())
                        // IoT 请求只带手工拼的五项 Cookie，不得混入账号侧 cookie
                        assertEquals(expectedIotCookie(), req.header("Cookie"))
                        assertFalse(req.header("Cookie").orEmpty().contains("passToken"))
                        assertFalse(req.header("Cookie").orEmpty().contains("identity_session"))
                        listReply(req)
                    }

                    else -> Reply(404)
                }
            }

            val manager = newManager(server)
            val result = manager.login("user@example.com", "pw-123456")
            val loginAuth = assertIs<LoginResult.Done>(result).auth

            assertEquals(USER_ID, loginAuth.userId)
            assertEquals(CUSER_ID, loginAuth.cUserId)
            assertEquals(securityB64, loginAuth.ssecurity)
            assertEquals(SERVICE_TOKEN, loginAuth.serviceToken)

            val credentials = manager.fetchGlasses(loginAuth)
            assertEquals(1, credentials.size)
            val credential = credentials.single()
            assertEquals(DID, credential.did)
            assertEquals(MODEL, credential.model)
            assertEquals(NAME, credential.name)
            assertEquals(testMac, credential.mac)
            assertTrue(credential.tokenKey.contentEquals(tokenBytes))
            assertTrue(credential.irKey.contentEquals(irBytes))
            assertTrue(credential.hasValidToken)
        }
    }

    @Test
    fun `C12 已有会话直接复用不发第二次登录`() {
        runScenario { server ->
            server.router = { req ->
                when (req.path) {
                    "/pass/serviceLogin" -> Reply(200, sessionJson(server.origin, "/login/ok"))
                    "/login/ok" -> Reply(
                        200,
                        json("code" to 0),
                        listOf("serviceToken=$SERVICE_TOKEN; Path=/; Max-Age=3600"),
                    )

                    else -> Reply(404)
                }
            }

            val manager = newManager(server)
            val result = manager.login("user@example.com", "pw")
            val loginAuth = assertIs<LoginResult.Done>(result).auth

            assertEquals(USER_ID, loginAuth.userId)
            assertEquals(SERVICE_TOKEN, loginAuth.serviceToken)
            assertTrue(server.requests.none { it.path == "/pass/serviceLoginAuth2" })
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun `C13 二次验证邮件与短信通道闭环`() {
        runScenario { server ->
            var serviceLoginCount = 0

            server.router = { req ->
                when (req.path) {
                    "/pass/serviceLogin" -> {
                        serviceLoginCount += 1
                        if (serviceLoginCount == 1) {
                            Reply(200, loginParamsJson())
                        } else {
                            Reply(200, sessionJson(server.origin, "/login/second"))
                        }
                    }

                    "/pass/serviceLoginAuth2" -> Reply(
                        200,
                        json(
                            "code" to 0,
                            "notificationUrl" to "${server.origin}/identity/notice?context=ctx123",
                        ),
                    )

                    "/identity/notice" -> {
                        assertEquals("GET", req.method)
                        assertEquals("ctx123", req.query["context"])
                        Reply(
                            200,
                            json("code" to 0),
                            listOf("identity_session=$ICK_VALUE; Path=/; Max-Age=3600"),
                        )
                    }

                    "/identity/list" -> {
                        assertEquals("health-glasses", req.query["sid"])
                        assertEquals("0", req.query["supportedMask"])
                        assertEquals("ctx123", req.query["context"])
                        Reply(200, json("options" to listOf(4, 8), "flag" to 12))
                    }

                    "/identity/auth/sendEmailTicket" -> {
                        assertEquals("POST", req.method)
                        assertEquals(NOW_MS.toString(), req.query["_dc"])
                        assertEquals(MiAuthManager.SID, req.query["sid"])
                        assertEquals("ctx123", req.query["context"])
                        assertEquals("0", req.query["mask"])
                        assertEquals("en_US", req.query["_locale"])
                        assertEquals("0", req.form["retry"])
                        assertEquals("", req.form["icode"])
                        assertEquals("true", req.form["_json"])
                        assertEquals(ICK_VALUE, req.form["ick"])
                        Reply(200, json("code" to 0))
                    }

                    "/identity/auth/sendPhoneTicket" -> {
                        assertEquals("POST", req.method)
                        assertEquals(NOW_MS.toString(), req.query["_dc"])
                        assertEquals(MiAuthManager.SID, req.query["sid"])
                        assertEquals("ctx123", req.query["context"])
                        assertEquals("0", req.query["mask"])
                        assertEquals("en_US", req.query["_locale"])
                        assertEquals(ICK_VALUE, req.form["ick"])
                        Reply(200, json("code" to 0))
                    }

                    "/identity/auth/verifyEmail" -> {
                        assertEquals("POST", req.method)
                        assertEquals("8", req.query["_flag"])
                        assertEquals("true", req.query["_json"])
                        assertEquals(NOW_MS.toString(), req.query["_dc"])
                        assertEquals(MiAuthManager.SID, req.query["sid"])
                        assertEquals("ctx123", req.query["context"])
                        assertEquals("0", req.query["mask"])
                        assertEquals("en_US", req.query["_locale"])
                        assertEquals("8", req.form["_flag"])
                        assertEquals("654321", req.form["ticket"])
                        assertEquals("true", req.form["trust"])
                        assertEquals("true", req.form["_json"])
                        assertEquals(ICK_VALUE, req.form["ick"])
                        Reply(
                            200,
                            json("code" to 0, "location" to "${server.origin}/identity/verified"),
                        )
                    }

                    "/identity/verified" -> Reply(200, json("code" to 0))

                    "/login/second" -> Reply(
                        200,
                        json("code" to 0),
                        listOf("serviceToken=$SERVICE_TOKEN; Path=/; Max-Age=3600"),
                    )

                    else -> Reply(404)
                }
            }

            val manager = newManager(server)
            val needsCode = assertIs<LoginResult.NeedsCode>(manager.login("user@example.com", "pw"))
            assertTrue(needsCode.email)
            assertTrue(needsCode.sms)

            manager.requestChallengeCode(viaEmail = true)
            manager.requestChallengeCode(viaEmail = false)

            val verified = manager.verifyChallengeCode("654321", viaEmail = true)
            assertEquals(USER_ID, verified.userId)
            assertEquals(CUSER_ID, verified.cUserId)
            assertEquals(securityB64, verified.ssecurity)
            assertEquals(SERVICE_TOKEN, verified.serviceToken)
            assertEquals(2, serviceLoginCount)

            assertTrue(server.requests.any { it.path == "/identity/auth/sendPhoneTicket" })
            assertTrue(server.requests.any { it.path == "/identity/auth/verifyEmail" })
        }
    }

    @Test
    fun `C14 Cookie 持久化、跨实例恢复与 logout`() {
        val store = MemoryStore()

        runScenario { server ->
            var loginPath = "/login/first"
            val cookieHeaders = listOf(
                "serviceToken=$SERVICE_TOKEN; Path=/; Max-Age=3600",
                "passToken=$PASS_TOKEN; Path=/; Max-Age=3600",
                "identity_session=$IDENTITY_SESSION; Path=/; Max-Age=3600",
                "foreign=example; Domain=example.com; Path=/; Max-Age=3600",
            )

            server.router = { req ->
                when (req.path) {
                    "/pass/serviceLogin" -> Reply(200, sessionJson(server.origin, loginPath))
                    "/login/first", "/login/third" -> Reply(200, json("code" to 0), cookieHeaders)
                    // 恢复场景：本次 GET 不再下发任何 cookie
                    "/login/restored" -> Reply(200, json("code" to 0))
                    else -> Reply(404)
                }
            }

            val first = newManager(server, store)
            val deviceId = assertNotNull(store.getString(MiAuthManager.PREF_DEVICE_ID))
            assertTrue(Regex("^[0-9A-F]{16}$").matches(deviceId))

            val firstAuth = assertIs<LoginResult.Done>(first.login("user@example.com", "pw")).auth
            assertEquals(SERVICE_TOKEN, firstAuth.serviceToken)
            val firstLogin = server.requests.first { it.path == "/pass/serviceLogin" }
            val firstUa = firstLogin.header("User-Agent")
            assertTrue(userAgentPattern.matches(firstUa.orEmpty()))
            // 登录请求带上两个固定 Cookie
            val firstCookie = firstLogin.header("Cookie").orEmpty()
            assertTrue(firstCookie.contains("sdkVersion=${MiAuthManager.SDK_VERSION_COOKIE}"))
            assertTrue(firstCookie.contains("deviceId=$deviceId"))

            // 1) 登录后的 cookie 以 JSON 持久化，且非目标域不落库
            val persisted = assertNotNull(store.getString(MiAuthManager.PREF_SAVED_COOKIES_JSON))
            assertTrue(persisted.contains("serviceToken"))
            assertTrue(persisted.contains(SERVICE_TOKEN))
            assertFalse(persisted.contains("example.com"))
            assertFalse(persisted.contains("foreign"))
            // 三条会话 cookie + sdkVersion / deviceId 两个固定项入册，跨域那条不入
            assertEquals(5, MiniJson.parseArray(persisted).size)
            assertTrue(persisted.contains("sdkVersion"))
            assertTrue(persisted.contains("deviceId"))

            // 2) 新实例从同一份存储恢复 cookie：本次 location 不再下发 serviceToken
            loginPath = "/login/restored"
            val restored = newManager(server, store)
            val restoredAuth = assertIs<LoginResult.Done>(restored.login("user@example.com", "pw")).auth
            assertEquals(SERVICE_TOKEN, restoredAuth.serviceToken)
            assertEquals(firstUa, server.requests.last { it.path == "/pass/serviceLogin" }.header("User-Agent"))

            // 3) logout 清空会话 JSON，但保留设备标识
            first.logout()
            assertNull(store.getString(MiAuthManager.PREF_SAVED_COOKIES_JSON))
            assertEquals(deviceId, store.getString(MiAuthManager.PREF_DEVICE_ID))

            // 4) 登出后新建实例仍复用同一 deviceId，因此 User-Agent 不变
            loginPath = "/login/third"
            val third = newManager(server, store)
            val thirdAuth = assertIs<LoginResult.Done>(third.login("user@example.com", "pw")).auth
            assertEquals(SERVICE_TOKEN, thirdAuth.serviceToken)
            assertEquals(firstUa, server.requests.last { it.path == "/pass/serviceLogin" }.header("User-Agent"))
        }
    }

    @Test
    fun `C15a 登录被拒归类为 AUTH_REJECTED`() {
        runScenario { server ->
            server.router = { req ->
                when (req.path) {
                    "/pass/serviceLogin" -> Reply(200, loginParamsJson())
                    "/pass/serviceLoginAuth2" -> Reply(200, json("code" to 70016, "desc" to "bad credentials"))
                    else -> Reply(404)
                }
            }

            val error = assertFailsWith<AuthException> {
                newManager(server).login("user@example.com", "pw")
            }
            assertEquals(AuthErrorKind.AUTH_REJECTED, error.kind)
        }
    }

    @Test
    fun `C15b 无法解密的响应归类为 DECRYPT_FAILED 且不重试`() {
        runScenario { server ->
            server.router = { Reply(200, "%%%not-base64%%%") }

            val error = assertFailsWith<AuthException> { newManager(server).fetchGlasses(auth()) }
            assertEquals(AuthErrorKind.DECRYPT_FAILED, error.kind)
            // 严禁重试：服务端只应收到 1 次请求
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun `C15c 非 JSON 明文归类为 DECRYPT_FAILED 且不重试`() {
        runScenario { server ->
            // 用正确密钥加密一段非 JSON 明文：解密成功但解析失败
            server.router = { req -> encryptedReply(req, "plain text, not json") }

            val error = assertFailsWith<AuthException> { newManager(server).fetchGlasses(auth()) }
            assertEquals(AuthErrorKind.DECRYPT_FAILED, error.kind)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun `C15d list 为 null 时返回空列表`() {
        runScenario { server ->
            server.router = { req ->
                encryptedReply(req, json("code" to 0, "result" to linkedMapOf<String, Any?>("list" to null)))
            }

            val credentials = newManager(server).fetchGlasses(auth())
            assertTrue(credentials.isEmpty())
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun `C16 Auth 与 GlassesCredential 的 toString 脱敏`() {
        val authText = auth().toString()
        assertFalse(authText.contains(securityB64))
        assertFalse(authText.contains(SERVICE_TOKEN))
        assertTrue(authText.contains(MiCloudCrypto.redactSecret(securityB64)))
        assertTrue(authText.contains(MiCloudCrypto.redactSecret(SERVICE_TOKEN)))
        assertTrue(authText.contains("userId=$USER_ID"))

        val credential = GlassesCredential(DID, MODEL, NAME, testMac, tokenBytes, irBytes)
        val credText = credential.toString()
        assertFalse(credText.contains(credential.tokenHex))
        assertFalse(credText.contains(MiCloudCrypto.bytesToHexLower(tokenBytes)))
        assertTrue(credText.contains("(len=32)"))
        assertTrue(credText.contains("irKeyLen=${irBytes.size}"))
    }

    @Test
    fun `C17 PersistentXiaomiCookieJar 内存全收与落盘域过滤`() {
        val store = MemoryStore()
        val deviceId = "0123456789ABCDEF"
        val jar = PersistentXiaomiCookieJar(
            store = store,
            clockMs = { NOW_MS },
            accountHost = "account.xiaomi.com",
            deviceId = deviceId,
        )

        // 构造后两个固定 Cookie 立即可用
        val loginUrl = "https://account.xiaomi.com/pass/serviceLogin".toHttpUrl()
        val baseline = jar.loadForRequest(loginUrl).associate { it.name to it.value }
        assertEquals(MiAuthManager.SDK_VERSION_COOKIE, baseline["sdkVersion"])
        assertEquals(deviceId, baseline["deviceId"])

        // 非受控域下发的 identity_session 仍要能读到（供 ick 使用），但不落盘
        jar.saveFromResponse(
            "https://auth.example.org/identity/notice".toHttpUrl(),
            listOf(
                Cookie.Builder()
                    .name("identity_session")
                    .value("cross-domain-session")
                    .domain("auth.example.org")
                    .path("/")
                    .expiresAt(NOW_MS + 3_600_000L)
                    .build(),
            ),
        )
        jar.saveFromResponse(
            loginUrl,
            listOf(
                Cookie.Builder()
                    .name("serviceToken")
                    .value(SERVICE_TOKEN)
                    .domain("xiaomi.com")
                    .path("/")
                    .expiresAt(NOW_MS + 3_600_000L)
                    .build(),
            ),
        )

        assertEquals("cross-domain-session", jar.readAnyCookie("identity_session"))
        assertEquals("", jar.readXiaomiCookie("identity_session"))

        val persisted = assertNotNull(store.getString(MiAuthManager.PREF_SAVED_COOKIES_JSON))
        assertTrue(persisted.contains("serviceToken"))
        assertFalse(persisted.contains("auth.example.org"))
        assertFalse(persisted.contains("identity_session"))

        // clear 只清会话，固定项仍留在内存里可用
        jar.clear()
        assertNull(store.getString(MiAuthManager.PREF_SAVED_COOKIES_JSON))
        assertEquals("", jar.readXiaomiCookie("serviceToken"))
        val afterClear = jar.loadForRequest(loginUrl).associate { it.name to it.value }
        assertEquals(MiAuthManager.SDK_VERSION_COOKIE, afterClear["sdkVersion"])
        assertEquals(deviceId, afterClear["deviceId"])
    }

    @Test
    fun `C18 无明确通道标志时默认短信且登录成功清理挂起态`() {
        runScenario { server ->
            var serviceLoginCount = 0

            server.router = { req ->
                when (req.path) {
                    "/pass/serviceLogin" -> {
                        serviceLoginCount += 1
                        if (serviceLoginCount == 1) {
                            Reply(200, loginParamsJson())
                        } else {
                            Reply(200, sessionJson(server.origin, "/login/ok"))
                        }
                    }

                    "/pass/serviceLoginAuth2" -> Reply(
                        200,
                        json(
                            "code" to 0,
                            "notificationUrl" to "${server.origin}/identity/notice?context=ctx123",
                        ),
                    )

                    "/identity/notice" -> Reply(200, json("code" to 0))
                    // 服务端既没给 options 也没给 flag
                    "/identity/list" -> Reply(200, json("options" to emptyList<Any?>(), "flag" to 0))
                    "/login/ok" -> Reply(
                        200,
                        json("code" to 0),
                        listOf("serviceToken=$SERVICE_TOKEN; Path=/; Max-Age=3600"),
                    )

                    else -> Reply(404)
                }
            }

            val manager = newManager(server)
            val needsCode = assertIs<LoginResult.NeedsCode>(manager.login("user@example.com", "pw"))
            assertFalse(needsCode.email)
            assertTrue(needsCode.sms)

            // 第二次登录直接拿到会话，挂起的 challenge 必须随之失效
            assertIs<LoginResult.Done>(manager.login("user@example.com", "pw"))

            val error = assertFailsWith<AuthException> { manager.requestChallengeCode(viaEmail = false) }
            assertEquals(AuthErrorKind.CHALLENGE_REQUIRED, error.kind)
            assertEquals(2, serviceLoginCount)
        }
    }
}
