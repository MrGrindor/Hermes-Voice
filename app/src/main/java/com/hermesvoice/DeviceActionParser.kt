package com.hermesvoice

data class DeviceAction(
    val type: String,
    val args: Map<String, Any?>,
) {
    fun stringArg(key: String): String? {
        val v = args[key] ?: return null
        return when (v) {
            is String -> v
            is Number, is Boolean -> v.toString()
            else -> null
        }
    }

    /** Null for NaN and infinities too: `NaN.toInt()` would be a valid-looking 0. */
    fun intArg(key: String): Int? = doubleArg(key)?.takeIf { it.isFinite() }?.toInt()

    fun doubleArg(key: String): Double? {
        val v = args[key] ?: return null
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    fun booleanArg(key: String): Boolean? {
        val v = args[key] ?: return null
        return when (v) {
            is Boolean -> v
            is String -> when (v.trim().lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
            is Number -> v.toInt() != 0
            else -> null
        }
    }
}

data class ParsedReply(
    val text: String,
    val actions: List<DeviceAction>,
    /** At least one device block was found that held no readable action. */
    val unreadableDeviceBlock: Boolean = false,
)

/**
 * Parses ```hermes-device fenced JSON blocks (see [HermesFenceScanner]) out of assistant replies.
 * Uses a small pure-Kotlin JSON parser instead of org.json so JVM unit tests run
 * without Android's stubbed android.jar or extra test dependencies.
 */
object DeviceActionParser {
    const val MAX_ACTIONS_PER_REPLY = 5

    /** Shown when a reply had an action block but nothing in it could be run. */
    const val UNREADABLE_ACTION_NOTE = "Couldn't read the phone action"

    fun parse(raw: String): ParsedReply {
        val split = HermesDeviceBlocks.split(raw)
        val actions = mutableListOf<DeviceAction>()
        val seenActions = HashSet<DeviceAction>()
        var unreadable = false
        for (body in split.bodies) {
            if (!extractActions(body, actions, seenActions)) unreadable = true
        }
        return ParsedReply(
            text = if (split.text.isEmpty() && actions.isNotEmpty()) "Done." else split.text,
            actions = actions,
            unreadableDeviceBlock = unreadable,
        )
    }

    /** The part of a still streaming reply to show: without device blocks, finished or not. */
    fun visibleReply(accumulated: String): String =
        HermesDeviceBlocks.split(accumulated, streaming = true).text

    /** Adds the actions in [body] to [out]. Returns false when it holds no action at all. */
    private fun extractActions(
        body: String,
        out: MutableList<DeviceAction>,
        seen: MutableSet<DeviceAction>,
    ): Boolean {
        if (body.isEmpty()) return false
        val parsed = try {
            MiniJson.parse(body)
        } catch (_: Throwable) {
            return false
        }
        var found = false

        fun record(item: Any?) {
            val action = toAction(item) ?: return
            found = true
            if (out.size >= MAX_ACTIONS_PER_REPLY) return
            if (seen.add(action)) {
                out.add(action)
            }
        }

        when (parsed) {
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val obj = parsed as Map<String, Any?>
                val actionsField = obj["actions"]
                if (actionsField is List<*>) {
                    for (item in actionsField) {
                        record(item)
                    }
                } else {
                    record(obj)
                }
            }
            is List<*> -> {
                for (item in parsed) {
                    record(item)
                }
            }
        }
        return found
    }

    private fun toAction(value: Any?): DeviceAction? {
        if (value !is Map<*, *>) return null
        @Suppress("UNCHECKED_CAST")
        val map = value as Map<String, Any?>
        val rawType = map["type"] as? String ?: return null
        val type = rawType.trim()
        if (type.isEmpty()) return null
        return DeviceAction(type = type, args = map)
    }
}

internal object MiniJson {
    const val MAX_DEPTH = 64

    fun parse(input: String): Any? {
        val parser = Parser(input)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (parser.pos != input.length) {
            throw IllegalArgumentException("Unexpected trailing character at ${parser.pos}")
        }
        return value
    }

    private class Parser(private val s: String) {
        var pos: Int = 0
        private var depth: Int = 0

        fun skipWhitespace() {
            while (pos < s.length && s[pos].isJsonWhitespace()) {
                pos++
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${s[pos]}' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            if (depth >= MAX_DEPTH) {
                throw IllegalArgumentException("JSON nesting depth limit ($MAX_DEPTH) exceeded")
            }
            depth++
            try {
                expect('{')
                skipWhitespace()
                val result = LinkedHashMap<String, Any?>()
                if (pos < s.length && s[pos] == '}') {
                    pos++
                    return result
                }
                while (true) {
                    skipWhitespace()
                    val key = parseString()
                    skipWhitespace()
                    expect(':')
                    val value = parseValue()
                    result[key] = value
                    skipWhitespace()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated object")
                    when (s[pos]) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return result
                        }
                        else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseArray(): List<Any?> {
            if (depth >= MAX_DEPTH) {
                throw IllegalArgumentException("JSON nesting depth limit ($MAX_DEPTH) exceeded")
            }
            depth++
            try {
                expect('[')
                skipWhitespace()
                val result = ArrayList<Any?>()
                if (pos < s.length && s[pos] == ']') {
                    pos++
                    return result
                }
                while (true) {
                    result.add(parseValue())
                    skipWhitespace()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated array")
                    when (s[pos]) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return result
                        }
                        else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Short unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalArgumentException("Invalid unicode escape: $hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                        }
                    }
                    c.code < 0x20 -> throw IllegalArgumentException("Unescaped control char in string")
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length) throw IllegalArgumentException("Invalid number")
            if (s[pos] == '0') {
                pos++
            } else if (s[pos] in '1'..'9') {
                while (pos < s.length && s[pos] in '0'..'9') pos++
            } else {
                throw IllegalArgumentException("Invalid number at $pos")
            }
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid fractional number at $pos")
                }
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= s.length || s[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid exponent at $pos")
                }
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            if (!s.startsWith(expected, pos)) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos += expected.length
            return value
        }

        private fun expect(ch: Char) {
            if (pos >= s.length || s[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at $pos")
            }
            pos++
        }

        private fun Char.isJsonWhitespace(): Boolean =
            this == ' ' || this == '\t' || this == '\n' || this == '\r'
    }
}
