package app.tingshu.reader.web

import org.json.JSONArray
import org.json.JSONObject

/** 书源里常用的 JSONPath：$.a.b、['a']、[0]、[-1]、[0,2]、[1:3]、[*]、..key、[?(@.x=='y')] */
object JsonPath {
    fun select(root: Any?, path: String): List<Any> {
        var p = path.trim().removePrefix("$")
        var now = listOfNotNull(root.clean())
        while (p.isNotEmpty()) {
            val deep = p.startsWith("..")
            p = if (deep) p.substring(2) else p.removePrefix(".")
            if (deep) now = now.flatMap { all(it) }
            if (p.startsWith("[")) {
                val end = close(p)
                val body = p.substring(1, end).trim()
                now = now.flatMap { bracket(it, body) }
                p = p.substring(end + 1)
            } else {
                val end = p.indexOfFirst { it == '.' || it == '[' }.let { if (it < 0) p.length else it }
                val key = p.substring(0, end).trim()
                if (key.isNotEmpty()) now = now.flatMap { if (key == "*") children(it) else listOfNotNull(child(it, key)) }
                p = p.substring(end)
                if (end == 0 && !p.startsWith("[") && !p.startsWith(".")) break
            }
        }
        return now
    }

    private fun Any?.clean() = if (this == null || this == JSONObject.NULL) null else this

    private fun close(p: String): Int {
        var depth = 0
        var quote = ' '
        for (i in p.indices) {
            val c = p[i]
            if (quote != ' ') { if (c == quote) quote = ' '; continue }
            when (c) { '\'', '"' -> quote = c; '[', '(' -> depth++; ']', ')' -> if (--depth == 0) return i }
        }
        throw RuleException("JSON 规则括号不完整：$p")
    }

    private fun child(v: Any, key: String): Any? = when (v) {
        is JSONObject -> v.opt(key).clean()
        is JSONArray -> key.toIntOrNull()?.let { v.opt(it).clean() }
        else -> null
    }

    private fun children(v: Any): List<Any> = when (v) {
        is JSONObject -> v.keys().asSequence().toList().mapNotNull { v.opt(it).clean() }
        is JSONArray -> (0 until v.length()).mapNotNull { v.opt(it).clean() }
        else -> emptyList()
    }

    private fun all(v: Any): List<Any> = listOf(v) + children(v).flatMap { all(it) }

    private fun bracket(v: Any, body: String): List<Any> {
        if (body == "*") return children(v)
        if (body.startsWith("?")) {
            val test = body.drop(1).trim().removeSurrounding("(", ")")
            return children(v).filter { matches(it, test) }
        }
        if (body.startsWith("'") || body.startsWith("\"")) return body.split(",").mapNotNull { child(v, it.trim().trim('\'', '"')) }
        val a = v as? JSONArray ?: return emptyList()
        val n = a.length()
        if (':' in body) {
            val s = body.split(":")
            fun at(i: Int, d: Int) = s.getOrNull(i)?.trim()?.toIntOrNull()?.let { if (it < 0) it + n else it } ?: d
            val step = s.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            return (at(0, 0).coerceIn(0, n) until at(1, n).coerceIn(0, n) step step).mapNotNull { a.opt(it).clean() }
        }
        return body.split(",").mapNotNull { s -> s.trim().toIntOrNull()?.let { a.opt(if (it < 0) it + n else it).clean() } }
    }

    private val COMPARE = Regex("^@?\\.?([\\w.]+)\\s*(==|!=|=~|>=|<=|>|<)\\s*(.+)$")

    private fun matches(v: Any, test: String): Boolean {
        if ("||" in test) return test.split("||").any { matches(v, it.trim()) }
        if ("&&" in test) return test.split("&&").all { matches(v, it.trim()) }
        val m = COMPARE.find(test) ?: return select(v, "$" + test.removePrefix("@")).isNotEmpty()
        val (key, op, raw) = m.destructured
        val left = select(v, "$.$key").firstOrNull()?.toString()
        val right = raw.trim().trim('\'', '"')
        val number = { f: (Double, Double) -> Boolean -> left?.toDoubleOrNull()?.let { l -> right.toDoubleOrNull()?.let { r -> f(l, r) } } ?: false }
        return when (op) {
            "==" -> left == right || number { a, b -> a == b }
            "!=" -> left != right
            "=~" -> left != null && Regex(right.trim('/')).containsMatchIn(left)
            ">" -> number { a, b -> a > b }
            "<" -> number { a, b -> a < b }
            ">=" -> number { a, b -> a >= b }
            else -> number { a, b -> a <= b }
        }
    }
}
