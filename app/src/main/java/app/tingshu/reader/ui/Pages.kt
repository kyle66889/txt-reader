package app.tingshu.reader.ui

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineHeightSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import app.tingshu.reader.core.ChapterText
import app.tingshu.reader.data.Book
import app.tingshu.reader.web.RuleException
import java.util.concurrent.Executors

data class PageStyle(val width: Int, val height: Int, val textSize: Float, val spacing: Float, val typeface: Typeface)

/** 一章排版后的分页结果。 */
class PagedChapter(val index: Int, val content: ChapterText, val layout: StaticLayout, private val firstLines: IntArray, val placeholder: Boolean = false) {
    val pageCount get() = firstLines.size
    fun firstLine(page: Int) = firstLines[page]
    fun lastLine(page: Int) = (if (page + 1 < pageCount) firstLines[page + 1] else layout.lineCount) - 1
    fun startOffset(page: Int) = layout.getLineStart(firstLines[page])
    fun endOffset(page: Int) = layout.getLineEnd(lastLine(page))
    fun top(page: Int) = layout.getLineTop(firstLines[page])
    fun pageOf(offset: Int): Int {
        val line = layout.getLineForOffset(offset.coerceIn(0, content.text.length))
        val i = firstLines.binarySearch(line)
        return if (i >= 0) i else -i - 2
    }
}

/** 按章排版并缓存。相邻章节在后台提前排好，翻页时不用等。 */
class Paginator(val book: Book, private val onReady: (Int) -> Unit) {
    private val cache = LinkedHashMap<Int, PagedChapter>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = HashSet<Int>()
    /** 联网的章节单独下载，不耽误排版 */
    private val network = Executors.newFixedThreadPool(2)
    private val fetching = HashSet<Int>()
    /** 没取到的章节和原因；翻到时可以重试 */
    private val failed = HashMap<Int, String>()
    private var style: PageStyle? = null
    private var gen = 0

    fun setStyle(s: PageStyle) {
        if (s == style) return
        style = s
        gen++
        cache.clear()
        pending.clear()
    }

    val hasStyle get() = style != null

    fun cached(i: Int) = cache[i]

    /** 正文还没下载好时，先返回一页提示，下载完再通过 onReady 换成正文 */
    fun get(i: Int): PagedChapter {
        cache[i]?.let { return it }
        val text = book.ready(i)
        if (text == null) fetch(i)
        return build(i, style!!, text ?: ChapterText(failed[i]?.let { "没有取到这一章：$it\n\n点一下屏幕中间重试，也可以在上方菜单里换源" } ?: "正在加载…", 0), text == null).also { put(it) }
    }

    /** 当前章下载失败时重新下载；返回 false 表示没有失败 */
    fun retry(i: Int): Boolean {
        if (failed.remove(i) == null) return false
        cache.remove(i)
        get(i)
        return true
    }

    private fun fetch(i: Int) {
        if (i in failed || !fetching.add(i) || network.isShutdown) return
        network.execute {
            val e = runCatching { book.load(i) }.exceptionOrNull()
            main.post {
                fetching.remove(i)
                if (e != null) failed[i] = (e as? RuleException)?.message ?: "网络不通或网站没有响应" else failed.remove(i)
                if (cache[i]?.placeholder == true) cache.remove(i)
                if (style != null) onReady(i)
            }
        }
    }

    fun prefetch(center: Int) {
        val s = style ?: return
        for (i in intArrayOf(center + 1, center - 1)) {
            if (i !in book.chapters.indices || i in cache || i in pending) continue
            if (book.meta.web && book.ready(i) == null) { fetch(i); continue }
            pending.add(i)
            val g = gen
            worker.execute {
                val p = runCatching { build(i, s, book.ready(i)!!) }.getOrNull()
                main.post {
                    if (g != gen) return@post
                    pending.remove(i)
                    if (p != null && i !in cache) { put(p); onReady(i) }
                }
            }
        }
    }

    private fun put(p: PagedChapter) {
        cache[p.index] = p
        while (cache.size > 6) cache.remove(cache.keys.maxByOrNull { kotlin.math.abs(it - p.index) }!!)
    }

    fun close() { gen++; main.removeCallbacksAndMessages(null); worker.shutdownNow(); network.shutdownNow() }

    private fun build(i: Int, s: PageStyle, content: ChapterText, placeholder: Boolean = false): PagedChapter {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { textSize = s.textSize; typeface = s.typeface }
        val text = SpannableString(content.text)
        if (content.titleLength > 0) {
            text.setSpan(RelativeSizeSpan(1.35f), 0, content.titleLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(StyleSpan(Typeface.BOLD), 0, content.titleLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text.setSpan(ParagraphGap(content.titleLength, (s.textSize * 0.9f).toInt(), (s.textSize * 0.45f).toInt()), 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, s.width)
            .setLineSpacing(0f, s.spacing).setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE).setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()

        val fm = paint.fontMetrics
        val firsts = ArrayList<Int>()
        var first = 0
        firsts.add(0)
        for (l in 1 until layout.lineCount) {
            // 最后一行只要字形放得下即可，行距和段距可以超出页底
            if (layout.getLineBaseline(l) + fm.descent - layout.getLineTop(first) > s.height) { first = l; firsts.add(l) }
        }
        return PagedChapter(i, content, layout, firsts.toIntArray(), placeholder)
    }

    private class ParagraphGap(private val titleEnd: Int, private val titleGap: Int, private val gap: Int) : LineHeightSpan {
        override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
            if (end <= 0 || text[end - 1] != '\n') return
            val g = if (titleEnd > 0 && end == titleEnd + 1) titleGap else gap
            fm.descent += g
            fm.bottom += g
        }
    }
}
