package com.qcenaman.nassaver.core.http

/** A small JSON reader: objects become maps, arrays lists, whole numbers Long, other numbers Double, plus String, Boolean and null. */
object MiniJson {
    class BadJson(message: String) : IllegalArgumentException(message)

    private const val MAX_DEPTH = 32

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (p.i != text.length) throw BadJson("extra text at ${p.i}")
        return v
    }

    private class Parser(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw BadJson("nested too deep")
            if (i >= s.length) throw BadJson("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw BadJson("unexpected '$c' at $i")
            }
        }

        private fun word(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) throw BadJson("bad word at $i")
            i += w.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            ws()
            if (take('}')) return m
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') throw BadJson("expected a key at $i")
                val k = str()
                ws()
                expect(':')
                ws()
                m[k] = value(depth + 1)
                ws()
                if (take(',')) continue
                expect('}')
                return m
            }
        }

        private fun arr(depth: Int): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            ws()
            if (take(']')) return l
            while (true) {
                ws()
                l += value(depth + 1)
                ws()
                if (take(',')) continue
                expect(']')
                return l
            }
        }

        private fun str(): String {
            val sb = StringBuilder()
            i++
            while (true) {
                if (i >= s.length) throw BadJson("unfinished text")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> sb.append(escape())
                    c < ' ' -> throw BadJson("control character in text")
                    else -> sb.append(c)
                }
            }
        }

        private fun escape(): Char {
            if (i >= s.length) throw BadJson("unfinished escape")
            return when (val e = s[i++]) {
                '"', '\\', '/' -> e
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (i + 4 > s.length) throw BadJson("short \\u escape")
                    val code = s.substring(i, i + 4).toIntOrNull(16) ?: throw BadJson("bad \\u escape")
                    i += 4
                    code.toChar()
                }
                else -> throw BadJson("bad escape \\$e")
            }
        }

        private fun num(): Any {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(start, i)
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw BadJson("bad number at $start")
        }

        private fun take(c: Char): Boolean = (i < s.length && s[i] == c).also { if (it) i++ }

        private fun expect(c: Char) {
            if (!take(c)) throw BadJson("expected '$c' at $i")
        }
    }
}
