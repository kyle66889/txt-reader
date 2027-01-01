package app.tingshu.reader.web

/** 各网站搜索页的格式五花八门，这里把书名、作者等整理成统一的样子 */
object Tidy {
    private val STATUS = "连载中?|已?完结|已?完本|全本|全集|出版|精校版?|校对版?|VIP|vip|新书|热门|推荐"
    private val TAGGED = Regex("[\\[【（(「]\\s*(?:$STATUS)\\s*[\\]】）)」]")
    private val TAIL = Regex("[\\s_\\-—|,，]*(?:最新章节(?:目录|列表)?|无弹窗(?:广告)?|全文(?:免费)?(?:在线)?阅读|免费(?:在线)?阅读|在线阅读|txt(?:全集|全本)?(?:免费)?下载|全集下载|小说阅读)+$", RegexOption.IGNORE_CASE)
    private const val FIELD = "类别|分类|类型|状态|字数|更新|最新|简介|人气|点击"
    // 外国作者名里有“·”，只有两边空开时才当分隔符
    private val AUTHOR_END = Regex("[\\s,，;；/|]+(?:$FIELD).*$|(?:$FIELD)\\s*[:：].*$|\\s*[/|].*$|\\s+·\\s+.*$|\\s{2,}.*$")

    private fun first(s: String) = s.lineSequence().map { it.trim(' ', '\t', '\u3000', '\u00A0') }.firstOrNull { it.isNotEmpty() }.orEmpty()

    fun name(raw: String): String {
        var s = first(raw).replace(Regex("^(?:书\\s*名|小说名?|名称)\\s*[:：]\\s*"), "")
        Regex("^(?:[\\[【(（][^\\]】)）]{0,8}[\\]】)）]|[^《]{0,8}[:：])?\\s*《([^》]+)》").find(s)?.let { s = it.groupValues[1] }
        s = s.replace(TAGGED, " ").trim()
        // 整个名字都是这些字时（比如书就叫“推荐”），不去掉
        s = s.replace(TAIL, "").ifEmpty { s }
        s = s.replace(Regex("^\\d{1,3}\\s*[.、．]\\s*(?=\\D)"), "")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    fun author(raw: String): String {
        var s = first(raw.replace(Regex("作\\s*者\\s*[:：]\\s*\\n\\s*"), "作者："))
        s = s.replace(Regex("^.*?作\\s*者\\s*[:：]\\s*"), "").replace(Regex("^作者\\s+"), "").replace(AUTHOR_END, "")
        s = s.replace(Regex("\\s*[\\[【（(]?\\s*著\\s*[\\]】）)]?$"), "").trim()
        return if (s.length > 30 || s.matches(Regex("[\\d\\s:.-]+")) || "http" in s) "" else s
    }

    fun kind(raw: String): String = raw.split(Regex("[\\n,，/|、\\s]+")).asSequence().map { it.replace(Regex("^(?:类别|分类|类型|状态|标签|字数)[:：]"), "").trim('[', ']', '【', '】') }
        .filter { it.length in 2..8 && !it.contains(Regex("\\d{4}|\\d+[:-]\\d+|作者|更新|http")) && !it.matches(Regex("[\\d.]+")) }.distinct().take(3).joinToString(" · ")

    fun intro(raw: String, name: String): String {
        val s = raw.replace(Regex("\\s+"), " ").trim().replace(Regex("^(?:内容|小说|作品)?(?:简介|介绍)(?:\\s*[:：]\\s*|\\s+)"), "").trim()
        return if (s == name) "" else s
    }

    /** 显示用：有的书源在“最新章节”里放的是连载状态 */
    fun newest(s: String) = if (s.isEmpty() || Regex("^(?:状态|更新)[:：]").containsMatchIn(s)) s else if (s in setOf("完结", "已完结", "全集完结", "连载", "连载中")) "状态：$s" else "最新：$s"

    fun latest(raw: String): String = first(raw).replace(Regex("^(?:最新章节|最新更新|最新|更新至?|更新到)\\s*[:：]?\\s*"), "").trim().take(60)

    /** 比较书名、作者时不看空格和标点 */
    fun key(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    /** 搜的词可以用空格隔开，比如“书名 作者” */
    fun words(s: String): List<String> = s.split(Regex("\\s+")).filter { key(it).isNotEmpty() }
    fun relevant(r: WebResult, word: String): Boolean = (key(r.name) + "\n" + key(r.author)).let { t -> key(word) in t || words(word).all { key(it) in t } }

    // ---- 换源时对齐章节 ----

    private val HEAD = Regex("^\\s*(?:正文\\s*)?(?:第\\s*([0-9零〇一二两三四五六七八九十百千万]+)\\s*[章节回卷话集]|(\\d+)\\s*[.、．]?)\\s*")
    private class Title(s: String) {
        private val m = HEAD.find(s)
        val number: Int? = m?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }?.let { it.toIntOrNull() ?: ChineseNumber.parse(it) }
        val text = key((if (m != null) s.substring(m.range.last + 1) else s).replace(Regex("[（(【\\[].*?[）)】\\]]"), ""))
    }

    /** 在新目录里找到原来读的那一章：先看章名，再看章号，都没有就按位置 */
    fun align(old: List<String>, at: Int, new: List<String>): Int {
        if (new.isEmpty()) return 0
        val want = Title(old.getOrNull(at) ?: return 0)
        val titles = new.map { Title(it) }
        fun near(ok: (Title) -> Boolean) = titles.indices.filter { ok(titles[it]) }.minByOrNull { kotlin.math.abs(it - at) }
        return (if (want.text.length >= 2) near { it.text == want.text && it.number == want.number } ?: near { it.text == want.text } else null)
            ?: want.number?.let { n -> near { it.number == n } } ?: at.coerceIn(new.indices)
    }
}

object ChineseNumber {
    private val IN_TITLE = Regex("(第\\s*)([零〇一二两三四五六七八九十百千万]+)(\\s*[章节回卷])")
    fun inTitle(t: String) = IN_TITLE.replace(t) { m -> m.groupValues[1] + (parse(m.groupValues[2]) ?: m.groupValues[2]) + m.groupValues[3] }

    fun parse(s: String): Int? {
        var total = 0; var part = 0; var digit = 0
        for (c in s) when (c) {
            '十', '百', '千' -> { part += (if (digit == 0) 1 else digit) * when (c) { '十' -> 10; '百' -> 100; else -> 1000 }; digit = 0 }
            '万' -> { total += (part + digit) * 10_000; part = 0; digit = 0 }
            else -> digit = digit * (if (part == 0) 10 else 1) + when (c) { '零', '〇' -> 0; '两' -> 2; else -> "一二三四五六七八九".indexOf(c).let { if (it < 0) return null else it + 1 } }
        }
        return (total + part + digit).takeIf { it > 0 }
    }
}
