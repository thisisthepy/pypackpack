package org.thisisthepy.python.multiplatform.packpack.utils

/**
 * A small JSON reader for server answers (the deploy protocol, #158), so the library needs no JSON
 * dependency. Objects become `Map<String, Any?>` (insertion order), arrays `List<Any?>`, integers `Long`,
 * other numbers `Double`. Malformed input or trailing text throws [IllegalArgumentException].
 */
internal fun parseJson(text: String): Any? {
    val reader = JsonReader(text)
    val value = reader.value()
    reader.skipSpace()
    require(reader.atEnd()) { "Unexpected text after JSON at ${reader.position}" }
    return value
}

private class JsonReader(
    private val text: String,
) {
    var position = 0
        private set

    fun atEnd() = position >= text.length

    fun skipSpace() {
        while (!atEnd() && text[position] in " \t\r\n") position++
    }

    private fun fail(what: String): Nothing = throw IllegalArgumentException("Malformed JSON at $position: $what")

    private fun expect(c: Char) {
        skipSpace()
        if (atEnd() || text[position] != c) fail("expected '$c'")
        position++
    }

    fun value(): Any? {
        skipSpace()
        if (atEnd()) fail("unexpected end")
        return when (val c = text[position]) {
            '{' -> obj()
            '[' -> array()
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> if (c == '-' || c.isDigit()) number() else fail("unexpected '$c'")
        }
    }

    private fun literal(
        word: String,
        value: Any?,
    ): Any? {
        if (!text.startsWith(word, position)) fail("expected $word")
        position += word.length
        return value
    }

    private fun obj(): Map<String, Any?> {
        expect('{')
        val result = LinkedHashMap<String, Any?>()
        skipSpace()
        if (!atEnd() && text[position] == '}') return result.also { position++ }
        while (true) {
            skipSpace()
            val key = string()
            expect(':')
            result[key] = value()
            skipSpace()
            if (atEnd()) fail("unexpected end")
            when (text[position++]) {
                ',' -> continue
                '}' -> return result
                else -> fail("expected ',' or '}'")
            }
        }
    }

    private fun array(): List<Any?> {
        expect('[')
        val result = mutableListOf<Any?>()
        skipSpace()
        if (!atEnd() && text[position] == ']') return result.also { position++ }
        while (true) {
            result += value()
            skipSpace()
            if (atEnd()) fail("unexpected end")
            when (text[position++]) {
                ',' -> continue
                ']' -> return result
                else -> fail("expected ',' or ']'")
            }
        }
    }

    private fun string(): String {
        if (atEnd() || text[position] != '"') fail("expected a string")
        position++
        val out = StringBuilder()
        while (true) {
            if (atEnd()) fail("unterminated string")
            val c = text[position++]
            when {
                c == '"' -> return out.toString()
                c == '\\' -> {
                    if (atEnd()) fail("unterminated escape")
                    when (val e = text[position++]) {
                        '"', '\\', '/' -> out.append(e)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (position + 4 > text.length) fail("short \\u escape")
                            out.append(text.substring(position, position + 4).toIntOrNull(16)?.toChar() ?: fail("bad \\u escape"))
                            position += 4
                        }
                        else -> fail("bad escape '\\$e'")
                    }
                }
                c < ' ' -> fail("control character in string")
                else -> out.append(c)
            }
        }
    }

    private fun number(): Any {
        val match = NUMBER.matchAt(text, position) ?: fail("bad number")
        position += match.value.length
        val v = match.value
        return if (v.any { it in ".eE" }) v.toDouble() else v.toLongOrNull() ?: v.toDouble()
    }

    private companion object {
        val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    }
}

/** A JSON string literal. */
internal fun jsonString(value: String): String =
    buildString {
        append('"')
        value.forEach { c ->
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }
