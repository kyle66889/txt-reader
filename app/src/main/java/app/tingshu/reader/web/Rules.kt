package app.tingshu.reader.web

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.select.Elements
import java.net.URI
import java.net.URL

open class RuleException(message: String) : Exception(message)
/** 书源脚本自己抛出的话，写给用户看的 */
class ScriptMessage(message: String) : RuleException(message)

/** 正则列表规则匹配出的一项，字段规则用 $1、$2 取各组 */
class Groups(val values: List<String>)

/**
 * 解析 Legado 书源规则。支持默认（JSOUP）规则、@css:、@XPath:、@json:、正则列表、
 * <js></js> / @js:、{{ }}、@get / @put、##替换、&& || %%。
 */
class Rules(private val content: Any?, val baseUrl: String, val scope: Scope) {
    /** 同一本书各步骤共用的东西 */
    class Scope(val js: Js?, val vars: MutableMap<String, String> = HashMap(), val bindings: Map<String, Any?> = emptyMap()) {
        /** {{key}}、{{page}} 这类直接取值，不必启动 JS */
        fun simple(name: String): String? = if (name in bindings) bindings[name].takeIf { it is String || it is Int }?.toString() else null
    }

    fun list(rule: String?): List<Any> {
        if (rule.isNullOrBlank()) return emptyList()
        return flatten(run(rule, content, As.ELEMENTS))
    }

    fun string(rule: String?): String {
        if (rule.isNullOrBlank()) return ""
        return text(run(rule, content, As.TEXT))
    }

    fun strings(rule: String?): List<String> =
        if (rule.isNullOrBlank()) emptyList() else flatten(run(rule, content, As.LIST)).flatMap { text(it).split('\n') }.map { it.trim() }.filter { it.isNotEmpty() }

    fun url(rule: String?): String = string(rule).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.let { resolve(baseUrl, it) } ?: ""
    fun urls(rule: String?): List<String> = strings(rule).map { resolve(baseUrl, it) }

    fun on(item: Any) = Rules(item, baseUrl, scope)

    // ---- 执行 ----

    /** 规则最终要的是什么；也决定中间的脚本拿到的 result 是文字、列表还是网页元素 */
    private enum class As { ELEMENTS, LIST, TEXT }

    private fun run(raw: String, input: Any?, want: As): Any? {
        // @put 里也可能写脚本，要在切分步骤之前处理
        val rule = PUT.replace(raw) { m ->
            val o = JSONObject(m.groupValues[1])
            for (k in o.keys()) scope.vars[k] = Rules(input, baseUrl, scope).string(o.getString(k))
            ""
        }
        var cur = input
        var first = true
        for ((js, body) in steps(rule)) {
            if (js) {
                if (!first) cur = if (want == As.TEXT) text(cur) else if (want == As.ELEMENTS && (cur as? List<*>)?.isEmpty() == true) Elements() else cur
                // 脚本后面也可以跟 ##替换
                val cut = cutReplace(body)
                if (cut[0].isNotBlank()) cur = runJs(if ("{{" in cut[0] || "@get:{" in cut[0]) fill(cut[0], input) else cut[0], cur)
                if (cut.size > 1) cur = replace(text(cur), cut[1], cut.getOrElse(2) { "" }, cut.size > 3)
            } else cur = apply(body, cur, want == As.ELEMENTS)
            first = false
        }
        return cur
    }

    /** 整个网址模板：{{ }} 里一律按 JS 处理 */
    fun template(s: String): String = EVAL.replace(s) { m -> m.groupValues[1].trim().let { scope.simple(it) ?: text(runJs(it, content)) } }

    fun js(code: String, input: Any? = content): Any? = runJs(code, input)

    private fun runJs(code: String, input: Any?): Any? =
        (scope.js ?: throw RuleException("这条规则需要 JS")).eval(code, input, this)

    private fun apply(raw: String, input: Any?, elements: Boolean): Any? {
        var rule = raw.trim()
        if (elements && rule.startsWith(":")) return Regex(rule.drop(1)).findAll(text(input)).map { Groups(it.groupValues) }.toList()
        val cut = cutReplace(rule)
        rule = cut[0]
        val template = "{{" in rule || "@get:{" in rule || "{$." in rule || input is Groups && GROUP.containsMatchIn(rule)
        val out: Any? = when {
            // @json: 后面不是路径，而是夹着 {$.x} 的文字
            template -> fill(if (rule.startsWith("@json:", true) && !rule.substring(6).trimStart().startsWith("$")) rule.substring(6) else rule, input)
            rule.isEmpty() -> input
            else -> combine(rule, input, elements)
        }
        if (cut.size == 1 || elements) return out
        return replace(text(out), fill(cut[1], input), fill(cut.getOrElse(2) { "" }, input), cut.size > 3)
    }

