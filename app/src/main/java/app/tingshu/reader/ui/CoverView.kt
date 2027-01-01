package app.tingshu.reader.ui

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.LruCache
import android.view.View
import java.io.File
import java.util.concurrent.Executors

/** 封面，3:4。没有图片时按书名画一个 */
class CoverView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val photo = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD) }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private val m = Matrix()
    private var wanted = ""
    private var image: Bitmap? = null

    private var title = ""
    private var author = ""

    /** [key] 认出是哪张图片；[load] 在后台取，取不到返回 null */
    fun show(title: String, author: String, key: String?, load: () -> ByteArray?) {
        this.title = title; this.author = author
        wanted = key.orEmpty()
        image = key?.let { cache[it] }
        invalidate()
        if (key == null || image != null || key in missing) return
        pool.execute {
            if (wanted != key) return@execute // 已经滑过去了
            val b = cache[key] ?: runCatching { load()?.let(::decode) }.getOrNull()
            if (b == null) missing.add(key) else cache.put(key, b)
            main.post { if (wanted == key && b != null) { image = b; invalidate() } }
        }
    }

    fun show(title: String, author: String, file: File) = if (file.exists()) show(title, author, "${file.path}:${file.lastModified()}") { file.readBytes() } else show(title, author, null) { null }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, width * 4 / 3)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        r.set(0f, 0f, w, h)
        val round = 6 * dp
        image?.let { b ->
            // 铺满，多出来的裁掉
            val k = maxOf(w / b.width, h / b.height)
            m.setScale(k, k); m.postTranslate((w - b.width * k) / 2, (h - b.height * k) / 2)
            photo.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(m) }
            c.drawRoundRect(r, round, round, photo)
            spine(c, w, h, round)
            return
        }
        val (a, b) = COLORS[(title.hashCode() and 0x7FFFFFFF) % COLORS.size]
        bg.shader = LinearGradient(0f, 0f, w * 0.4f, h, a, b, Shader.TileMode.CLAMP)
        c.drawRoundRect(r, round, round, bg)
        text.color = INK; small.color = 0x99000000.toInt()
        text.textSize = w / 6.4f
        small.textSize = w / 11f
        val x = w * 0.14f
        val l = StaticLayout.Builder.obtain(title, 0, title.length, text, (w - x * 1.7f).toInt().coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(4).setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0f, 1.12f).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE).build()
        c.save(); c.translate(x, h * 0.13f); l.draw(c); c.restore()
        if (author.isNotEmpty() && w > 70 * dp) c.drawText(TextUtils.ellipsize(author, small, w - x * 1.7f, TextUtils.TruncateAt.END).toString(), x, h * 0.9f, small)
        spine(c, w, h, round)
    }

    /** 书脊的一道暗影，看起来像一本书 */
    private fun spine(c: Canvas, w: Float, h: Float, round: Float) {
        shade.shader = LinearGradient(0f, 0f, w * 0.09f, 0f, intArrayOf(0x38000000, 0x08000000, 0x26FFFFFF, 0), floatArrayOf(0f, 0.55f, 0.7f, 1f), Shader.TileMode.CLAMP)
        c.drawRoundRect(r, round, round, shade)
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val pool = Executors.newFixedThreadPool(4)
        private val cache = object : LruCache<String, Bitmap>(24 shl 20) { override fun sizeOf(k: String, v: Bitmap) = v.byteCount }
        private val missing: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

        internal fun decode(b: ByteArray): Bitmap? {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(b, 0, b.size, o)
            if (o.outWidth <= 0) return null
            var s = 1
            while (o.outWidth / (s * 2) >= 360) s *= 2
            return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
        }

        private val INK = 0xFF2B2722.toInt()
        private fun p(a: Long, b: Long) = a.toInt() to b.toInt()
        /** 浅色布面 */
        private val COLORS = listOf(p(0xFFE6D5B8, 0xFFCDB68F), p(0xFFC9D6CF, 0xFF9DB5A8), p(0xFFD3DAE3, 0xFFA5B4C6), p(0xFFE8CFC6, 0xFFCFA596), p(0xFFDDD3E2, 0xFFB7A6C2), p(0xFFD8DCC0, 0xFFB3BA8E), p(0xFFC7DDE0, 0xFF95B9BF))
    }
}
