package app.tingshu.reader

import app.tingshu.reader.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset

class CoreTest {
    private val zh = "第一章 风起\r\n　　他说：“你来了。”我看着他，没有说话。\r\n\r\n第二章 云涌\r\n　　天亮了，大家都在这里。\r\n"
    private val tw = "第一章 風起\n他說：「你來了。」我看著他，沒有說話，這個時候們都在。\n"

    @Test fun decodesAllEncodings() {
        val want = zh.replace("\r\n", "\n")
        for (cs in listOf("UTF-8", "GB18030", "UTF-16LE", "UTF-16BE")) assertEquals(cs, want, TextDecoder.decode(zh.toByteArray(Charset.forName(cs))))
        assertEquals(want, TextDecoder.decode("\uFEFF$zh".toByteArray(Charsets.UTF_8)))
        assertEquals(want, TextDecoder.decode("\uFEFF$zh".toByteArray(Charsets.UTF_16LE)))
        assertEquals(tw, TextDecoder.decode(tw.toByteArray(Charset.forName("Big5"))))
        assertEquals("a\nb\nc", TextDecoder.decode("a\rb\r\nc".toByteArray()))
        assertEquals("", TextDecoder.decode(ByteArray(0)))
    }

    @Test fun utf8SurvivesDamageAndTruncation() {
        val b = zh.repeat(20).toByteArray()
        assertEquals(Charsets.UTF_8, TextDecoder.detect(b.copyOf(b.size - 3)))
        b[300] = 0xFF.toByte()
        assertEquals(Charsets.UTF_8, TextDecoder.detect(b))
    }

    @Test fun binaryRejected() {
        assertTrue(TextDecoder.looksBinary(byteArrayOf(0x50, 0x4B, 3, 4, 0, 0)))
        for (cs in listOf("UTF-8", "GB18030", "UTF-16LE", "UTF-16BE")) assertFalse(cs, TextDecoder.looksBinary(zh.toByteArray(Charset.forName(cs))))
    }

    @Test fun headings() {
        for (s in listOf("第一章", "第1章 开始", "第一百二十三章：大战", "第十二章我来了！", "正文 第三章 夜", "【第5章】雨", "第一卷 少年", "第二回 刘姥姥进大观园",
            "序章", "楔子", "番外一 往事", "尾声", "Chapter 12 The End", "斗破苍穹 第八章 药老", "第０３章 雪", "卷二 江湖", "第 7 章 路", "第三节"))
            assertTrue(s, ChapterParser.isStrongHeading(s))
        for (s in listOf("第二天他就走了", "第一回见到他的时候", "第一章的内容他已经看完了。", "他翻到第三章，继续读", "第三部分很难", "第一次", "序列号是多少", "第十章他没看，"))
            assertFalse(s, ChapterParser.isStrongHeading(s))
    }

    @Test fun parsesChaptersAndCoversWholeText() {
        val t = "书名：测试\n作者：某人\n\n第一卷 开端\n第一章 甲\n正文甲。\n第二章 乙\n正文乙。\n"
        val c = ChapterParser.parse(t)
        assertEquals(listOf("开头", "第一卷 开端", "第一章 甲", "第二章 乙"), c.map { it.title })
        assertEquals(0, c.first().start); assertEquals(t.length, c.last().end)
        c.zipWithNext().forEach { (a, b) -> assertEquals(a.end, b.start) }
    }

    @Test fun dropsLeadingContentsAndRepeatedTitles() {
        val t = "目录\n第一章 甲\n第二章 乙\n第三章 丙\n\n第一章 甲\n第一章 甲\n内容一。\n第二章 乙\n内容二。\n第三章 丙\n内容三。\n"
        assertEquals(listOf("开头", "第一章 甲", "第二章 乙", "第三章 丙"), ChapterParser.parse(t).map { it.title })
    }

    @Test fun numberedFallback() {
        val t = (1..6).joinToString("") { "$it、标题$it\n　　这里是正文，很长的一段话。\n" }
        assertEquals(6, ChapterParser.parse(t).size)
        val z = listOf("一", "二", "三", "四").joinToString("") { "$it\n　　这里是正文，很长的一段话。\n" }
        assertEquals(4, ChapterParser.parse(z).size)
        assertEquals(123, ChapterParser.toNumber("一百二十三")); assertEquals(10, ChapterParser.toNumber("十")); assertEquals(105, ChapterParser.toNumber("一百零五"))
    }

    @Test fun splitsTextWithoutChapters() {
        for (t in listOf("这是一段没有章节的文字。\n".repeat(3000), "这是没有换行的文字。".repeat(5000), "无标点".repeat(9000))) {
            val c = ChapterParser.parse(t)
            assertTrue(c.size > 1)
            assertEquals(t.length, c.sumOf { it.end - it.start })
            assertTrue(c.all { it.end - it.start in 1..13_000 })
        }
        assertEquals(0, ChapterParser.parse("  \n ").size)
    }

