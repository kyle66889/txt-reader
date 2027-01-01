package app.tingshu.reader

import app.tingshu.reader.voice.Stretch
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class StretchTest {
    private val x = FloatArray(48_000) { (0.5 * sin(2 * PI * 200 * it / 24_000)).toFloat() }

    @Test fun changesLengthButNotPitch() {
        for (v in listOf(0.5f, 0.8f, 1.2f, 1.6f, 2f, 3f)) {
            val y = Stretch.apply(x, v, 24_000)
            assertEquals(x.size / v, y.size.toFloat(), 1f)
            val cut = y.copyOfRange(1000, y.size - 1000)
            val hz = (1 until cut.size).count { cut[it - 1] < 0 && cut[it] >= 0 } / (cut.size / 24_000.0)
            assertEquals("speed $v", 200.0, hz, 4.0)
            assertEquals("speed $v", 0.5f / sqrt(2f), sqrt(cut.map { it * it }.average()).toFloat(), 0.03f)
            assertTrue("接缝处没有爆音", (1 until cut.size).maxOf { abs(cut[it] - cut[it - 1]) } < 0.06f)
        }
    }

    @Test fun leavesShortOrNormalSpeedAlone() {
        assertSame(x, Stretch.apply(x, 1f, 24_000)); val s = FloatArray(500); assertSame(s, Stretch.apply(s, 2f, 24_000)); assertEquals(0, Stretch.apply(FloatArray(0), 2f, 24_000).size)
    }
}
