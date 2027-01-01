package app.tingshu.reader.core

/** 整理古登堡计划的 TXT：去掉版权说明，把固定宽度的断行接回成段，并按目录分章 */
object Gutenberg {
    private val START = Regex("\\*\\*\\* ?START OF TH(?:E|IS) PROJECT GUTENBERG[^*]*\\*\\*\\*")
    private val END = Regex("\\*\\*\\* ?END OF TH(?:E|IS) PROJECT GUTENBERG|(?m)^End of (?:the )?Project Gutenberg")
    private val RULE = Regex("[\\s\\-=*_~—－＊]*|/p|p/")
    private val ITALIC = Regex("(?<![A-Za-z0-9_])_([^_]{1,2000}?)_(?![A-Za-z0-9_])")
    /** 插图说明里的章名，只剩下收尾的括号 */
    private val STRAY = Regex("(?m)^([^\\[\\n]{1,60})]$")
    private val CREDIT = Regex("^(?:Produced by|E-?text prepared by|This e-?(?:book|text) was produced|\\[?Transcriber|(?:Title|Author|Language|Editor|Release date): )", RegexOption.IGNORE_CASE)

    fun matches(raw: String) = START.containsMatchIn(raw.substring(0, minOf(raw.length, 20_000)))

    /** 整理好的全文，和它的章节 */
    fun prepare(raw: String): Pair<String, List<Chapter>> {
        val marked = clean(raw)
        // 正文都缩进、只有标题顶格的书（比如鲁迅的集子），标题已经认出来了
        val titles = ArrayList<Pair<Int, String>>()
        val sb = StringBuilder(marked.length)
        for (l in marked.split('\n')) {
            if (l.startsWith(MARK)) titles.add(sb.length to l.substring(1))
            sb.append(l.removePrefix(MARK)).append('\n')
        }
        val text = sb.toString()
        if (titles.size < 3) return text to chapters(text)
        val known = titles.map { it.first }.toSet()
        return text to ChapterParser.split(text, (titles + ChapterParser.parse(text).filter { it.hasHeading && it.start !in known }.map { it.start to it.title }).sortedBy { it.first })
    }

    private const val MARK = "\u0001"

    internal fun clean(raw: String): String {
        val t = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val from = START.find(t)?.range?.let { it.last + 1 } ?: 0
        val to = END.find(t, from)?.range?.first ?: t.length
        val lines = GLUED.replace(t.substring(from, to), "$1\n$2").split('\n')
        val english = Language.english(t.substring(from, minOf(to, from + 200_000)))
        val out = if (english) english(lines) else chinese(lines)
        // 文件里原来就有的说明，最多出现在开头几段
        val first = (0 until minOf(6, out.size)).filter { CREDIT.containsMatchIn(out[it]) }.toSet()
        return out.filterIndexed { i, _ -> i !in first }.joinToString("\n").let { if (english) ITALIC.replace(it, "$1").replace(STRAY, "$1") else it }
    }

    /** 这份文件每行最多多少字；不是固定宽度断行的返回 0 */
    private fun width(lines: List<String>, limit: Int, near: Int): Int {
        val len = lines.map { it.trimEnd().length }.filter { it > limit / 4 }.sorted()
        if (len.size < 20) return 0
        val w = len[len.size * 97 / 100]
        return if (w <= limit && len.count { it in w - near..w } > len.size * 3 / 10) w else 0
    }

    /** 显示宽度：汉字算两格，英文和数字算一格 */
    private fun cells(s: String) = s.trimEnd { isBlank(it) }.sumOf { if (it.code < 0x2E80 && it !in "“”‘’—…·") 1 else 2.toInt() }

    private fun chinese(all: List<String>): List<String> {
        // 有的文件每行之间都多空一行，先还原成正常的行距
        val filled = all.indices.filter { !all[it].all(::isBlank) }
        val single = filled.zipWithNext().count { (a, b) -> b - a == 2 }
        val lines = if (single > filled.size * 7 / 10) filled.zipWithNext().flatMap { (a, b) -> if (b - a > 2) listOf(all[a], "") else listOf(all[a]) } + filled.takeLast(1).map { all[it] } else all
        // 同一个文件里，前后每行的宽度也可能不同，所以一段一段地量
        val full = IntArray(lines.size / BLOCK + 1) { k ->
            val w = (maxOf(0, k * BLOCK - BLOCK / 2) until minOf(lines.size, (k + 1) * BLOCK + BLOCK / 2)).map { cells(lines[it]) }.filter { it > 30 }.sorted()
            val top = if (w.size < 5) 0 else w[w.size * 9 / 10]
            if (top in 40..110 && w.count { it in top - 5..top + 2 } * 5 > w.size * 2) top else 0
        }
        val margin = lines.filter { !it.all(::isBlank) }.groupingBy { indent(it) }.eachCount().maxByOrNull { it.value }?.key ?: 0
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var open = false // 上一行写满了，下一行接着它
        fun end() { if (sb.isNotEmpty()) out.add(sb.toString()); sb.setLength(0); open = false }
        for ((i, l) in lines.withIndex()) {
            val s = l.trim { isBlank(it) }
            if (RULE.matches(s)) { end(); continue }
            val title = margin >= 3 && indent(l) <= 1 && s.length <= 20 && s.none { it in "。，！？；…：" } && s.any(Language::han)
            val heading = title || s.length <= 45 && ChapterParser.isStrongHeading(s)
            if (!open || heading || indent(l) >= margin + 2) end()
            if (sb.isNotEmpty() && sb.last().code < 128 && sb.last().isLetterOrDigit() && s[0].code < 128 && s[0].isLetterOrDigit()) sb.append(' ')
            if (title) sb.append(MARK)
            sb.append(s)
            val w = full[i / BLOCK]
            open = w > 0 && !heading && cells(l) >= w - 5
        }
        end()
        return out
    }

