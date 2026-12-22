package ceui.pixiv.nana7mi.session.internal

/**
 * Zero-dependency, reflection-free RFC 8259 JSON encoder and parser for pure-JVM / Android API 21+.
 *
 * Supports objects (`Map<String, Any?>`), arrays (`List<Any?>`), strings, integers (`Long`),
 * floating-point numbers (`Double`), booleans, and `null`. Also provides [extractRawObjectField]
 * to slice an embedded JSON value verbatim for caller-provided deserializers.
 */
internal object MinimalJson {

    fun encode(value: Any?): String {
        val sb = StringBuilder(128)
        writeValue(sb, value)
        return sb.toString()
    }

    fun parse(raw: String): Any? {
        val parser = Parser(raw)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.isEnd()) {
            throw JsonParseException("Unexpected trailing characters at index ${parser.pos}")
        }
        return value
    }

    fun parseObject(raw: String): Map<String, Any?> {
        val parsed = parse(raw)
        @Suppress("UNCHECKED_CAST")
        return parsed as? Map<String, Any?>
            ?: throw JsonParseException("Expected top-level JSON object")
    }

    /**
     * Extracts the raw JSON substring of a top-level object property named [fieldName], or `null`
     * when the property is absent or literally `null`.
     */
    fun extractRawField(rawObject: String, fieldName: String): String? {
        val p = Parser(rawObject)
        p.skipWhitespace()
        if (p.peek() != '{') return null
        p.pos++
        p.skipWhitespace()
        if (p.peek() == '}') return null
        while (!p.isEnd()) {
            p.skipWhitespace()
            val key = p.parseString()
            p.skipWhitespace()
            p.expect(':')
            p.skipWhitespace()
            val valueStart = p.pos
            p.skipValue()
            val valueEnd = p.pos
            if (key == fieldName) {
                val slice = rawObject.substring(valueStart, valueEnd).trim()
                return if (slice == "null") null else slice
            }
            p.skipWhitespace()
            when (p.peek()) {
                ',' -> p.pos++
                '}' -> return null
                else -> throw JsonParseException("Expected ',' or '}' at index ${p.pos}")
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    fun asObject(value: Any?): Map<String, Any?>? = value as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun asList(value: Any?): List<Any?>? = value as? List<Any?>

    fun asString(value: Any?): String? = value as? String

    fun asBoolean(value: Any?): Boolean? = value as? Boolean

    fun asLong(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Double -> if (value.isFinite() && value == value.toLong().toDouble()) value.toLong() else null
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    }

    fun asDouble(value: Any?): Double? = when (value) {
        is Double -> if (value.isFinite()) value else null
        is Long -> value.toDouble()
        is Int -> value.toDouble()
        is Number -> value.toDouble().takeIf { it.isFinite() }
        else -> null
    }

    fun asInt(value: Any?): Int? {
        val l = asLong(value) ?: return null
        return if (l in Int.MIN_VALUE..Int.MAX_VALUE) l.toInt() else null
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> {
                require(value.isFinite()) { "Cannot encode non-finite Double" }
                sb.append(value.toString())
            }
            is Float -> {
                require(value.isFinite()) { "Cannot encode non-finite Float" }
                sb.append(value.toString())
            }
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (k == null) continue
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in 0 until value.length) {
            when (val ch = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    val hex = ch.code.toString(16).padStart(4, '0')
                    sb.append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        var pos: Int = 0
        private var depth: Int = 0

        fun isEnd(): Boolean = pos >= src.length

        fun peek(): Char = if (pos < src.length) src[pos] else '\u0000'

        fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun expect(ch: Char) {
            if (pos >= src.length || src[pos] != ch) {
                throw JsonParseException("Expected '$ch' at index $pos")
            }
            pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (isEnd()) throw JsonParseException("Unexpected end of JSON")
            return when (peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                'n' -> {
                    expectLiteral("null")
                    null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("Unexpected character '${peek()}' at index $pos")
            }
        }

        fun skipValue() {
            skipWhitespace()
            if (isEnd()) throw JsonParseException("Unexpected end of JSON")
            when (peek()) {
                '{' -> {
                    enterDepth()
                    pos++
                    skipWhitespace()
                    if (peek() == '}') {
                        pos++
                        depth--
                        return
                    }
                    while (true) {
                        skipWhitespace()
                        parseString()
                        skipWhitespace()
                        expect(':')
                        skipValue()
                        skipWhitespace()
                        when (peek()) {
                            ',' -> pos++
                            '}' -> {
                                pos++
                                depth--
                                return
                            }
                            else -> throw JsonParseException("Expected ',' or '}' at index $pos")
                        }
                    }
                }
                '[' -> {
                    enterDepth()
                    pos++
                    skipWhitespace()
                    if (peek() == ']') {
                        pos++
                        depth--
                        return
                    }
                    while (true) {
                        skipValue()
                        skipWhitespace()
                        when (peek()) {
                            ',' -> pos++
                            ']' -> {
                                pos++
                                depth--
                                return
                            }
                            else -> throw JsonParseException("Expected ',' or ']' at index $pos")
                        }
                    }
                }
                '"' -> parseString()
                't' -> expectLiteral("true")
                'f' -> expectLiteral("false")
                'n' -> expectLiteral("null")
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("Unexpected character '${peek()}' at index $pos")
            }
        }

        private fun enterDepth() {
            depth++
            if (depth > MAX_DEPTH) throw JsonParseException("JSON nesting depth exceeded $MAX_DEPTH")
        }

        private fun parseObject(): Map<String, Any?> {
            enterDepth()
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                depth--
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        depth--
                        return map
                    }
                    else -> throw JsonParseException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            enterDepth()
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                depth--
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        depth--
                        return list
                    }
                    else -> throw JsonParseException("Expected ',' or ']' at index $pos")
                }
            }
        }

        fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (!isEnd()) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (isEnd()) throw JsonParseException("Unterminated escape sequence")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw JsonParseException("Truncated unicode escape at index $pos")
                                }
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonParseException("Invalid unicode escape \\u$hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonParseException("Invalid escape '\\$esc' at index ${pos - 1}")
                        }
                    }
                    ch.code < 0x20 -> throw JsonParseException("Unescaped control char at index ${pos - 1}")
                    else -> sb.append(ch)
                }
            }
            throw JsonParseException("Unterminated string literal")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            if (isEnd()) throw JsonParseException("Truncated number at index $start")
            if (peek() == '0') {
                pos++
            } else if (peek() in '1'..'9') {
                while (!isEnd() && peek() in '0'..'9') pos++
            } else {
                throw JsonParseException("Invalid number at index $pos")
            }
            var isFloat = false
            if (!isEnd() && peek() == '.') {
                isFloat = true
                pos++
                if (isEnd() || peek() !in '0'..'9') {
                    throw JsonParseException("Invalid fractional number at index $pos")
                }
                while (!isEnd() && peek() in '0'..'9') pos++
            }
            if (!isEnd() && (peek() == 'e' || peek() == 'E')) {
                isFloat = true
                pos++
                if (!isEnd() && (peek() == '+' || peek() == '-')) pos++
                if (isEnd() || peek() !in '0'..'9') {
                    throw JsonParseException("Invalid exponent at index $pos")
                }
                while (!isEnd() && peek() in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw JsonParseException("Invalid double '$token'")
            } else {
                token.toLongOrNull()
                    ?: token.toDoubleOrNull()
                    ?: throw JsonParseException("Invalid integer '$token'")
            }
        }

        private fun expectLiteral(literal: String) {
            if (!src.regionMatches(pos, literal, 0, literal.length)) {
                throw JsonParseException("Expected '$literal' at index $pos")
            }
            pos += literal.length
        }

        private companion object {
            const val MAX_DEPTH: Int = 64
        }
    }
}

internal class JsonParseException(message: String) : IllegalArgumentException(message)
