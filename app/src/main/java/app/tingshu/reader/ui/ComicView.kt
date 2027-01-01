package app.tingshu.reader.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import app.tingshu.reader.web.HttpException
import app.tingshu.reader.web.RuleException
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

/** 看漫画：上下连着滚动，或一页一页翻。长条图分块解码，只留屏幕附近的，不会把内存占满 */
class ComicView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    enum class Mode(val label: String) { SCROLL("上下滚动"), LEFT("左右翻页"), RIGHT("从右往左") }

    class Page(val chapter: Int, val index: Int, val count: Int, val title: String, @Volatile var url: String) {
        internal var state = IDLE
        internal var file: File? = null
        internal var w = 0
        internal var h = 0
        internal var tiles: Array<Bitmap?> = emptyArray()
        internal val asked: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        internal var error = ""
        val ready get() = state == READY
    }

    interface Host {
        /** 取图片文件，在后台线程调用 */
        fun picture(p: Page): File
        fun onMoved()
        /** 快看到头了，把下一章（1）或上一章（-1）接上 */
        fun onEdge(direction: Int)
        fun onMenu()
        /** 已经到全书的开头或结尾 */
        fun onLimit(direction: Int)
    }

    var host: Host? = null
    var mode = Mode.SCROLL
        set(v) { if (field != v) { field = v; zoom = 1f; panX = 0f; panY = 0f; slide = 0f; if (v != Mode.SCROLL) top = 0f; home(); refresh() } }
    /** 全书最后一章已经接上时，末尾显示的字 */
    var footer: String? = null
        set(v) { field = v; invalidate() }

    private val dp = resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newFixedThreadPool(3)
    private val decoder = Executors.newSingleThreadExecutor()
    private val pages = ArrayList<Page>()
    /** 屏幕最上面的是哪一页，和它的顶边在哪里（没放大时的像素）；翻页时就是当前页 */
    private var anchor = 0
    private var top = 0f
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    /** 翻页时横向拖了多少 */
    private var slide = 0f
    /** 图片还没到，到了以后要停在它的这个位置 */
    private var pending: Float? = null
    private var generation = 0

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8A8A8A.toInt(); textAlign = Paint.Align.CENTER; textSize = 15 * dp }
    private val block = Paint().apply { color = 0xFF1C1C1E.toInt() }
    private val scroller = OverScroller(context)
    private var flingY = 0
    private var animator: ValueAnimator? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    // ---- 内容 ----

    fun reset(list: List<Page>, index: Int, fraction: Float) {
        stop(); generation++
        pages.clear(); pages.addAll(list)
        anchor = index.coerceIn(0, maxOf(0, pages.size - 1)); top = 0f; zoom = 1f; panX = 0f; panY = 0f; slide = 0f; footer = null
        pending = fraction.takeIf { it > 0f && mode == Mode.SCROLL }
        home(); refresh()
    }

    fun append(list: List<Page>) { pages.addAll(list); refresh() }

    fun prepend(list: List<Page>) { pages.addAll(0, list); anchor += list.size; refresh() }

    val first get() = pages.firstOrNull()?.chapter
    val last get() = pages.lastOrNull()?.chapter

    /** 正在看的那一页：占住屏幕中间的 */
    val current: Page? get() {
        if (mode != Mode.SCROLL) return pages.getOrNull(anchor)
        var y = top; var i = anchor
        while (i < pages.size - 1 && y + extent(i) < height / zoom / 2) { y += extent(i); i++ }
        return pages.getOrNull(i)
    }
    /** 用来存进度：最上面的那一页和看到它的多少 */
    val place: Pair<Page, Float>? get() = pages.getOrNull(anchor)?.let { it to (if (mode != Mode.SCROLL) 0f else pending ?: (-top / extent(anchor)).coerceIn(0f, 1f)) }

    fun go(chapter: Int, index: Int) {
        val i = pages.indexOfFirst { it.chapter == chapter && it.index == index }
        if (i < 0) return
        stop(); anchor = i; top = 0f; pending = null; zoom = 1f; panX = 0f; panY = 0f; slide = 0f; home(); refresh()
    }

    /** 翻页时遇到长条图：整张放进屏幕会细得看不清，改成占满宽度，从顶上看起 */
    private fun home() {
        if (mode == Mode.SCROLL || pages.getOrNull(anchor)?.ready != true) return
        zoom = homeZoom(anchor)
        if (zoom > 1f) { panX = 0f; panY = -fit(anchor).second * zoom; limit() }
    }
    private fun homeZoom(i: Int): Float { val w = fit(i).first; return if (w <= 0f || w > width * 0.45f) 1f else width / w }
    /** 放大以后左右也放不下；这时左右拖是看旁边，不是翻页 */
    private val wide get() = zoom > 1f && pages.isNotEmpty() && fit(anchor).first * zoom > width + 1

    private fun band(i: Int) = if (pages[i].index == 0 && mode == Mode.SCROLL) 64 * dp else 0f
    private fun picture(i: Int) = pages[i].let { p -> if (p.ready) width * p.h / p.w.toFloat() else width * 1.35f }
    private fun extent(i: Int) = band(i) + picture(i)
    private val tail get() = if (footer != null) 120 * dp else 0f

    private fun refresh() { if (width > 0 && pages.isNotEmpty()) { clamp(); update() }; invalidate() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { if (ow > 0 && mode == Mode.SCROLL) top *= w / ow.toFloat(); pages.forEach { drop(it) }; zoom = 1f; panX = 0f; panY = 0f; home(); refresh() }

    // ---- 取图 ----

    /** 看看屏幕附近缺什么 */
    private fun update() {
        val (from, to) = visible()
        keys = (from - 2..to + AHEAD + 2).mapNotNull { pages.getOrNull(it)?.key }.toHashSet()
        for (i in listOf(from..to, to + 1..to + AHEAD, from - 1..from - 1).flatten()) pages.getOrNull(i)?.let { load(it) }
        for ((i, p) in pages.withIndex()) if (i < from - 1 || i > to + 1) drop(p)
        tiles()
        if (to >= pages.size - 3) host?.onEdge(1)
        host?.onMoved()
    }

    private fun visible(): Pair<Int, Int> {
        if (mode != Mode.SCROLL) return anchor to anchor
        var y = top; var i = anchor
        while (i < pages.size - 1 && y + extent(i) < height / zoom) { y += extent(i); i++ }
        return anchor to i
    }

    private fun drop(p: Page) { if (p.tiles.any { it != null }) p.tiles = arrayOfNulls(p.tiles.size); p.asked.clear() }

    private fun load(p: Page) {
        if (p.state != IDLE) return
        p.state = LOADING; p.error = ""
        val g = generation
        net.execute {
            // 已经翻到很远的地方，就不用再取了
            if (g != generation || p.key !in keys) { main.post { if (p.state == LOADING) p.state = IDLE }; return@execute }
            val got = runCatching { host!!.picture(p).also { f -> size(f).let { (w, h) -> p.w = w; p.h = h } } }
            main.post {
                if (g != generation) { p.state = IDLE; return@post }
                val i = pages.indexOf(p)
                val before = if (i >= 0) extent(i) else 0f
                got.onSuccess { f -> p.file = f; p.tiles = arrayOfNulls((p.h + TILE * p.sample() - 1) / (TILE * p.sample())); p.state = READY }
                    .onFailure { e -> p.state = FAILED; p.error = (e as? RuleException)?.message ?: (e as? HttpException)?.message ?: "网络不通" }
                if (i == anchor && p.ready) pending?.let { top = -it * extent(i); pending = null } ?: run { if (top < 0) top += before - extent(i) } // 往回翻时，已经露出来的部分不动
                if (i == anchor && mode != Mode.SCROLL) home()
                refresh()
            }
        }
    }
    /** 屏幕附近的页 */
    @Volatile private var keys: Set<Long> = emptySet()
    private val Page.key get() = chapter * 100_000L + index

    private fun size(f: File): Pair<Int, Int> = BitmapFactory.Options().apply { inJustDecodeBounds = true }.let { o -> BitmapFactory.decodeFile(f.path, o); if (o.outWidth <= 0) { f.delete(); throw RuleException("图片打不开") }; o.outWidth to o.outHeight }

    private fun Page.sample(): Int { var s = 1; while (w / (s * 2) >= maxOf(1, width)) s *= 2; return s }

    private fun tiles() {
        val (from, to) = visible()
        if (mode != Mode.SCROLL) {
            for (i in from - 1..to + 1) pages.getOrNull(i)?.takeIf { it.ready }?.let { p ->
                val z = if (i == anchor) zoom else homeZoom(i)
                val h = fit(i).second * z
                near(p, if (i == anchor) (height - h) / 2 - panY else if (z > 1f) 0f else (height - h) / 2, TILE * p.sample() * h / p.h, height.toFloat())
            }
            return
        }
        val h = height / zoom
        var y = top - (if (from > 0) extent(from - 1) else 0f)
        for (i in maxOf(0, from - 1)..minOf(pages.size - 1, to + 1)) {
            val p = pages[i]
            if (p.ready) near(p, y + band(i), TILE * p.sample() * width / p.w.toFloat(), h)
            y += extent(i)
        }
    }

    /** 解码屏幕上下各一屏以内的块，放掉更远的。[start] 是图片顶边，[size] 是一块的高，[h] 是屏幕高 */
    private fun near(p: Page, start: Float, size: Float, h: Float) {
        for (k in p.tiles.indices) {
            val a = start + k * size
            if (a + size > -h && a < h * 2) decode(p, k) else if (a + size < -h * 1.5f || a > h * 2.5f) { p.tiles[k] = null; p.asked.remove(k) }
        }
    }

    private fun decode(p: Page, k: Int) {
        if (p.tiles[k] != null || !p.asked.add(k)) return
        val f = p.file ?: return
        val s = p.sample(); val g = generation
        decoder.execute {
            if (g != generation || k !in p.asked) return@execute
            val r = Rect(0, k * TILE * s, p.w, minOf(p.h, (k + 1) * TILE * s))
            val b = runCatching { region(f, r, s) }.recoverCatching { whole(f, r, s) }.getOrNull()
            main.post {
                if (b == null) { f.delete(); p.state = FAILED; p.error = "图片打不开"; refresh(); return@post }
                if (g == generation && k in p.asked && k < p.tiles.size) { p.tiles[k] = b; invalidate() }
            }
        }
    }

    private var open: Pair<String, BitmapRegionDecoder>? = null
    private fun region(f: File, r: Rect, s: Int): Bitmap {
        val d = open?.takeIf { it.first == f.path }?.second ?: run {
            open?.second?.recycle(); open = null
            @Suppress("DEPRECATION") (BitmapRegionDecoder.newInstance(f.path, false) ?: throw IllegalStateException()).also { open = f.path to it }
        }
        return d.decodeRegion(r, BitmapFactory.Options().apply { inSampleSize = s }) ?: throw IllegalStateException()
    }

    /** GIF 等格式不能只解一块 */
    private fun whole(f: File, r: Rect, s: Int): Bitmap {
        val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: throw IllegalStateException()
        val y = (r.top / s).coerceIn(0, b.height - 1)
        return Bitmap.createBitmap(b, 0, y, b.width, minOf(b.height - y, maxOf(1, r.height() / s)))
    }

    // ---- 画 ----

    override fun onDraw(c: Canvas) {
        if (pages.isEmpty() || width == 0) return
        if (mode != Mode.SCROLL) { drawPages(c); return }
        c.save()
        c.scale(zoom, zoom); c.translate(-panX, 0f)
        val h = height / zoom
        var y = top
        var i = anchor
        while (i < pages.size && y < h) {
            val band = band(i)
            if (band > 0) c.drawText(TextUtils.ellipsize(pages[i].title, text, width - 40 * dp, TextUtils.TruncateAt.END).toString(), width / 2f, y + band / 2 + 5 * dp, text)
            draw(c, i, 0f, y + band, width.toFloat(), picture(i))
            y += extent(i); i++
        }
        if (i == pages.size && y < h) footer?.let { c.drawText(it, width / 2f, y + tail / 2, text) }
        c.restore()
    }

    private fun drawPages(c: Canvas) {
        val side = if (mode == Mode.LEFT) 1 else -1
        for (d in -1..1) {
            val i = anchor + d
            if (i !in pages.indices) continue
            val x = slide + d * side * width
            if (x >= width || x <= -width) continue
            c.save()
            c.clipRect(x, 0f, x + width, height.toFloat())
            c.translate(x, 0f)
            val (w, h) = fit(i)
            if (d == 0) { c.translate(-panX, -panY); c.scale(zoom, zoom, width / 2f, height / 2f) }
            val z = if (d == 0) 1f else homeZoom(i)
            draw(c, i, (width - w * z) / 2, if (z > 1f) 0f else (height - h) / 2, w * z, h * z)
            c.restore()
        }
    }

    private fun fit(i: Int): Pair<Float, Float> {
        val p = pages[i]
        if (!p.ready) return width.toFloat() to minOf(height.toFloat(), width * 1.35f)
        val k = minOf(width / p.w.toFloat(), height / p.h.toFloat())
        return p.w * k to p.h * k
    }

    private val box = RectF()
    private fun draw(c: Canvas, i: Int, x: Float, y: Float, w: Float, h: Float) {
        val p = pages[i]
        box.set(x, y, x + w, y + h)
        if (!p.ready) {
            c.drawRect(x, y, x + w, y + h - dp, block)
            val line = y + h / 2
            c.drawText(if (p.state == FAILED) "${p.error}，点这里重试" else "${p.index + 1}", x + w / 2, line, text)
            return
        }
        val size = TILE * p.sample() * h / p.h
        for ((k, b) in p.tiles.withIndex()) {
            // 对齐到整像素，不然两块之间会有一条细缝
            val a = Math.round((y + k * size) * zoom) / zoom; val e = Math.round(minOf(y + h, y + (k + 1) * size) * zoom) / zoom
            if (b == null) { c.drawRect(x, a, x + w, e, block); continue }
            box.set(x, a, x + w, e)
            c.drawBitmap(b, null, box, paint)
        }
    }

    // ---- 动 ----

    /** [dy] 是没放大时的像素，向下看为正。返回有没有动 */
    private fun scroll(dy: Float): Boolean {
        pending = null
        val a = anchor; val t = top
        top -= dy
        clamp()
        if (dy < 0 && anchor == 0) host?.onEdge(-1)
        update(); invalidate()
        return a != anchor || t != top
    }

    /** 保持在内容范围内 */
    private fun clamp() {
        if (mode != Mode.SCROLL) { top = 0f; return }
        fun settle() {
            while (anchor < pages.size - 1 && top + extent(anchor) <= 0) { top += extent(anchor); anchor++ }
            while (top > 0 && anchor > 0) { anchor--; top -= extent(anchor) }
            if (anchor == 0 && top > 0) top = 0f
        }
        settle()
        val h = height / zoom
        var end = top; var i = anchor
        while (i < pages.size && end < h) { end += extent(i); i++ }
        if (i < pages.size) return
        end += tail
        if (end >= h) return
        top += h - end
        settle()
    }

    private fun stop() { scroller.forceFinished(true); animator?.cancel(); animator = null }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val y = scroller.currY
        if (mode != Mode.SCROLL) { panY = y.toFloat(); limit(); invalidate(); postInvalidateOnAnimation(); return }
        val moved = scroll((y - flingY).toFloat())
        flingY = y
        if (!moved && y != 0) scroller.forceFinished(true) else postInvalidateOnAnimation()
    }

    /** 翻一页（上下滚动时是大半屏）。[now] 时长条图没看完也翻 */
    fun turn(d: Int, now: Boolean = false) {
        if (pages.isEmpty()) return
        stop()
        if (mode == Mode.SCROLL) { flingY = 0; scroller.startScroll(0, 0, 0, (d * height * 0.8f / zoom).toInt(), 260); postInvalidateOnAnimation(); return }
        // 长条图先往下看，到头了再翻页
        if (!now && zoom > 1f && !wide) {
            val at = panY
            panY += d * height * 0.8f; limit()
            val end = panY; panY = at
            if (abs(end - at) > 2 * dp) { scroller.startScroll(0, at.toInt(), 0, (end - at).toInt(), 260); postInvalidateOnAnimation(); return }
        }
        val to = anchor + d
        if (to !in pages.indices) { settle(0f) {}; host?.onEdge(d); host?.onLimit(d); return }
        settle(-d * (if (mode == Mode.LEFT) 1 else -1) * width.toFloat()) { anchor = to.coerceIn(pages.indices); slide = 0f; zoom = 1f; panX = 0f; panY = 0f; home(); if (anchor == 0) host?.onEdge(-1); update(); invalidate() }
    }

    private fun settle(to: Float, done: () -> Unit) {
        animator?.cancel()
        // 动画途中前面可能接上新的一章，所以记住页而不是序号
        val page = pages.getOrNull(anchor)
        animator = ValueAnimator.ofFloat(slide, to).apply {
            duration = 200
            addUpdateListener { slide = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var off = false
                override fun onAnimationCancel(a: android.animation.Animator) { off = true }
                override fun onAnimationEnd(a: android.animation.Animator) { if (!off && pages.getOrNull(anchor) === page) done() else slide = 0f }
            })
            start()
        }
    }

    private fun zoomTo(z: Float, fx: Float, fy: Float) {
        val n = z.coerceIn(1f, if (mode == Mode.SCROLL) 4f else maxOf(4f, 2 * width / (pages.getOrNull(anchor)?.let { fit(anchor).first } ?: return)))
        if (mode == Mode.SCROLL) {
            // 手指下面的内容保持不动
            panX = (panX + fx / zoom - fx / n).coerceIn(0f, width - width / n)
            top -= fy / zoom - fy / n
            zoom = n
            clamp(); update()
        } else {
            val cx = fx - width / 2f; val cy = fy - height / 2f
            panX = (panX + cx) * n / zoom - cx; panY = (panY + cy) * n / zoom - cy
            zoom = n; limit()
        }
        invalidate()
    }

    private fun limit() {
        val (w, h) = pages.getOrNull(anchor)?.let { fit(anchor) } ?: return
        val x = maxOf(0f, (w * zoom - width) / 2); val y = maxOf(0f, (h * zoom - height) / 2)
        panX = panX.coerceIn(-x, x); panY = panY.coerceIn(-y, y)
        tiles()
    }

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY); return true }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var sideways = false
        override fun onDown(e: MotionEvent): Boolean { if (mode == Mode.SCROLL || slide == 0f) stop(); sideways = false; return true }
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale.isInProgress || b.pointerCount > 1) return true
            if (mode == Mode.SCROLL) { if (zoom > 1f) panX = (panX + dx / zoom).coerceIn(0f, width - width / zoom); scroll(dy / zoom); return true }
            if (!wide && !sideways && a != null && abs(b.x - a.x) > slop && (zoom == 1f || abs(b.x - a.x) > abs(b.y - a.y))) sideways = true
            if (zoom > 1f && !sideways) { panX += dx; panY += dy; limit(); invalidate(); return true }
            if (sideways) { animator?.cancel(); slide = (slide - dx).coerceIn(-width.toFloat(), width.toFloat()); invalidate() }
            return true
        }
        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            if (mode == Mode.SCROLL) { flingY = 0; scroller.fling(0, 0, 0, (-vy / zoom).toInt(), 0, 0, -1_000_000, 1_000_000); postInvalidateOnAnimation(); return true }
            val side = if (mode == Mode.LEFT) 1 else -1
            if (zoom > 1f && abs(vy) > abs(vx)) {
                if (slide == 0f) { scroller.fling(0, panY.toInt(), 0, (-vy).toInt(), 0, 0, -1_000_000, 1_000_000); postInvalidateOnAnimation() }
                return true
            }
            if (wide) {
                val before = panX; panX += if (vx < 0) 1f else -1f; limit()
                if (before == panX && abs(vx) > abs(vy) * 1.5f && abs(vx) > 1500) turn(if (vx < 0) side else -side, true)
                return true
            }
            if (abs(vx) > abs(vy) && abs(vx) > 400) { flung = true; turn(if (vx < 0) side else -side, true) }
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { tap(e.x, e.y); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoomTo(if (zoom > 1.05f) 1f else maxOf(2.2f, if (mode == Mode.SCROLL) 0f else pages.getOrNull(anchor)?.let { width / fit(anchor).first } ?: 0f), e.x, e.y); return true }
    })
    private var flung = false

    private fun tap(x: Float, y: Float) {
        retry(x, y)?.let { it.state = IDLE; refresh(); return }
        if (mode == Mode.SCROLL) when { y < height * 0.25f -> turn(-1); y > height * 0.75f -> turn(1); else -> host?.onMenu() }
        else { val side = if (mode == Mode.LEFT) 1 else -1; when { x < width * 0.3f -> turn(-side); x > width * 0.7f -> turn(side); else -> host?.onMenu() } }
    }

    private fun retry(x: Float, y: Float): Page? {
        if (mode != Mode.SCROLL) return pages.getOrNull(anchor)?.takeIf { it.state == FAILED && x in width * 0.3f..width * 0.7f }
        var at = top; var i = anchor
        while (i < pages.size) { if (y / zoom < at + extent(i)) return pages[i].takeIf { it.state == FAILED }; at += extent(i); i++ }
        return null
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        scale.onTouchEvent(e)
        flung = false
        gestures.onTouchEvent(e)
        if ((e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) && mode != Mode.SCROLL && !flung && slide != 0f && animator?.isRunning != true) {
            val side = if (mode == Mode.LEFT) 1 else -1
            if (abs(slide) > width * 0.3f) turn(if (slide < 0) side else -side, true) else settle(0f) {}
        }
        return true
    }

    fun close() { generation++; stop(); net.shutdownNow(); decoder.execute { open?.second?.recycle(); open = null }; decoder.shutdown(); main.removeCallbacksAndMessages(null) }

    private companion object {
        const val IDLE = 0
        const val LOADING = 1
        const val READY = 2
        const val FAILED = 3
        /** 每块多少行像素，显卡放得下 */
        const val TILE = 1024
        /** 提前取后面几张 */
        const val AHEAD = 4
    }
}