    /** 按 ## 切开，但不切 {{ }} 里面的 */
    private fun cutReplace(s: String): List<String> {
        if ("##" !in s) return listOf(s)
        val out = ArrayList<String>()
        var from = 0
        var i = 0
        while (i < s.length) {
            if (s.startsWith("{{", i)) { val e = s.indexOf("}}", i); if (e > 0) { i = e + 2; continue } }
            if (s.startsWith("##", i)) { out.add(s.substring(from, i)); i += 2; from = i; continue }
            i++
        }
        out.add(s.substring(from))
        out[0] = out[0].trim()
        return out
    }

    /** 把 {{ }}、@get:{ }、{$.x}、$1 换成实际内容 */
    private fun fill(s: String, input: Any?): String {
        var r = s
        if ("@get:{" in r) r = GET.replace(r) { scope.vars[it.groupValues[1]].orEmpty() }
        if ("{{" in r) r = EVAL.replace(r) { m ->
            val body = m.groupValues[1]
            val t = body.trim()
            if (t.startsWith("@") || MARKS.any { t.startsWith(it, true) }) Rules(input, baseUrl, scope).string(t) else scope.simple(t) ?: text(runJs(body, input))
        }
        if ("{$." in r) r = INNER.replace(r) { Rules(input, baseUrl, scope).string(it.groupValues[1]) }
        if (input is Groups) r = GROUP.replace(r) { input.values.getOrElse(it.groupValues[1].toInt()) { "" } }
        return r
    }

    private fun replace(s: String, pattern: String, by: String, first: Boolean): String {
        if (pattern.isEmpty()) return s
        val re = runCatching { Regex(pattern) }.getOrNull() ?: return s.replace(pattern, by)
        if (first) return re.find(s)?.let { runCatching { re.replaceFirst(it.value, by) }.getOrDefault("") } ?: ""
        return runCatching { re.replace(s, by) }.getOrElse { re.replace(s, Regex.escapeReplacement(by)) }
    }

    private enum class Mode { DEFAULT, CSS, XPATH, JSON }

    private fun combine(rule: String, input: Any?, elements: Boolean): Any {
        var mode = Mode.DEFAULT
        var body = rule
        when {
            rule.startsWith("@css:", true) -> { mode = Mode.CSS; body = rule.substring(5) }
            rule.startsWith("@@") -> body = rule.substring(2)
            rule.startsWith("@xpath:", true) -> { mode = Mode.XPATH; body = rule.substring(7) }
            rule.startsWith("@json:", true) -> { mode = Mode.JSON; body = rule.substring(6) }
            rule.startsWith("$.") || rule.startsWith("$[") -> mode = Mode.JSON
            rule.startsWith("/") || rule.startsWith("./") -> mode = Mode.XPATH
            isJson(input) -> mode = Mode.JSON
        }
        val (op, parts) = split(body)
        val results = ArrayList<List<Any>>()
        for (p in parts) {
            val part = p.trim().let { q -> MARKS.firstOrNull { it.startsWith("@") && q.startsWith(it, true) }?.let { q.substring(it.length) } ?: q }
            val r = single(mode, part, input, elements)
            if (r.isEmpty()) continue
            results.add(r)
            if (op == "||") break
        }
        if (op == "%%") return (0 until (results.maxOfOrNull { it.size } ?: 0)).flatMap { i -> results.mapNotNull { it.getOrNull(i) } }
        return results.flatten()
    }

    /** 顶层的 && || %%；括号和引号里的不算 */
    private fun split(s: String): Pair<String, List<String>> {
        var op = ""
        val out = ArrayList<String>()
        var depth = 0
        var from = 0
        var i = 0
        while (i < s.length) {
            when (s[i]) { '[', '(', '{' -> depth++; ']', ')', '}' -> depth-- }
            val two = if (i + 1 < s.length) s.substring(i, i + 2) else ""
            if (depth <= 0 && two in OPS && (op.isEmpty() || two == op)) { op = two; out.add(s.substring(from, i)); i += 2; from = i } else i++
        }
        out.add(s.substring(from))
        return op to out
    }

