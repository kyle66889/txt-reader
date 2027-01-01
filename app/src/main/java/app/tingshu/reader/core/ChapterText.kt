package app.tingshu.reader.core

data class Sentence(val start: Int, val end: Int)

/**
 * 一章排好段落的正文。显示、朗读、进度都用 [text] 里的字符位置，
 * 它与字体字号无关，所以改字体不会丢位置。
 */
class ChapterText(val text: String, val titleLength: Int) {
    val sentences: List<Sentence> by lazy { SentenceSplitter.split(text) }

    /** 从 offset 开始朗读时的句子：优先取 offset 之后、limit 之前开始的第一句。 */
    fun sentenceFrom(offset: Int, limit: Int = Int.MAX_VALUE): Int {
        val next = sentences.indexOfFirst { it.start >= offset }
        if (next >= 0 && sentences[next].start < limit) return next
        return sentenceAt(offset)
    }

    /** 包含 offset 的句子；落在空隙里则取后一句。 */
    fun sentenceAt(offset: Int): Int {
        val i = sentences.indexOfFirst { it.end > offset }
        return if (i >= 0) i else (sentences.size - 1).coerceAtLeast(0)
    }

    companion object {
        /** 去掉空行和杂乱缩进，段首统一缩进两个全角空格。 */
        fun format(raw: String, hasHeading: Boolean): ChapterText {
            val sb = StringBuilder(raw.length + 64)
            var title = 0
            var first = true
            var i = 0
            while (i < raw.length) {
                var e = raw.indexOf('\n', i)
                if (e < 0) e = raw.length
                var a = i
                var b = e
                while (a < b && isBlank(raw[a])) a++
                while (b > a && isBlank(raw[b - 1])) b--
                if (b > a) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    if (first && hasHeading) {
                        sb.append(raw, a, b)
                        title = sb.length
                    } else sb.append("\u3000\u3000").append(raw, a, b)
                    first = false
                }
                i = e + 1
            }
            return ChapterText(sb.toString(), title)
        }
    }
}

object SentenceSplitter {
    private const val ENDERS = "。！？!?…；;"
    private const val CLOSERS = "”’」』）)】》〉"
    private const val PAUSES = "，,、：:—"
    private const val MAX = 160
    private val ABBREVIATIONS = setOf("Mr", "Mrs", "Ms", "Dr", "St", "Prof", "Capt", "Col", "Gen", "Lieut", "Lt", "Sergt", "Rev", "Hon", "Messrs", "Mme", "Mlle", "Mt", "vs")
    private const val MIN_CUT = 40

    fun split(t: String): List<Sentence> {
        val out = ArrayList<Sentence>()
        var start = 0
        var pause = -1
        var space = -1
        var i = 0
        fun cut(end: Int) {
            add(t, start, end, out)
            start = end
            pause = -1
        }
        while (i < t.length) {
            val c = t[i]
            when {
                c == '\n' -> { cut(i); start = ++i }
                c in ENDERS || (c == '.' && (i + 1 >= t.length || isBlank(t[i + 1]) || t[i + 1] in CLOSERS || t[i + 1] == '"') && !abbreviation(t, start, i)) -> {
                    i++
                    while (i < t.length && (t[i] in ENDERS || t[i] in CLOSERS)) i++
                    // 英文直引号不分左右：本句里数量为奇数时，它才是收尾的引号
                    if (i < t.length && t[i] == '"' && (start until i).count { t[it] == '"' } % 2 == 1) i++
                    cut(i)
                }
                else -> {
                    if (c in PAUSES) pause = i + 1
                    if (c == ' ') space = i
                    i++
                    if (i - start >= MAX) {
                        var end = if (pause - start >= MIN_CUT) pause
                            // 英文不能从单词中间断开
                            else if (c.code < 128 && c.isLetterOrDigit() && space - start >= MIN_CUT) space else i
                        if (end < t.length && t[end].isLowSurrogate()) end++
                        cut(end)
                        if (i < end) i = end
                    }
                }
            }
        }
        cut(t.length)
        return out
    }

    /** Mr. 和 J. K. 这样的缩写后面不是句子结尾 */
    private fun abbreviation(t: String, start: Int, dot: Int): Boolean {
        if (dot + 1 >= t.length || t[dot + 1] != ' ') return false
        var a = dot
        while (a > start && t[a - 1].code < 128 && t[a - 1].isLetter()) a--
        val w = t.substring(a, dot)
        return w in ABBREVIATIONS || w.length == 1 && w[0] in 'A'..'Z' && w != "I"
    }

    private fun add(t: String, from: Int, to: Int, out: MutableList<Sentence>) {
        var a = from
        var b = to
        while (a < b && isBlank(t[a])) a++
        while (b > a && isBlank(t[b - 1])) b--
        // 纯符号（*** 或 ————）没什么可读的，有的引擎还会卡住
        if ((a until b).any { t[it].isLetterOrDigit() || t[it].isSurrogate() }) out.add(Sentence(a, b))
    }

    /** 交给 TTS 的文字。只做等长替换，朗读进度回调的位置才能对得上。 */
    fun speakable(t: String, s: Sentence): String =
        buildString(s.end - s.start) { for (i in s.start until s.end) append(if (t[i] in "*#=_~|^<>\\/●■◆★☆※") ' ' else t[i]) }
}
