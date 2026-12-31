package app.tingshu.reader.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.BatteryManager
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import app.tingshu.reader.data.Book
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.data.ReadTheme
import java.util.Date
import kotlin.math.abs
import kotlin.math.floor

/** 分页阅读视图：点左右两侧或滑动翻页，点中间呼出菜单，长按从该句开始朗读。 */
class ReaderView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    interface Callback {
        fun onCenterTap()
        fun onLongPress(chapter: Int, offset: Int)
        /** byUser 为 false 时是朗读带动的翻页 */
        fun onPosition(chapter: Int, offset: Int, byUser: Boolean)
        fun onEdge(end: Boolean)
    }

    private data class Pos(val chapter: Int, val page: Int)

    var callback: Callback? = null
    private val prefs = Prefs.get(context)
    private val dp = resources.displayMetrics.density
    @Suppress("DEPRECATION") private val sp = resources.displayMetrics.scaledDensity
    private var pages: Paginator? = null
    private var theme: ReadTheme = prefs.theme
    private var insetTop = 0
    private var insetBottom = 0
    private var insetSide = 0

    private var cur = Pos(0, 0)
    /** 当前阅读位置；换字体后靠它找回原来的页 */
    private var anchor = 0
    private var placed = false

    private var speakChapter = -1
    private var speakStart = 0
    private var speakEnd = 0

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint()
    private val rect = RectF()
    private var left = 0f
    private var top = 0f

    val chapter get() = cur.chapter
    val offset get() = anchor
    val pageStart get() = current()?.startOffset(cur.page) ?: anchor
    val pageEnd get() = current()?.endOffset(cur.page) ?: Int.MAX_VALUE

    fun open(book: Book, chapter: Int, offset: Int) {
        pages?.close()
        pages = Paginator(book) { ready(it) }
        cur = Pos(chapter.coerceIn(book.chapters.indices), 0)
        anchor = offset
        placed = false
        relayout()
    }

    fun setInsets(top: Int, bottom: Int, side: Int) {
        if (top == insetTop && bottom == insetBottom && side == insetSide) return
        insetTop = top; insetBottom = bottom; insetSide = side
        relayout()
    }

    fun applyPrefs() { theme = prefs.theme; relayout() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = relayout()

    private fun relayout() {
        val p = pages ?: return
        if (width == 0 || height == 0) return
        finishAnim()
        val size = prefs.fontSize * sp
        val margin = prefs.margin * dp + insetSide
        // 版心取整字宽，中文左右边缘才能对齐
        val w = floor((width - margin * 2) / size).coerceAtLeast(4f) * size
        left = (width - w) / 2
        top = insetTop + HEADER * dp
        val h = height - top - insetBottom - FOOTER * dp
        p.setStyle(PageStyle((w + 1).toInt(), h.toInt().coerceAtLeast((size * 2).toInt()), size, prefs.lineSpacing / 10f, prefs.typeface()))
        cur = Pos(cur.chapter, p.get(cur.chapter).pageOf(anchor))
        p.prefetch(cur.chapter)
        placed = true
        invalidate()
    }

    fun goTo(chapter: Int, offset: Int, byUser: Boolean = true) {
        val p = pages ?: return
        if (!placed) { cur = Pos(chapter, 0); anchor = offset; return }
        finishAnim()
        val c = chapter.coerceIn(p.book.chapters.indices)
        settle(Pos(c, p.get(c).pageOf(offset)), offset, byUser)
    }

    fun shows(chapter: Int, offset: Int): Boolean =
        placed && chapter == cur.chapter && current()!!.let { offset >= it.startOffset(cur.page) && offset < it.endOffset(cur.page) }

    private var headerReserve = 0f
    /** 页眉右侧留给悬浮听书条的宽度，免得挡住章名 */
    fun setHeaderReserve(px: Float) { if (px != headerReserve) { headerReserve = px; invalidate() } }

    fun setSpeaking(chapter: Int, start: Int, end: Int) {
        if (chapter == speakChapter && start == speakStart && end == speakEnd) return
        speakChapter = chapter; speakStart = start; speakEnd = end
        invalidate()
    }

    private fun current() = if (placed) pages?.get(cur.chapter) else null

    private fun settle(p: Pos, offset: Int, byUser: Boolean) {
        cur = p
        anchor = offset
        pages?.prefetch(p.chapter)
        invalidate()
        callback?.onPosition(p.chapter, offset, byUser)
    }

    /** 后台排好或下载好了一章；如果正停在这一章，回到原来的位置 */
    private fun ready(chapter: Int) {
        val p = pages ?: return
        if (placed && chapter == cur.chapter) {
            val c = p.get(chapter)
            cur = Pos(chapter, c.pageOf(anchor))
            if (!c.placeholder) {
                if (anchor > c.content.text.length) anchor = c.startOffset(cur.page)
                callback?.onPosition(chapter, anchor, false)
            }
        }
        invalidate()
    }

    /** 重新下载没取到的当前章 */
    fun retry(): Boolean = placed && (pages?.retry(cur.chapter) == true).also { if (it) invalidate() }

    /** 当前位置在本章里的比例；正文还没下载好时算 0 */
    val fraction: Float get() = current()?.takeIf { !it.placeholder }?.let { anchor / it.content.text.length.coerceAtLeast(1).toFloat() }?.coerceIn(0f, 1f) ?: 0f

    private fun neighbor(dir: Int): Pos? {
        val p = pages ?: return null
        val page = cur.page + dir
        if (page in 0 until p.get(cur.chapter).pageCount) return Pos(cur.chapter, page)
        val c = cur.chapter + dir
        if (c !in p.book.chapters.indices) return null
        return Pos(c, if (dir > 0) 0 else p.get(c).pageCount - 1)
    }

    // ---- 翻页 ----

    private var dragDir = 0 // 1 下一页，-1 上一页
    private var dragTarget: Pos? = null
    private var dragX = 0f
    private var anim: ValueAnimator? = null

    fun turn(dir: Int) {
        if (!placed) return
        finishAnim()
        val t = neighbor(dir) ?: run { callback?.onEdge(dir > 0); return }
        if (prefs.pageAnim == Prefs.ANIM_NONE) { settle(t, startOf(t), true); return }
        dragDir = dir; dragTarget = t; dragX = 0f
        animateTo(true)
    }

    /** 往回翻到还没下载好的一章时，先记成“章末”，下载好了落在最后一页 */
    private fun startOf(p: Pos) = pages!!.get(p.chapter).let { if (it.placeholder && p.chapter < cur.chapter) Int.MAX_VALUE else it.startOffset(p.page) }

    private fun animateTo(commit: Boolean) {
        val end = if (commit) -dragDir * width.toFloat() else 0f
        anim = ValueAnimator.ofFloat(dragX, end).apply {
            duration = (260 * abs(end - dragX) / width.coerceAtLeast(1)).toLong().coerceIn(60, 260)
            interpolator = DecelerateInterpolator()
            addUpdateListener { dragX = it.animatedValue as Float; postInvalidateOnAnimation() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    anim = null
                    val t = dragTarget
                    dragTarget = null; dragDir = 0; dragX = 0f
                    if (commit && t != null) settle(t, startOf(t), true) else invalidate()
                }
            })
            start()
        }
    }

    private fun finishAnim() { anim?.end() }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var dragging = false
    private var longPressed = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            when {
                e.x < width * 0.3f -> turn(-1)
                e.x > width * 0.7f -> turn(1)
                e.y < height * 0.2f -> turn(-1)
                e.y > height * 0.8f -> turn(1)
                else -> callback?.onCenterTap()
            }
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (dragging) return
            val p = current()?.takeIf { !it.placeholder } ?: return
            longPressed = true
            val y = (e.y - top).toInt() + p.top(cur.page)
            val line = p.layout.getLineForVertical(y).coerceIn(p.firstLine(cur.page), p.lastLine(cur.page))
            callback?.onLongPress(cur.chapter, p.layout.getOffsetForHorizontal(line, e.x - left))
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean { flingX = vx; return true }
    })
    private var flingX = 0f

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!placed) return true
        flingX = 0f
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { finishAnim(); downX = e.x; dragging = false; longPressed = false }
            MotionEvent.ACTION_MOVE -> if (!longPressed) {
                val dx = e.x - downX
                if (!dragging && abs(dx) > slop) {
                    dragging = true
                    downX = e.x
                    dragDir = if (dx < 0) 1 else -1
                    dragTarget = neighbor(dragDir)
                    if (dragTarget == null) callback?.onEdge(dragDir > 0)
                } else if (dragging && dragTarget != null) {
                    dragX = if (dragDir > 0) dx.coerceIn(-width.toFloat(), 0f) else dx.coerceIn(0f, width.toFloat())
                    if (prefs.pageAnim != Prefs.ANIM_NONE) invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                val t = dragTarget
                if (t != null) {
                    // 往回甩表示放弃翻页
                    val back = flingX * dragDir > 300 * dp
                    val commit = e.actionMasked == MotionEvent.ACTION_UP && !back && (abs(dragX) > width / 5f || -flingX * dragDir > 200 * dp)
                    if (prefs.pageAnim == Prefs.ANIM_NONE) {
                        dragTarget = null; dragDir = 0; dragX = 0f
                        if (commit) settle(t, startOf(t), true)
                    } else animateTo(commit)
                } else dragDir = 0
            }
        }
        return true
    }

    // ---- 绘制 ----

    override fun onDraw(c: Canvas) {
        c.drawColor(theme.bg)
        if (!placed) return
        val t = dragTarget
        if (t == null || dragX == 0f || prefs.pageAnim == Prefs.ANIM_NONE) { drawPage(c, cur, 0f); return }
        val w = width.toFloat()
        if (prefs.pageAnim == Prefs.ANIM_SLIDE) {
            drawPage(c, cur, dragX)
            drawPage(c, t, dragX + dragDir * w)
        } else if (dragDir > 0) { // 覆盖：当前页向左移开，露出下一页
            drawPage(c, t, 0f)
            drawPage(c, cur, dragX)
            drawShadow(c, dragX + w)
        } else { // 上一页从左边盖回来
            drawPage(c, cur, 0f)
            drawPage(c, t, dragX - w)
            drawShadow(c, dragX)
        }
    }

    private fun drawShadow(c: Canvas, x: Float) {
        shadow.shader = LinearGradient(x, 0f, x + 14 * dp, 0f, 0x40000000, 0, Shader.TileMode.CLAMP)
        c.drawRect(x, 0f, x + 14 * dp, height.toFloat(), shadow)
    }

    private fun drawPage(c: Canvas, pos: Pos, dx: Float) {
        val p = pages!!.get(pos.chapter)
        val book = pages!!.book
        c.save()
        c.translate(dx, 0f)
        c.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        c.drawColor(theme.bg)

        // 页眉章名；页脚进度、时间、电量
        textPaint.color = theme.dim
        textPaint.textSize = 12 * dp
        val title = if (pos.page == 0 && p.content.titleLength > 0) book.meta.title else book.chapters[pos.chapter].title
        c.drawText(TextUtils.ellipsize(title, textPaint, (width - left * 2 - headerReserve).coerceAtLeast(0f), TextUtils.TruncateAt.END).toString(), left, insetTop + 24 * dp, textPaint)
        val fy = height - insetBottom - 14 * dp
        val fraction = p.endOffset(pos.page) / p.content.text.length.coerceAtLeast(1).toFloat()
        c.drawText("${pos.page + 1}/${p.pageCount}  ·  %.1f%%".format(book.percent(pos.chapter, fraction) * 100), left, fy, textPaint)
        val time = DateFormat.getTimeFormat(context).format(Date())
        val right = width - left
        val batteryW = 20 * dp
        c.drawText(time, right - batteryW - 6 * dp - textPaint.measureText(time), fy, textPaint)
        drawBattery(c, right - batteryW, fy)

        c.translate(left, top - p.top(pos.page))
        val first = p.firstLine(pos.page)
        val last = p.lastLine(pos.page)
        val l = p.layout
        val fm = l.paint.fontMetrics
        if (pos.chapter == speakChapter && speakEnd > speakStart && !p.placeholder) {
            fill.color = theme.highlight
            for (line in first..last) {
                val a = maxOf(speakStart, l.getLineStart(line))
                val b = minOf(speakEnd, l.getLineEnd(line))
                if (a >= b) continue
                val x1 = l.getPrimaryHorizontal(a)
                val x2 = if (b >= l.getLineEnd(line)) l.getLineRight(line) else l.getPrimaryHorizontal(b)
                val k = if (l.getLineEnd(line) <= p.content.titleLength + 1 && p.content.titleLength > 0) 1.35f else 1f
                val y = l.getLineBaseline(line).toFloat()
                rect.set(x1 - 2 * dp, y + fm.ascent * k, x2 + 2 * dp, y + fm.descent * k)
                c.drawRoundRect(rect, 4 * dp, 4 * dp, fill)
            }
        }
        l.paint.color = theme.fg
        c.clipRect(-left, l.getLineTop(first).toFloat(), width - left, l.getLineBottom(last).toFloat())
        l.draw(c)
        c.restore()
    }

    private var battery = 1f

    private fun drawBattery(c: Canvas, x: Float, baseline: Float) {
        fill.color = theme.dim
        fill.style = Paint.Style.STROKE
        fill.strokeWidth = dp
        rect.set(x, baseline - 9 * dp, x + 18 * dp, baseline)
        c.drawRoundRect(rect, 2 * dp, 2 * dp, fill)
        fill.style = Paint.Style.FILL
        c.drawRect(x + 2 * dp, baseline - 7 * dp, x + 2 * dp + 14 * dp * battery, baseline - 2 * dp, fill)
        c.drawRect(x + 18.5f * dp, baseline - 6 * dp, x + 20 * dp, baseline - 3 * dp, fill)
    }

    private val ticker = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            if (i.action == Intent.ACTION_BATTERY_CHANGED) {
                battery = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1).toFloat()
            }
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.registerReceiver(ticker, IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply { addAction(Intent.ACTION_TIME_TICK) })
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        context.unregisterReceiver(ticker)
        pages?.close()
    }

    companion object {
        private const val HEADER = 46
        private const val FOOTER = 34
    }
}
