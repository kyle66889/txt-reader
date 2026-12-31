package app.tingshu.reader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View

/** TXT 没有封面，按书名生成一个 3:4 的。 */
class CoverView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF; style = Paint.Style.STROKE; strokeWidth = dp }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD) }
    private val r = RectF()

    var title = ""
        set(v) { field = v; invalidate() }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, width * 4 / 3)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val (a, b) = COLORS[(title.hashCode() and 0x7FFFFFFF) % COLORS.size]
        bg.shader = LinearGradient(0f, 0f, w, h, a, b, Shader.TileMode.CLAMP)
        r.set(0f, 0f, w, h)
        c.drawRoundRect(r, 5 * dp, 5 * dp, bg)
        val m = 6 * dp
        r.set(m, m, w - m, h - m)
        c.drawRect(r, line)
        text.textSize = w / 6.2f
        val tw = (w - m * 4).toInt().coerceAtLeast(1)
        val l = StaticLayout.Builder.obtain(title, 0, title.length, text, tw).setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(4).setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0f, 1.15f).build()
        c.save()
        c.translate(m * 2, h * 0.18f)
        l.draw(c)
        c.restore()
    }

    private companion object {
        fun p(a: Long, b: Long) = a.toInt() to b.toInt()
        val COLORS = listOf(p(0xFF3E5C76, 0xFF1D2D44), p(0xFF8C3B3B, 0xFF5A1F28), p(0xFF3F6B57, 0xFF1F3D33), p(0xFF8A6A3B, 0xFF55401F), p(0xFF5D4B7A, 0xFF33274B), p(0xFF3D6F7C, 0xFF1C3C47))
    }
}
