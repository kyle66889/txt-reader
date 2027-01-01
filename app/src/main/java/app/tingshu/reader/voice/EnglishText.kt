package app.tingshu.reader.voice

/** 英文里模型容易读错的写法，合成之前换成它读得准的 */
object EnglishText {
    fun rewrite(s: String): String {
        var t = s.replace('’', '\'').replace('‘', '\'')
        t = HEADING.replace(t) { m -> roman(m.groupValues[2])?.let { m.groupValues[1] + it } ?: m.value }
        t = NUMBER.replace(t) { m -> roman(m.groupValues[1])?.let { "$it." } ?: m.value }
        t = TITLES.replace(t) { NAMES.getValue(it.groupValues[1]) }
        t = MONEY.replace(t) { m -> m.groupValues[2] + (if (m.groupValues[1] == "$") " dollar" else " pound") + if (m.groupValues[2] == "1") "" else "s" }
        return DASH.replace(t, ", ").replace("&", " and ")
    }

    /** 逗号后面有空格才是停顿，1,000 不能拆开 */
    fun pieces(s: String): List<String> {
        val out = ArrayList<String>()
        var from = 0
        for (i in 0 until s.length - 1) if (s[i] in ",;:" && s[i + 1] == ' ' && i - from >= PIECE && s.length - i >= PIECE / 2) { out.add(s.substring(from, i + 1)); from = i + 1 }
        out.add(s.substring(from))
        return out
    }

    internal fun roman(s: String): Int? {
        if (!ROMAN.matches(s)) return null
        val v = s.uppercase().map { when (it) { 'I' -> 1; 'V' -> 5; 'X' -> 10; 'L' -> 50; else -> 100 } }
        return v.indices.sumOf { if (it + 1 < v.size && v[it] < v[it + 1]) -v[it] else v[it] }.takeIf { it > 0 }
    }

    private const val PIECE = 60
    private val ROMAN = Regex("(?i)C{0,3}(?:XC|XL|L?X{0,3})(?:IX|IV|V?I{0,3})")
    private val HEADING = Regex("\\b((?i:chapter|book|part|volume|vol\\.|letter|act|scene|stave|canto) )([IVXLC]+)\\b")
    private val NUMBER = Regex("^([IVXLC]+)\\.(?=\\s|$)")
    private val NAMES = mapOf("Mr" to "Mister", "Mrs" to "Missus", "Dr" to "Doctor", "St" to "Saint", "Prof" to "Professor", "Capt" to "Captain", "Col" to "Colonel", "Gen" to "General", "Lieut" to "Lieutenant", "Messrs" to "Messieurs", "vs" to "versus")
    private val TITLES = Regex("\\b(${NAMES.keys.joinToString("|")})\\.(?= )")
    private val MONEY = Regex("([$£])\\s?(\\d[\\d,]*(?:\\.\\d+)?)")
    private val DASH = Regex("\\s*(?:—+|--+|–)\\s*")
}