    private fun single(mode: Mode, rule: String, input: Any?, elements: Boolean): List<Any> = when (mode) {
        Mode.JSON -> JsonPath.select(json(input), if (rule.startsWith("$")) rule else "$.$rule").let { r ->
            // $.list 指向数组时，取的是里面的每一项
            val items = if (r.size == 1 && r[0] is JSONArray) JsonPath.select(r[0], "$[*]") else r
            if (elements) items else items.map { it.toString() }.filter { it.isNotEmpty() }
        }
        Mode.CSS -> if (elements) roots(input).flatMap { it.select(rule) } else {
            val at = rule.lastIndexOf('@')
            if (at < 0) roots(input).flatMap { it.select(rule) }.map { it.text() }
            else extract(roots(input).flatMap { it.select(rule.substring(0, at)) }, rule.substring(at + 1))
        }
        Mode.XPATH -> xpath(rule, input, elements)
        Mode.DEFAULT -> {
            val seg = segments(rule)
            var now = roots(input)
            for (s in if (elements) seg else seg.dropLast(1)) now = pick(now, s)
            if (elements) now else extract(now, seg.last())
        }
    }

    private fun segments(rule: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var from = 0
        rule.forEachIndexed { i, c -> when (c) { '[', '(' -> depth++; ']', ')' -> depth--; '@' -> if (depth <= 0) { out.add(rule.substring(from, i)); from = i + 1 } } }
        out.add(rule.substring(from))
        return out.map { it.trim() }.filterIndexed { i, s -> s.isNotEmpty() || i == out.lastIndex }
    }

    /** class.name.0、tag.a!0:1、#id li[-1:0] 等；下标写在末尾 */
    private fun pick(from: List<Element>, rule: String): List<Element> {
        var name = rule
        var index: (Int) -> List<Int> = { n -> (0 until n).toList() }
        val b = BRACKET.find(rule)
        val d = if (b == null) DOTTED.find(rule) else null
        if (b != null) {
            name = rule.substring(0, b.range.first)
            index = { n ->
                val chosen = b.groupValues[2].split(",").flatMap { part ->
                    val r = part.trim().split(":")
                    fun at(s: String?, def: Int) = (s?.trim()?.toIntOrNull() ?: def).let { if (it < 0) it + n else it }
                    if (r.size == 1) listOf(at(r[0], 0)) else {
                        val a = at(r[0], 0).coerceIn(0, maxOf(n - 1, 0)); val z = at(r[1], -1).coerceIn(0, maxOf(n - 1, 0))
                        val step = kotlin.math.abs(r.getOrNull(2)?.trim()?.toIntOrNull() ?: 1).coerceAtLeast(1)
                        if (a <= z) (a..z step step).toList() else (a downTo z step step).toList()
                    }
                }.filter { it in 0 until n }
                if (b.groupValues[1] == "!") (0 until n) - chosen.toSet() else chosen
            }
        } else if (d != null) {
            name = rule.substring(0, d.range.first)
            index = { n ->
                val chosen = d.groupValues[2].split(":").map { it.toInt() }.map { if (it < 0) it + n else it }.filter { it in 0 until n }
                if (d.groupValues[1] == "!") (0 until n) - chosen.toSet() else chosen
            }
        }
        return from.flatMap { e ->
            val found: List<Element> = when {
                name.isEmpty() || name == "children" -> e.children()
                name.startsWith("class.") -> e.select(name.substring(6).trim().split(Regex("\\s+")).joinToString("") { ".$it" })
                name.startsWith("tag.") -> e.getElementsByTag(name.substring(4))
                name.startsWith("id.") -> e.getElementsByAttributeValue("id", name.substring(3))
                name.startsWith("text.") -> e.getElementsContainingOwnText(name.substring(5))
                else -> e.select(name)
            }.let { l -> if (name.startsWith("tag.") || name.startsWith("text.")) l.filter { it !== e } else l }
            index(found.size).map { found[it] }
        }
    }

