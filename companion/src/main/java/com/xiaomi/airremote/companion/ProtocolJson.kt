package com.xiaomi.airremote.companion

/**
 * The one JSON definition for the phone<->companion protocol:
 * a strict RFC 8259 parser plus a deterministic serializer.
 *
 * Why not org.json (built into Android)? JSONObject does not
 * preserve field order, and the BLE HMAC is computed over the
 * canonical body text, so re-serializing through org.json would
 * change the signed bytes and break phone/companion pairs where
 * only one side updated. This parser instead:
 *  - preserves object field order exactly as received,
 *  - preserves each number's lexeme exactly ("48", "1e2", "-0"),
 *  - escapes strings exactly like the historical escape() helper
 *    (\" \\ \n \r \t, other controls as \u00xx lowercase, every
 *    other character raw), so serialize(parse(x)) is byte-identical
 *    to x for every body our own producers emit, and the canonical
 *    BLE body (and therefore its HMAC) is unchanged on the wire.
 *
 * Strictness, replacing the old regex field extraction:
 *  - only top-level fields are visible to the field helpers; a
 *    `"ok":true` buried in a nested object or inside a string
 *    value can no longer spoof a top-level field,
 *  - duplicate keys are rejected at any depth (parser-differential
 *    tampering: signer, companion and phone must never disagree
 *    about which copy of a field counts),
 *  - trailing content/commas, unquoted keys, invalid escapes,
 *    unescaped control characters and non-JSON numbers (leading
 *    zeros, +1, .5, NaN) are rejected instead of partially matched,
 *  - nesting is capped so a hostile body cannot overflow the stack.
 *
 * Pure Kotlin with no Android dependency, so JVM unit tests run the
 * exact production code. MUST stay byte-identical to the copy in
 * the other module (app/companion ProtocolJson.kt) except for the
 * package line; both test suites pin the same vectors.
 */
object ProtocolJson {
    private const val MAX_DEPTH = 64

    sealed interface Value

    data class Obj(val entries: List<Pair<String, Value>>) : Value {
        operator fun get(key: String): Value? =
            entries.firstOrNull { it.first == key }?.second

        fun string(key: String): String? = (get(key) as? Str)?.value
        fun long(key: String): Long? = (get(key) as? Num)?.toLongOrNull()
        fun int(key: String): Int? = (get(key) as? Num)?.toIntOrNull()
        fun bool(key: String): Boolean? = (get(key) as? Bool)?.value
        fun obj(key: String): Obj? = get(key) as? Obj
        fun arr(key: String): Arr? = get(key) as? Arr

        /** Copy without [keys], remaining order untouched. */
        fun without(vararg keys: String): Obj =
            Obj(entries.filter { it.first !in keys })

        /** Copy with [key] appended, or replaced in place if present. */
        fun with(key: String, value: Value): Obj =
            if (get(key) == null) Obj(entries + (key to value))
            else Obj(entries.map {
                if (it.first == key) key to value else it
            })
    }

    data class Arr(val items: List<Value>) : Value
    data class Str(val value: String) : Value
    data class Bool(val value: Boolean) : Value
    data object Null : Value

    /** A JSON number kept as its exact source lexeme. */
    data class Num(val raw: String) : Value {
        /** Integer value, or null for fractions/exponents/overflow. */
        fun toLongOrNull(): Long? =
            if (raw.any { it == '.' || it == 'e' || it == 'E' }) null
            else raw.toLongOrNull()

        fun toIntOrNull(): Int? =
            toLongOrNull()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
                ?.toInt()

        fun toDoubleOrNull(): Double? = raw.toDoubleOrNull()
    }

    /** Ordered object builder; null values are skipped. */
    fun obj(vararg entries: Pair<String, Value?>): Obj =
        Obj(entries.mapNotNull { (k, v) -> v?.let { k to it } })

    fun str(value: String): Str = Str(value)
    fun num(value: Long): Num = Num(value.toString())
    fun num(value: Int): Num = Num(value.toString())
    fun bool(value: Boolean): Bool = Bool(value)

    /** Parse any JSON value; null on any malformation. */
    fun parse(text: String): Value? = Parser(text).parseTop()

    /** Parse a JSON object body; null if malformed or not an object. */
    fun parseObject(text: String): Obj? = parse(text) as? Obj

    /** Top-level string field of an object body, fully unescaped. */
    fun stringField(body: String, key: String): String? =
        parseObject(body)?.string(key)

    /** Top-level integer field of an object body. */
    fun longField(body: String, key: String): Long? =
        parseObject(body)?.long(key)

    /** True only for a top-level `"key":true`. */
    fun boolField(body: String, key: String): Boolean =
        parseObject(body)?.bool(key) == true

