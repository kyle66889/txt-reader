package app.tingshu.reader.core

/** [start, end) 是在整本书文本里的字符位置；hasHeading 表示第一行就是标题。 */
data class Chapter(val title: String, val start: Int, val end: Int, val hasHeading: Boolean)

/** 自动分章。先用“第X章”一类的强规则，不行再试“1、xxx”，最后按字数切。 */
object ChapterParser {
    private const val NUM = "[零〇○一二两兩三四五六七八九十百千万萬廿卅0-9０-９]{1,9}"
    private const val SEP = "[\\s　:：、.．,，\\-—–_·•《「『（(【\\[\\]】)）]"
    private const val MAX_TITLE = 45

    /** 章、卷后面可以直接接标题；回、节、部等字在正文里太常见，后面必须有分隔。 */
    private val STRONG = Regex(
        "^[【\\[（(《〈]?(?:正文|[^第。！？!?，,]{1,20}[\\s　]+)?[\\s　]*[【\\[（(]?第[\\s　]*$NUM[\\s　]*" +
            "(?:[章卷](?![节節])|[节節回集部篇话話幕折](?=$|$SEP)).*$"
    )
    private val SPECIAL = Regex(
        "^[【\\[（(]?(?:序章|序言|自序|代序|序幕|序|楔子|引子|引言|前言|尾声|尾聲|后记|後記|终章|終章|大结局|大結局|" +
            "完本感言|附录|附錄|内容简介|內容簡介|番外[篇]?$NUM?)(?:$SEP.*)?$"
    )
    private val ENGLISH = Regex(
        "^(?:(?:chapter|part|volume)\\s+(?:\\d+|[ivxlc]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)\\b.*|prologue|epilogue)$",
        RegexOption.IGNORE_CASE
    )
    private val VOLUME = Regex("^卷[\\s　]*$NUM(?:$SEP.*)?$")
    private val NUMBERED = Regex("^[（(]?([0-9０-９]{1,4}|[零〇一二两三四五六七八九十百千]{1,7})(?:[)）、.．:：\\s　].{0,30})?$")

    private class Line(val start: Int, val end: Int, val title: String)

    fun parse(text: String): List<Chapter> {
        var heads = collect(text) { isStrongHeading(it) }
        if (heads.size < 2) {
            val numbered = collect(text) { NUMBERED.matches(it) && !endsLikeProse(it) }
            if (isSequential(numbered)) heads = numbered
        }
        heads = dropContentsList(text, heads)
        if (heads.isEmpty()) return splitBySize(text, 0, text.length) { "第 $it 部分" }

        return split(text, heads.map { it.start to it.title })
    }

    /** 在给定的标题处分开；每项是标题所在行的位置和标题 */
    fun split(text: String, heads: List<Pair<Int, String>>): List<Chapter> {
        val out = ArrayList<Chapter>(heads.size + 1)
        if (hasContent(text, 0, heads[0].first)) addChapter(text, out, Chapter("开头", 0, heads[0].first, false))
        for (i in heads.indices) {
            val end = if (i + 1 < heads.size) heads[i + 1].first else text.length
            addChapter(text, out, Chapter(heads[i].second, heads[i].first, end, true))
        }
        return out
    }

    fun isStrongHeading(s: String): Boolean {
        if (SPECIAL.matches(s) || ENGLISH.matches(s) || VOLUME.matches(s)) return !endsLikeProse(s)
        return STRONG.matches(s) && !endsLikeProse(s) && !s.contains('。')
    }

    private fun endsLikeProse(s: String) = s.last() in "。，,；;：:、”\"」"

    private inline fun collect(text: String, match: (String) -> Boolean): List<Line> {
        val out = ArrayList<Line>()
        var i = 0
        while (i < text.length) {
            var e = text.indexOf('\n', i)
            if (e < 0) e = text.length
            var a = i
            var b = e
            while (a < b && isBlank(text[a])) a++
            while (b > a && isBlank(text[b - 1])) b--
            if (b - a in 1..MAX_TITLE) {
                val s = text.substring(a, b)
                if (match(s)) out.add(Line(i, e, cleanTitle(s)))
            }
            i = e + 1
        }
        return out
    }

    private fun cleanTitle(s: String) = s.replace(Regex("[\\s　]+"), " ").trim()

    /** 编号必须基本连续递增，否则多半是正文里的列表。 */
    private fun isSequential(lines: List<Line>): Boolean {
        if (lines.size < 3) return false
        val nums = lines.map { toNumber(NUMBERED.find(it.title)?.groupValues?.get(1) ?: "") }
        val ok = nums.zipWithNext().count { (a, b) -> b == a + 1 }
        return ok >= (nums.size - 1) * 0.8
    }

    fun toNumber(s: String): Int {
        val digits = s.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("")
        digits.toIntOrNull()?.let { return it }
        var total = 0
        var cur = 0
        for (c in s) {
            val d = "零一二三四五六七八九".indexOf(if (c == '〇') '零' else if (c == '两') '二' else c)
            when {
                d >= 0 -> cur = d
                c == '十' -> { total += (if (cur == 0) 1 else cur) * 10; cur = 0 }
                c == '百' -> { total += cur * 100; cur = 0 }
                c == '千' -> { total += cur * 1000; cur = 0 }
                else -> return -1
            }
        }
        return total + cur
    }

    /** 去掉文件开头的目录，以及连续重复的标题：没有正文、且后面还会再出现的同名标题。 */
    private fun dropContentsList(text: String, heads: List<Line>): List<Line> {
        val last = HashMap<String, Int>()
        heads.forEachIndexed { i, h -> last[h.title.filterNot(::isBlank)] = i }
        return heads.filterIndexed { i, h ->
            val end = if (i + 1 < heads.size) heads[i + 1].start else text.length
            hasContent(text, h.end, end) || last[h.title.filterNot(::isBlank)] == i
        }
    }

    private fun hasContent(t: String, a: Int, b: Int): Boolean {
        for (i in a until b) if (!isBlank(t[i])) return true
        return false
    }

    private fun addChapter(text: String, out: MutableList<Chapter>, c: Chapter) {
        if (c.end - c.start <= MAX_CHAPTER) { out.add(c); return }
        val parts = splitBySize(text, c.start, c.end) { if (it == 1) c.title else "${c.title}（$it）" }
        parts.forEachIndexed { i, p -> out.add(if (i == 0) p.copy(hasHeading = c.hasHeading) else p) }
    }

    private const val MAX_CHAPTER = 30_000
    private const val PART = 6_000

    private inline fun splitBySize(text: String, from: Int, to: Int, name: (Int) -> String): List<Chapter> {
        val out = ArrayList<Chapter>()
        var a = from
        while (a < to) {
            var b = minOf(a + PART, to)
            if (b < to) {
                val nl = text.indexOf('\n', b)
                // 整本书没有换行时，退而在句号处切
                b = if (nl in b until minOf(b + PART, to)) nl + 1
                else (text.indexOfAny(charArrayOf('。', '！', '？'), b).takeIf { it in b until minOf(b + PART, to) } ?: (b - 1)) + 1
                if (b < to && text[b].isLowSurrogate()) b++
            }
            if (to - b < PART / 4) b = to
            if (hasContent(text, a, b)) out.add(Chapter(name(out.size + 1), a, b, false))
            a = b
        }
        return out
    }
}

internal fun isBlank(c: Char) = c.isWhitespace() || c == '\u3000' || c == '\u00A0' || c == '\uFEFF' || c == '\u200B'
