package app.tingshu.reader.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/** 只改快慢，不改音调：切成小段，挑波形最接得上的位置重新拼起来（WSOLA） */
object Stretch {
    /** [speed] 大于 1 变快，[rate] 是采样率 */
    fun apply(x: FloatArray, speed: Float, rate: Int): FloatArray {
        val frame = rate * 3 / 200 * 2 // 30 毫秒
        val reach = rate / 100
        if (speed in 0.99f..1.01f || x.size < (frame + reach) * 2) return x
        val hop = frame / 2
        val out = FloatArray((x.size / speed).toInt())
        val fade = FloatArray(hop) { (0.5 - 0.5 * cos(PI * it / hop)).toFloat() }
        x.copyInto(out, 0, 0, minOf(hop, out.size))
        var from = 0
        var k = 1
        while (k * hop < out.size) {
            val want = (k * hop * speed.toDouble()).toInt()
            val last = from + hop // 前一段接下来本来的波形
            var best = minOf(want, x.size - 1)
            var score = Float.NEGATIVE_INFINITY
            for (p in maxOf(0, want - reach)..minOf(x.size - hop, want + reach)) {
                var dot = 0f
                var power = 1e-6f
                for (i in 0 until minOf(hop, x.size - last)) { dot += x[p + i] * x[last + i]; power += x[p + i] * x[p + i] }
                val s = dot / sqrt(power)
                if (s > score) { score = s; best = p }
            }
            for (i in 0 until minOf(hop, out.size - k * hop)) {
                val a = if (last + i < x.size) x[last + i] else 0f
                val b = if (best + i < x.size) x[best + i] else 0f
                out[k * hop + i] = a * (1 - fade[i]) + b * fade[i]
            }
            from = best
            k++
        }
        return out
    }
}
