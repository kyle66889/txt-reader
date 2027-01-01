package app.tingshu.reader.core

/** 繁体转简体。逐字对照，字数不变，所以转换前后的阅读位置是同一个 */
class Simplified(table: String) {
    private val chars = CharArray(65536) { it.toChar() }
    private val phrases = HashMap<Char, ArrayList<Pair<String, String>>>()

    init {
        val lines = table.split('\n')
        for (i in 0 until lines[0].length - 1 step 2) chars[lines[0][i].code] = lines[0][i + 1]
        for (l in lines.drop(1)) if (l.length > 2) phrases.getOrPut(l[0]) { ArrayList() }.add(l.substring(0, l.length / 2) to l.substring(l.length / 2))
        phrases.values.forEach { l -> l.sortByDescending { it.first.length } }
    }

    fun convert(s: String): String {
        val out = CharArray(s.length)
        var i = 0
        while (i < s.length) {
            val p = phrases[s[i]]?.firstOrNull { s.startsWith(it.first, i) }
            if (p != null) { p.second.forEachIndexed { k, c -> out[i + k] = c }; i += p.second.length } else { out[i] = chars[s[i].code]; i++ }
        }
        return String(out)
    }
}
