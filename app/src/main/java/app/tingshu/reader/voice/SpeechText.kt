package app.tingshu.reader.voice

/** 有的模型会跳过符号和英文，或把数字读成英文。合成之前先改写成它会读的字 */
object SpeechText {
    /** 有没有汉字或数字，也就是各个模型都应该读得出来的内容 */
    fun readable(s: String) = s.any { it in '一'..'鿿' || it.isDigit() }

    /** 百分号、℃、破折号 */
    fun marks(s: String) = DASH.replace(PERCENT.replace(s) { "百分之" + it.groupValues[1] }.replace("℃", "摄氏度"), "，")

    /** 缩写逐个字母读，用读音相近的字代替；小写的英文单词没法读，保持原样 */
    fun letters(s: String) = CAPS.replace(s) { m -> m.value.map { LETTERS[it - 'A'] }.joinToString("") }

    /** 阿拉伯数字读成中文 */
    fun numbers(s: String): String {
        var t = s.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("")
        t = YEAR.replace(t) { digits(it.value) }
        t = TIME.replace(t) { m -> val (h, min) = m.destructured; whole(h) + "点" + (if (min == "00") "整" else (if (min[0] == '0') "零" else "") + whole(min.trimStart('0')) + "分") }
        t = COUNT.replace(t, "两")
        return NUMBER.replace(t.replace(COMMA, "")) { m ->
            val (a, b) = m.destructured
            (if (b.isEmpty() && (a.length > 1 && a[0] == '0' || a.length >= 11)) digits(a) else whole(a)) + (if (b.isEmpty()) "" else "点" + digits(b))
        }
    }

    private fun digits(s: String) = s.map { DIGITS[it - '0'] }.joinToString("")

    private fun whole(s: String): String {
        val n = s.trimStart('0')
        if (n.isEmpty()) return "零"
        if (n.length > 16) return digits(n)
        val out = StringBuilder()
        var zero = false
        for ((i, c) in n.withIndex()) {
            val at = n.length - 1 - i
            if (c == '0') zero = out.isNotEmpty()
            else {
                if (zero) out.append('零')
                zero = false
                // 10 读“十”，不读“一十”
                if (!(c == '1' && at % 4 == 1 && out.isEmpty())) out.append(DIGITS[c - '0'])
                out.append(UNITS[at % 4])
            }
            // 每四位一节，整节都是零就不加单位
            if (at % 4 == 0 && at > 0 && n.substring((i - 3).coerceAtLeast(0), i + 1).any { it != '0' }) { out.append(GROUPS[at / 4]); zero = false }
        }
        return out.toString()
    }

    private const val DIGITS = "零一二三四五六七八九"
    private val UNITS = listOf("", "十", "百", "千")
    private val GROUPS = listOf("", "万", "亿", "万亿")
    private val LETTERS = "诶,比,西,迪,伊,艾弗,吉,艾尺,艾,杰,开,艾勒,艾姆,恩,欧,屁,丘,阿尔,艾丝,提,优,维,达不溜,艾克斯,歪,贼".split(",")

    private val PERCENT = Regex("([0-9０-９]+(?:[.．][0-9０-９]+)?)\\s*[%％]")
    private val DASH = Regex("[—―─]+|--+")
    private val CAPS = Regex("(?<![A-Za-z])[A-Z]{1,5}(?![A-Za-z])")
    private val YEAR = Regex("(?<!\\d)[12]\\d{3}(?=\\s*年)")
    private val TIME = Regex("(?<![\\d:：])([01]?\\d|2[0-3])[:：]([0-5]\\d)(?![\\d:：])")
    private val COUNT = Regex("(?<![\\d.])2(?=[个只位张条次天人名本件块座辆匹岁杯口句把颗])")
    private val COMMA = Regex("(?<=\\d),(?=\\d{3}(?!\\d))")
    private val NUMBER = Regex("(\\d+)(?:[.．](\\d+))?")
}
