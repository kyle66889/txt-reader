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
import java.util.concurrent.Executors

data class PageStyle(val width: Int, val height: Int, val textSize: Float, val spacing: Float, val typeface: Typeface)

/** 一章排版后的分页结果。 */
class PagedChapter(val index: Int, val content: ChapterText, val layout: StaticLayout, private val firstLines: IntArray) {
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
class Paginator(val book: Book, private val onReady: () -> Unit) {
    private val cache = LinkedHashMap<Int, PagedChapter>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = HashSet<Int>()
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

    fun get(i: Int): PagedChapter = cache[i] ?: build(i, style!!).also { put(it) }

    fun prefetch(center: Int) {
        val s = style ?: return
        for (i in intArrayOf(center + 1, center - 1)) {
            if (i !in book.chapters.indices || i in cache || !pending.add(i)) continue
            val g = gen
            worker.execute {
                val p = runCatching { build(i, s) }.getOrNull()
                main.post {
                    if (g != gen) return@post
                    pending.remove(i)
                    if (p != null && i !in cache) { put(p); onReady() }
                }
            }
        }
    }

    private fun put(p: PagedChapter) {
        cache[p.index] = p
        while (cache.size > 6) cache.remove(cache.keys.maxByOrNull { kotlin.math.abs(it - p.index) }!!)
    }

    fun close() { gen++; main.removeCallbacksAndMessages(null); worker.shutdownNow() }

    private fun build(i: Int, s: PageStyle): PagedChapter {
        val content = book.load(i)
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
        return PagedChapter(i, content, layout, firsts.toIntArray())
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