    @Test fun formatsParagraphs() {
        val c = ChapterText.format("  第一章  甲 \n\n\t你好。\n　　　再见。\n", true)
        assertEquals("第一章  甲\n　　你好。\n　　再见。", c.text)
        assertEquals("第一章  甲", c.text.substring(0, c.titleLength))
    }

    private fun sent(t: String) = SentenceSplitter.split(t).map { t.substring(it.start, it.end) }

    @Test fun sentences() {
        assertEquals(listOf("第一章 甲", "他说：“你来了。”", "我没说话……", "走吧！？"), sent("第一章 甲\n　　他说：“你来了。”我没说话……走吧！？\n***\n　　——"))
        assertEquals(listOf("\"走吧。\"", "\"好。\"", "他说。"), sent("\"走吧。\"\"好。\"他说。"))
        assertEquals(listOf("价格是3.5元。", "Hello world.", "Bye."), sent("价格是3.5元。Hello world. Bye."))
        val long = "很长的一句话，".repeat(100)
        assertEquals(long, sent(long).joinToString("")); assertTrue(sent(long).all { it.length <= 160 })
        val none = "字".repeat(1000)
        assertEquals(none, sent(none).joinToString(""))
        assertEquals(0, sent("").size)
    }

    @Test fun startSentenceForPage() {
        val c = ChapterText.format("一二三。四五六。七八九。", false) // 前面有两个全角空格
        assertEquals(0, c.sentenceFrom(0)); assertEquals(1, c.sentenceFrom(4)); assertEquals(0, c.sentenceAt(4)); assertEquals(2, c.sentenceFrom(999))
        assertEquals(0, c.sentenceFrom(3, 5))
    }

    @Test fun bigBookIsFast() {
        val sb = StringBuilder()
        for (i in 1..3000) { sb.append("第${i}章 标题$i\n"); repeat(40) { sb.append("　　这是用来测试速度的正文，他说：“你来了。”然后就没有再说话了，天慢慢黑了下来。\n") } }
        val bytes = sb.toString().toByteArray(Charset.forName("GB18030"))
        val t0 = System.nanoTime()
        val c = ChapterParser.parse(TextDecoder.decode(bytes))
        println("${bytes.size / 1_000_000} MB parsed in ${(System.nanoTime() - t0) / 1_000_000} ms")
        assertEquals(3000, c.size)
    }

    @Test fun logNames() {
        for (n in listOf("2026-12-31.txt", "20261231.txt", "20261231_120000.txt", "2026_1_5 app.TXT", "[2026.12.31]运行.txt", "2026年3月5日.txt", "20260102150405.txt", "1767139200.txt", "1767139200123.txt",
            "app_log.txt", "log.txt", "logcat-main.txt", "Crash_01.txt", "error.log.txt"))
            assertTrue(n, LogFilter.isLogName(n))
        for (n in listOf("1984.txt", "2001太空漫游.txt", "2012.txt", "2666.txt", "三体.txt", "1Q84.txt", "Prologue.txt", "blog文集.txt", "Kellogg.txt", "2010年代的爱情.txt", "20岁的我.txt", "19世纪史.txt", "2020高考满分作文.txt", "logic.txt", "12345678901.txt"))
            assertFalse(n, LogFilter.isLogName(n))
        for (n in listOf("log", "Logs", "xx_log", ".thumbnails", "cache")) assertTrue(n, LogFilter.isLogFolder(n))
        for (n in listOf("小说", "Download", "Books", "blog", "catalog")) assertFalse(n, LogFilter.isLogFolder(n))
    }

    @Test fun logContent() {
        assertTrue(LogFilter.isLogContent((1..9).joinToString("\n") { "2026-12-31 10:00:0$it.123 INFO start" }))
        assertTrue(LogFilter.isLogContent((1..9).joinToString("\n") { "12-31 17:00:0$it.416 2411 I tag: hi" }))
        assertTrue(LogFilter.isLogContent((1..9).joinToString("\n") { "[10:00:0$it] hi" }))
        assertTrue(LogFilter.isLogContent((1..9).joinToString("\n") { "2026/12/31 10:00:0$it err\n" + if (it % 3 == 0) "  at a.b.C\n" else "" }))
        // 日记体小说：日期后面跟着大段正文
        assertFalse(LogFilter.isLogContent((1..9).joinToString("\n") { "2026年1月${it}日 晴\n今天出门走了很久。\n回来以后写信。" }))
        assertFalse(LogFilter.isLogContent((1..9).joinToString("\n") { "2026-01-0$it\n今天出门走了很久。\n回来以后写信。" }))
        assertFalse(LogFilter.isLogContent("第一章\n1、他说\n2、她说\n")); assertFalse(LogFilter.isLogContent(""))
    }
}
