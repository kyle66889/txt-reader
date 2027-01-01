package app.tingshu.reader

import app.tingshu.reader.voice.KokoroSpeakers
import app.tingshu.reader.voice.KokoroText
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class KokoroTextTest {
    private val lexicon = File.createTempFile("lex", ".txt").apply { deleteOnExit(); writeText("a A\nhello h ə\ndon't d\nphone f\nwi w\nfi f\napp æ\nvip v\n") }
    private val k = KokoroText(lexicon)
    private fun r(s: String) = k.rewrite(s).replace(Regex(" +"), " ").trim()

    @Test fun spellsWhatTheModelWouldSkip() {
        assertEquals("公司的 c e o ，是 v i p 客户", r("公司的CEO，是VIP客户"))
        assertEquals("连上 wi fi ，拿出 i phone 。", r("连上WiFi，拿出iPhone。"))
        assertEquals("hello ， hello ， don't", r("HELLO，hello，Don't"))
        assertEquals("x y z q 号", r("xyzq号"))
    }

    @Test fun readsPercentAndDash() {
        assertEquals("涨了百分之12.5，零下5摄氏度", r("涨了12.5%，零下5℃"))
        assertEquals("他走了，再也没有", r("他走了——再也没有"))
        assertEquals("没有要改的字。", k.rewrite("没有要改的字。"))
    }

    @Test fun splitsLongSentencesAtPauses() {
        assertEquals(listOf("短句，不用分。"), KokoroText.pieces("短句，不用分。"))
        val s = "那天傍晚他独自走在回家的路上，想起许多年前的旧事，想起母亲在灯下缝补衣裳，想起父亲沉默的背影，想起那条长长的巷子。"
        val p = KokoroText.pieces(s)
        assertEquals(s, p.joinToString("")); assertEquals(2, p.size); assertTrue(p.all { it.length >= 12 } && p[0].endsWith("，"))
    }

    /** 一段太长时合成库占的内存会涨到 2 GB，被系统结束后就没声音了 */
    @Test fun nothingLongerThanTheMemoryAllows() {
        val run = "他们沿着河边的小路一直走了很久很久谁也没有开口说话".repeat(12)
        for (s in listOf(run + "。", "他说，" + run + "——再也没有回来……", "I walked along the river for a very long time and ".repeat(8), "12345678901234567890".repeat(9), "😀".repeat(90), "a".repeat(200), "，".repeat(100)))
            for (least in listOf(24, KokoroText.MOST)) {
                val p = KokoroText.pieces(s, least)
                assertEquals(s, p.joinToString("")); assertTrue(p.all { it.isNotEmpty() && it.length <= KokoroText.MOST + 12 })
                assertTrue("不能拆开一个字", p.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
            }
        assertTrue("不拆开单词", KokoroText.pieces("I walked along the river for a very long time and ".repeat(4)).dropLast(1).all { it.endsWith(" ") })
        assertEquals("短句不分", 1, KokoroText.pieces("他走了，再也没有回来，谁也不知道他去了哪里。", KokoroText.MOST).size)
    }

    @Test fun missingLexiconStillReads() { assertEquals("他说 o k", KokoroText(File("/nope")).rewrite("他说OK").replace(Regex(" +"), " ").trim()) }

    @Test fun speakersAreDistinct() {
        val all = KokoroSpeakers.ALL
        assertEquals(all.size, all.map { it.sid }.toSet().size); assertEquals(all.size, all.map { it.name }.toSet().size)
        assertTrue(all.all { it.sid in 3..102 && it.male == (it.sid >= 58) && it.gain in 0.5f..4f })
        assertTrue(all.any { it.male } && all.any { !it.male })
    }
}
