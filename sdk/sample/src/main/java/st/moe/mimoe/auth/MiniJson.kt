package st.moe.mimoe.auth

/**
 * 轻量 JSON 解析与序列化实现（RFC 8259）。
 *
 * 只依赖 Kotlin 标准库，不引用 Android 平台实现，因此可以在纯 JVM 单测中直接验证。
 * 解析结果映射：对象 -> LinkedHashMap，数组 -> ArrayList，字符串 -> String，
 * 整数 -> Long，浮点 -> Double，布尔 -> Boolean，null -> null。
 */
internal object MiniJson {

    fun parse(text: String): Any? = Parser(text).parseDocument()

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> {
        val value = parse(text)
        require(value is Map<*, *>) { "顶层 JSON 不是对象" }
        return value as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun parseArray(text: String): List<Any?> {
        val value = parse(text)
        require(value is List<*>) { "顶层 JSON 不是数组" }
        return value as List<Any?>
    }

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        writeValue(out, value)
        return out.toString()
    }

    // ---- 便捷读取 ----

    fun Map<String, Any?>.str(key: String): String {
        val value = this[key]
        return when (value) {
            null -> ""
            is String -> value
            is Number, is Boolean -> value.toString()
            else -> ""
        }
    }

    fun Map<String, Any?>.intOrNull(key: String): Int? {
        val value = this[key]
        return when (value) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }
    }

    fun Map<String, Any?>.longOrNull(key: String): Long? {
        val value = this[key]
        return when (value) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull()
            else -> null
        }
    }

    fun Map<String, Any?>.boolOrNull(key: String): Boolean? {
        val value = this[key]
        return when (value) {
            is Boolean -> value
            is String -> value.toBooleanStrictOrNull()
            else -> null
        }
    }

    fun Map<String, Any?>.obj(key: String): Map<String, Any?>? {
        val value = this[key]
        if (value !is Map<*, *>) return null
        @Suppress("UNCHECKED_CAST")
        val result = value as Map<String, Any?>
        return result
    }

    fun Map<String, Any?>.arr(key: String): List<Any?>? {
        val value = this[key]
        if (value !is List<*>) return null
        @Suppress("UNCHECKED_CAST")
        val result = value as List<Any?>
        return result
    }

    // ---- 序列化 ----

    private fun writeValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Number -> writeNumber(out, value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key as? String ?: key.toString())
                    out.append(':')
                    writeValue(out, item)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                for (index in value.indices) {
                    if (index > 0) out.append(',')
                    writeValue(out, value[index])
                }
                out.append(']')
            }
            else -> writeString(out, value.toString())
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch < ' ') {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private fun writeNumber(out: StringBuilder, value: Number) {
        when (value) {
            is Double -> {
                require(value.isFinite()) { "JSON 不支持非有限数值" }
                out.append(value.toString())
            }
            is Float -> {
                require(value.isFinite()) { "JSON 不支持非有限数值" }
                out.append(value.toString())
            }
            else -> out.append(value.toString())
        }
    }

    // ---- 解析 ----

    private class Parser(private val text: String) {
        private var index = 0

        fun parseDocument(): Any? {
            skipWhitespace()
            if (index >= text.length) fail("JSON 文本为空")
            val value = parseValue()
            skipWhitespace()
            if (index != text.length) fail("JSON 末尾存在多余字符")
            return value
        }

        private fun parseValue(): Any? {
            if (index >= text.length) fail("JSON 意外结束")
            return when (text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                else -> {
                    val ch = text[index]
                    if (ch == '-' || ch in '0'..'9') parseNumber() else fail("非法 JSON 字符")
                }
            }
        }

        private fun parseObject(): Map<String, Any?> {
            index++ // '{'
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                return result
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("JSON 对象键必须是字符串")
                val key = parseString()
                skipWhitespace()
                if (peek() != ':') fail("JSON 对象缺少冒号")
                index++
                skipWhitespace()
                result[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return result
                    }
                    else -> fail("JSON 对象缺少逗号或右花括号")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            index++ // '['
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                index++
                return result
            }
            while (true) {
                skipWhitespace()
                result.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return result
                    }
                    else -> fail("JSON 数组缺少逗号或右方括号")
                }
            }
        }

        private fun parseString(): String {
            index++ // 开引号
            val out = StringBuilder()
            while (true) {
                if (index >= text.length) fail("字符串未闭合")
                val ch = text[index++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> out.append(parseEscape())
                    else -> {
                        if (ch < ' ') fail("字符串包含未转义的控制字符")
                        out.append(ch)
                    }
                }
            }
        }

        private fun parseEscape(): Char {
            if (index >= text.length) fail("转义序列未完成")
            return when (val ch = text[index++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (index + 4 > text.length) fail("\\u 转义不完整")
                    var value = 0
                    repeat(4) {
                        val digit = hexValue(text[index])
                        if (digit < 0) fail("\\u 转义包含非法十六进制字符")
                        value = (value shl 4) or digit
                        index++
                    }
                    value.toChar()
                }
                else -> fail("非法转义字符")
            }
        }

        private fun parseNumber(): Any {
            val start = index
            if (text[index] == '-') index++
            if (index >= text.length) fail("数字不完整")
            when {
                text[index] == '0' -> index++
                text[index] in '1'..'9' -> while (index < text.length && text[index] in '0'..'9') index++
                else -> fail("非法数字")
            }
            var floating = false
            if (index < text.length && text[index] == '.') {
                floating = true
                index++
                if (index >= text.length || text[index] !in '0'..'9') fail("非法小数")
                while (index < text.length && text[index] in '0'..'9') index++
            }
            if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                floating = true
                index++
                if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                if (index >= text.length || text[index] !in '0'..'9') fail("非法指数")
                while (index < text.length && text[index] in '0'..'9') index++
            }
            val token = text.substring(start, index)
            return if (floating) token.toDouble() else token.toLongOrNull() ?: token.toDouble()
        }

        private fun expect(literal: String) {
            if (!text.startsWith(literal, index)) fail("非法 JSON 字面量")
            index += literal.length
        }

        private fun peek(): Char {
            if (index >= text.length) fail("JSON 意外结束")
            return text[index]
        }

        private fun skipWhitespace() {
            while (index < text.length) {
                when (text[index]) {
                    ' ', '\t', '\n', '\r' -> index++
                    else -> return
                }
            }
        }

        private fun hexValue(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> -1
        }

        private fun fail(message: String): Nothing =
            throw IllegalArgumentException("$message（位置 $index）")
    }
}