    private fun extract(from: List<Element>, what: String): List<String> = from.mapNotNull { e ->
        when (what) {
            "text" -> e.text()
            "textNodes" -> e.textNodes().map { it.text().trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            "ownText" -> e.ownText()
            "html" -> e.clone().apply { select("script, style").remove() }.outerHtml()
            "all" -> e.outerHtml()
            else -> e.attr(what)
        }.takeIf { it.isNotBlank() }
    }

    private fun xpath(rule: String, input: Any?, elements: Boolean): List<Any> {
        val r = roots(input)
        fun find(x: String) = r.flatMap { it.selectXpath(x) }
        if (elements) return find(rule)
        ATTR.find(rule)?.let { m -> return find(rule.substring(0, m.range.first).ifEmpty { "." }).map { it.attr(m.groupValues[1]) }.filter { it.isNotBlank() } }
        if (rule.endsWith("/text()")) return r.flatMap { it.selectXpath(rule, TextNode::class.java) }.map { it.text().trim() }.filter { it.isNotEmpty() }
        for (f in listOf("/allText()", "/html()", "/outerHtml()")) if (rule.endsWith(f)) return extract(find(rule.removeSuffix(f)), if (f == "/allText()") "text" else "html")
        return find(rule).map { it.outerHtml() }
    }

    // ---- 转换 ----

    private fun roots(v: Any?): List<Element> = when (v) {
        null -> emptyList()
        is Element -> listOf(v)
        is List<*> -> if (v.all { it is Element }) v.filterIsInstance<Element>() else listOf(parse(text(v)))
        else -> listOf(parse(text(v)))
    }

    private fun parse(s: String): Element {
        val t = s.trim()
        return Jsoup.parse(when {
            t.startsWith("<td", true) -> "<table><tr>$t</tr></table>"
            t.startsWith("<tr", true) || t.startsWith("<tbody", true) -> "<table>$t</table>"
            else -> t
        }, baseUrl)
    }

    private fun isJson(v: Any?): Boolean = when (v) {
        is JSONObject, is JSONArray -> true
        is String -> v.trimStart().let { (it.startsWith("{") || it.startsWith("[")) && runCatching { JSONTokener(it).nextValue() }.getOrNull().let { j -> j is JSONObject || j is JSONArray } }
        else -> false
    }

    private fun json(v: Any?): Any? = when (v) {
        null -> null
        is JSONObject, is JSONArray, is Number, is Boolean -> v
        else -> runCatching { JSONTokener(text(v).trim()).nextValue() }.getOrNull().takeIf { it is JSONObject || it is JSONArray }
            ?: throw RuleException("网站返回的不是 JSON")
    }

    private fun flatten(v: Any?): List<Any> = when (v) {
        null -> emptyList()
        is List<*> -> v.filterNotNull()
        is JSONArray -> JsonPath.select(v, "$[*]")
        is String -> if (v.isBlank()) emptyList() else if (v.trimStart().startsWith("[") && isJson(v)) JsonPath.select(json(v), "$[*]") else listOf(v)
        else -> listOf(v)
    }

    companion object {
        private val OPS = listOf("&&", "||", "%%")
        private val MARKS = listOf("@css:", "@xpath:", "@json:", "@@", "$.", "$[", "//")
        private val PUT = Regex("@put:(\\{[^}]+?\\})", RegexOption.IGNORE_CASE)
        private val GET = Regex("@get:\\{([^}]+?)\\}", RegexOption.IGNORE_CASE)
        private val EVAL = Regex("\\{\\{([\\s\\S]*?)\\}\\}")
        private val INNER = Regex("\\{(\\$\\.[^}]+)\\}")
        private val GROUP = Regex("\\$(\\d{1,2})")
        private val BRACKET = Regex("\\[(!?)\\s*(-?\\d*(?:\\s*[:,]\\s*-?\\d*)*)\\s*\\]$")
        private val DOTTED = Regex("([.!])(-?\\d+(?::-?\\d+)*)$")
        private val ATTR = Regex("/@([\\w:-]+)$")
        private val JS = Regex("<js>([\\s\\S]*?)</js>|@js:([\\s\\S]*)$", RegexOption.IGNORE_CASE)

        /** 把规则切成依次执行的步骤，前一步的结果是后一步的输入 */
        internal fun steps(rule: String): List<Pair<Boolean, String>> {
            val out = ArrayList<Pair<Boolean, String>>()
            var at = 0
            for (m in JS.findAll(rule)) {
                rule.substring(at, m.range.first).trim().takeIf { it.isNotEmpty() }?.let { out.add(false to it) }
                out.add(true to m.groupValues[1].ifEmpty { m.groupValues[2] })
                at = m.range.last + 1
            }
            rule.substring(at).trim().takeIf { it.isNotEmpty() }?.let { out.add(false to it) }
            return out
        }

        fun text(v: Any?): String = when (v) {
            null -> ""
            is String -> v
            is Element -> v.outerHtml()
            is Groups -> v.values.firstOrNull().orEmpty()
            is List<*> -> v.joinToString("\n") { text(it) }
            is Double -> if (v % 1.0 == 0.0 && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()
            else -> v.toString()
        }

        /** 相对网址补全；网址后面可以跟 ,{请求选项} */
        fun resolve(base: String, target: String): String {
            val t = target.trim()
            if (t.isEmpty() || t.startsWith("data:") || HTTP.containsMatchIn(t)) return t
            val cut = OPTIONS.find(t)?.range?.first ?: t.length
            val b = base.substring(0, OPTIONS.find(base)?.range?.first ?: base.length)
            return (runCatching { URL(URL(b), t.substring(0, cut)).toString() }.getOrDefault(t.substring(0, cut))) + t.substring(cut)
        }

        private val HTTP = Regex("^https?://", RegexOption.IGNORE_CASE)
        val OPTIONS = Regex("\\s*,\\s*(?=\\{)")
        fun host(url: String): String = runCatching { URI(url.substringBefore(",").trim()).host }.getOrNull().orEmpty()
    }
}
