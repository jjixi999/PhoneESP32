package com.phoneesp32.app.core

/** Small JSON reader, so this package runs on any JVM without Android's org.json. */
object Json {
    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.value(0)
        p.space()
        require(p.at == text.length) { "Trailing data in JSON" }
        return v
    }

    fun obj(text: String): Map<*, *> = parse(text) as? Map<*, *> ?: throw IllegalArgumentException("Expected a JSON object")

    fun quote(s: String) = buildString {
        append('"')
        s.forEach { c ->
            when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    private class Parser(val s: String) {
        var at = 0
        fun space() { while (at < s.length && s[at].isWhitespace()) at++ }
        fun peek(): Char { space(); require(at < s.length) { "Unexpected end of JSON" }; return s[at] }
        fun expect(c: Char) { require(peek() == c) { "Expected $c in JSON at $at" }; at++ }

        fun value(depth: Int): Any? {
            require(depth < 40) { "JSON nested too deeply" }
            return when (peek()) {
                '{' -> {
                    at++
                    val m = LinkedHashMap<String, Any?>()
                    if (peek() == '}') { at++; return m }
                    while (true) {
                        val k = string()
                        expect(':')
                        m[k] = value(depth + 1)
                        if (peek() == ',') at++ else break
                    }
                    expect('}')
                    m
                }
                '[' -> {
                    at++
                    val l = ArrayList<Any?>()
                    if (peek() == ']') { at++; return l }
                    while (true) {
                        l.add(value(depth + 1))
                        if (peek() == ',') at++ else break
                    }
                    expect(']')
                    l
                }
                '"' -> string()
                else -> {
                    val start = at
                    while (at < s.length && s[at] !in ",]} \n\r\t") at++
                    when (val t = s.substring(start, at)) {
                        "true" -> true
                        "false" -> false
                        "null" -> null
                        else -> t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw IllegalArgumentException("Bad JSON value: $t")
                    }
                }
            }
        }

        fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                require(at < s.length) { "Unterminated JSON string" }
                val c = s[at++]
                if (c == '"') return out.toString()
                if (c != '\\') { out.append(c); continue }
                require(at < s.length) { "Unterminated JSON escape" }
                when (val e = s[at++]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000c')
                    'u' -> { out.append(s.substring(at, at + 4).toInt(16).toChar()); at += 4 }
                    else -> out.append(e)
                }
            }
        }
    }
}
