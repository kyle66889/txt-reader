package app.tingshu.reader

import app.tingshu.reader.voice.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechTextTest {
    @Test fun readable() { assertEquals(listOf(true, true, false, false), listOf("嗯", "3", "★※→", "abc").map { SpeechText.readable(it) }) }

    @Test fun marks() {
        assertEquals("涨了百分之12.5，不错", SpeechText.marks("涨了12.5%——不错")); assertEquals("30摄氏度", SpeechText.marks("30℃"))
        assertEquals("well-known", SpeechText.marks("well-known"))
    }

    @Test fun letters() {
        assertEquals("他是西伊欧，说欧开", SpeechText.letters("他是CEO，说OK")); assertEquals("iPhone和hello", SpeechText.letters("iPhone和hello"))
    }

    @Test fun numbers() {
        for ((a, b) in listOf(
            "2024年3月5日" to "二零二四年三月五日", "花了128元" to "花了一百二十八元", "第1234章" to "第一千二百三十四章", "10个" to "十个", "15岁" to "十五岁", "110人" to "一百一十人",
            "2个人" to "两个人", "12个人" to "十二个人", "2月2日" to "二月二日", "0" to "零", "1005" to "一千零五", "10000" to "一万", "100010" to "十万零一十", "1200345" to "一百二十万零三百四十五",
            "100000000" to "一亿", "100000001" to "一亿零一", "20000000000000000" to "二" + "零".repeat(16), "3.14" to "三点一四", "0.5" to "零点五", "1,234,567元" to "一百二十三万四千五百六十七元",
            "007" to "零零七", "13800138000" to "一三八零零一三八零零零", "晚上10:30" to "晚上十点三十分", "8:05" to "八点零五分", "8:00" to "八点整", "比分3:2" to "比分三:二", "１２３" to "一百二十三", "没有数字" to "没有数字"
        )) assertEquals(a, b, SpeechText.numbers(a))
    }
}