    /**
     * Historical string escaping, unchanged: the serializer's output
     * for every string our producers emit is byte-identical to the
     * old hand-built JSON.
     */
    fun escape(value: String): String = buildString(value.length) {
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) {
                append("\\u%04x".format(c.code))
            } else {
                append(c)
            }
        }
    }

    /** Deterministic serialization: order and lexemes preserved. */
    fun stringify(value: Value): String = buildString {
        appendValue(value)
    }

    private fun StringBuilder.appendValue(value: Value) {
        when (value) {
            is Obj -> {
                append('{')
                value.entries.forEachIndexed { i, (key, v) ->
                    if (i > 0) append(',')
                    append('"').append(escape(key)).append("\":")
                    appendValue(v)
                }
                append('}')
            }
            is Arr -> {
                append('[')
                value.items.forEachIndexed { i, v ->
                    if (i > 0) append(',')
                    appendValue(v)
                }
                append(']')
            }
            is Str -> append('"').append(escape(value.value)).append('"')
            is Num -> append(value.raw)
            is Bool -> append(if (value.value) "true" else "false")
            Null -> append("null")
        }
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseTop(): Value? {
            val value = parseValue(0) ?: return null
            skipWs()
            return if (pos == text.length) value else null
        }

        private fun skipWs() {
            while (pos < text.length &&
                (text[pos] == ' ' || text[pos] == '\t' ||
                    text[pos] == '\n' || text[pos] == '\r')
            ) pos++
        }

        private fun peek(): Char? = text.getOrNull(pos)

        private fun parseValue(depth: Int): Value? {
            if (depth > MAX_DEPTH) return null
            skipWs()
            return when (peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()?.let { Str(it) }
                't' -> literal("true")?.let { Bool(true) }
                'f' -> literal("false")?.let { Bool(false) }
                'n' -> literal("null")?.let { Null }
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun literal(word: String): Unit? {
            if (!text.startsWith(word, pos)) return null
            pos += word.length
            return Unit
        }

        private fun parseObject(depth: Int): Obj? {
            pos++ // '{'
            val entries = mutableListOf<Pair<String, Value>>()
            val seen = HashSet<String>()
            skipWs()
            if (peek() == '}') {
                pos++
                return Obj(entries)
            }
            while (true) {
                skipWs()
                if (peek() != '"') return null
                val key = parseString() ?: return null
                if (!seen.add(key)) return null // duplicate key
                skipWs()
                if (peek() != ':') return null
                pos++
                val value = parseValue(depth + 1) ?: return null
                entries += key to value
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return Obj(entries)
                    }
                    else -> return null
                }
            }
        }

        private fun parseArray(depth: Int): Arr? {
            pos++ // '['
            val items = mutableListOf<Value>()
            skipWs()
            if (peek() == ']') {
                pos++
                return Arr(items)
            }
            while (true) {
                items += parseValue(depth + 1) ?: return null
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return Arr(items)
                    }
                    else -> return null
                }
            }
        }

        private fun parseString(): String? {
            pos++ // opening quote
            var out: StringBuilder? = null
            var segmentStart = pos
            while (true) {
                if (pos >= text.length) return null
                val c = text[pos]
                when {
                    c == '"' -> {
                        val result = if (out == null) {
                            text.substring(segmentStart, pos)
                        } else {
                            out.append(text, segmentStart, pos).toString()
                        }
                        pos++
                        return result
                    }
                    c == '\\' -> {
                        if (out == null) out = StringBuilder()
                        out.append(text, segmentStart, pos)
                        pos++
                        if (pos >= text.length) return null
                        when (val e = text[pos]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val unit = hex4(pos + 1) ?: return null
                                pos += 4
                                // Combine a surrogate pair when present;
                                // a lone surrogate is kept as-is, exactly
                                // like the historical unescape().
                                if (unit in 0xD800..0xDBFF &&
                                    text.getOrNull(pos + 1) == '\\' &&
                                    text.getOrNull(pos + 2) == 'u'
                                ) {
                                    val low = hex4(pos + 3)
                                    if (low != null &&
                                        low in 0xDC00..0xDFFF
                                    ) {
                                        pos += 6
                                        out.append(
                                            Character.toChars(
                                                Character.toCodePoint(
                                                    unit.toChar(),
                                                    low.toChar()
                                                )
                                            )
                                        )
                                    } else {
                                        out.append(unit.toChar())
                                    }
                                } else {
                                    out.append(unit.toChar())
                                }
                            }
                            else -> return null
                        }
                        pos++
                        segmentStart = pos
                    }
                    c.code < 0x20 -> return null
                    else -> pos++
                }
            }
        }

        private fun hex4(start: Int): Int? {
            if (start + 4 > text.length) return null
            var value = 0
            for (i in start until start + 4) {
                val digit = text[i].digitToIntOrNull(16) ?: return null
                value = value * 16 + digit
            }
            return value
        }

        private fun parseNumber(): Num? {
            val start = pos
            if (peek() == '-') pos++
            when {
                peek() == '0' -> pos++
                peek() in '1'..'9' -> {
                    while (peek() in '0'..'9') pos++
                }
                else -> return null
            }
            if (peek() == '.') {
                pos++
                if (peek() !in '0'..'9') return null
                while (peek() in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (peek() !in '0'..'9') return null
                while (peek() in '0'..'9') pos++
            }
            return Num(text.substring(start, pos))
        }
    }
}
