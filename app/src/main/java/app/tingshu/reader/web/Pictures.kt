package app.tingshu.reader.web

import android.graphics.BitmapFactory
import org.jsoup.parser.Parser

/** 从漫画书源取到的内容里找出图片 */
object Pictures {
    private val IMG = Regex("<(?:amp-)?img\\b", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("([\\w:-]+)\\s*=\\s*", RegexOption.IGNORE_CASE)
    /** 懒加载的图片，真正的网址写在这些属性里，src 只是占位图 */
    private val LAZY = Regex("data-(?:original|src|url|lazy|echo|r-src|lazy-src|actualsrc|image|img|cfsrc|page-image-url|original-src)", RegexOption.IGNORE_CASE)
    private val LINK = Regex("^(?:https?:)?//\\S+|^/[^/\\s<>]\\S*|^https?:/\\S+", RegexOption.IGNORE_CASE)

    /** [s] 可能是带 <img> 的网页片段，也可能是一行一个网址 */
    fun find(s: String, base: String): List<String> {
        val t = if (!IMG.containsMatchIn(s) && "&lt;img" in s) Parser.unescapeEntities(s, false) else s
        val tags = IMG.findAll(t).toList()
        val raw = if (tags.isEmpty()) t.lineSequence().map { it.trim() }.filter { LINK.containsMatchIn(it) }.toList() else tags.mapNotNull { tag(t, it.range.last + 1) }
        return raw.mapNotNull { resolve(it, base) }
    }

    /** 网址后面可以带 ,{"headers":{…}}，里面的引号会让普通的网页解析器提前结束，所以自己读 */
    private fun tag(t: String, from: Int): String? {
        var i = from
        val found = LinkedHashMap<String, String>()
        while (i < t.length && t[i] != '>') {
            val m = ATTR.matchAt(t, i) ?: run { i++; null } ?: continue
            i = m.range.last + 1
            val q = t.getOrNull(i)?.takeIf { it == '"' || it == '\'' }
            if (q != null) i++
            val sb = StringBuilder()
            while (i < t.length) {
                val c = t[i]
                if (c == '{' && sb.trimEnd().endsWith(',')) { val end = braces(t, i); sb.append(t, i, end); i = end; continue }
                if (if (q != null) c == q else c.isWhitespace() || c == '>') break
                sb.append(c); i++
            }
            if (q != null) i++
            found.putIfAbsent(m.groupValues[1].lowercase(), Parser.unescapeEntities(sb.toString(), true).trim())
        }
        val src = found["src"].orEmpty()
        if (src.contains(Rules.OPTIONS)) return src
        return found.entries.firstOrNull { LAZY.matches(it.key) && it.value.isNotEmpty() && !it.value.startsWith("data:") }?.value ?: src.ifEmpty { null }
    }

    private fun braces(t: String, from: Int): Int {
        var depth = 0
        for (i in from until t.length) { if (t[i] == '{') depth++ else if (t[i] == '}' && --depth == 0) return i + 1 }
        return t.length
    }

    private fun resolve(u: String, base: String): String? {
        if (u.isBlank() || u.trimStart().startsWith(",")) return null // 没有网址，只有选项
        val r = Rules.resolve(base, u.replace("\n", "").replace("\\/", "/"))
        return r.takeIf { it.startsWith("http", true) }
    }

    /** 宽和高；不是图片时返回 null */
    fun size(b: ByteArray): Pair<Int, Int>? = BitmapFactory.Options().apply { inJustDecodeBounds = true }.let { o -> BitmapFactory.decodeByteArray(b, 0, b.size, o); if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null }
}