    private fun indent(l: String) = cells(l.takeWhile { isBlank(it) } + "|") - 1
    private const val BLOCK = 40

    private fun english(lines: List<String>): List<String> {
        val w = width(lines, 90, 12)
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var last = ""
        for (l in lines) {
            val s = l.trim()
            if (s.isEmpty() || RULE.matches(s)) {
                if (sb.isNotEmpty()) out.add(sb.toString())
                sb.setLength(0)
                last = ""
                continue
            }
            // 只有放不下下一个词才换行的，才是同一段；诗句和地址保持分行
            val wrapped = last.isNotEmpty() && w > 0 && last.length + 1 + s.substringBefore(' ').length > w - 6
            if (sb.isNotEmpty()) {
                if (!wrapped) { out.add(sb.toString()); sb.setLength(0) }
                else if (!(sb.endsWith("-") && !sb.endsWith("--"))) sb.append(' ')
            }
            sb.append(s.replace(SPACES, " "))
            last = l.trimEnd()
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out.filterNot { it.startsWith("[Illustration") && it.endsWith("]") }
    }

    /** 有的文件把下一回的标题粘在了“且听下回分解。”后面 */
    private val GLUED = Regex("(分解[。．！]?[」”]?)(第[零〇○一二三四五六七八九十百]{1,6}回[\\s　\u00A0]+\\S)")
    private val SPACES = Regex(" {2,}")

    // ---- 分章 ----

    private val CONTENTS = Regex("^(?:table of )?contents\\.?:?$", RegexOption.IGNORE_CASE)
    private val ROMAN = Regex("^(?:[IVXLC]+|\\d{1,3})\\.?(?:\\s+.{1,70})?$")

    fun chapters(text: String): List<Chapter> {
        if (!Language.english(text.take(200_000))) return ChapterParser.parse(text)
        val lines = ArrayList<IntArray>()
        var i = 0
        while (i < text.length) { var e = text.indexOf('\n', i); if (e < 0) e = text.length; lines.add(intArrayOf(i, e)); i = e + 1 }
        fun line(k: Int) = text.substring(lines[k][0], lines[k][1])
        fun name(s: String) = s.replace(PAGE, "").trim().let { if (' ' in it) it else s.trim() }
        fun key(s: String) = name(s).lowercase().filter { it.isLetterOrDigit() }

        // 有目录的书，照着目录到正文里找同样的标题
        val at = lines.indices.take(600).firstOrNull { lines[it][1] - lines[it][0] < 30 && CONTENTS.matches(line(it)) }
        if (at != null) {
            val keys = LinkedHashMap<String, String>()
            var k = at + 1
            while (k < lines.size && lines[k][1] - lines[k][0] <= 160) {
                val s = line(k)
                val n = key(s)
                // 目录里的第一项再次出现，说明正文开始了
                if (n.isNotEmpty() && (n in keys || k + 1 < lines.size && lines[k + 1][1] - lines[k + 1][0] <= 160 && n + key(line(k + 1)) in keys)) break
                if (n.isNotEmpty()) keys[n] = s
                k++
            }
            val heads = ArrayList<Pair<Int, String>>()
            val seen = HashSet<String>()
            var n = k
            while (n < lines.size) {
                if (lines[n][1] - lines[n][0] <= 160) {
                    val one = key(line(n))
                    val two = if (n + 1 < lines.size && lines[n + 1][1] - lines[n + 1][0] <= 160) one + key(line(n + 1)) else one
                    val hit = if (two in keys) two else one
                    if (hit.length > 1 && hit in keys && seen.add(hit)) { heads.add(lines[n][0] to name(keys.getValue(hit))); if (hit == two && two != one) n++ }
                }
                n++
            }
            if (heads.size >= 3 && heads.size * 2 >= keys.size) return ChapterParser.split(text, heads)
        }
        val plain = ChapterParser.parse(text)
        if (plain.any { it.hasHeading }) return plain
        // 没有目录、也没有 Chapter 字样，只有 I. II. III. 的
        val roman = lines.indices.filter { lines[it][1] - lines[it][0] in 1..80 && ROMAN.matches(line(it)) }
        return if (roman.size >= 3) ChapterParser.split(text, roman.map { lines[it][0] to line(it) }) else plain
    }

    private val PAGE = Regex("[\\s.]+\\d{1,4}\\s*$")
}
