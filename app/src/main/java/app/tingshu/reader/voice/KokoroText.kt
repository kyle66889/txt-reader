package app.tingshu.reader.voice

import java.io.File

/**
 * Kokoro 遇到词典里没有的词会一声不响地跳过，所以先改写成它会读的样子：
 * CEO 逐个字母读，iPhone 拆成 i phone，12% 读作百分之十二，破折号当作停顿。
 */
class KokoroText(private val lexicon: File) {
    private val known = HashMap<String, Boolean>()

    fun rewrite(s: String): String {
        var t = PERCENT.replace(s) { "百分之" + it.groupValues[1] }.replace("℃", "摄氏度")
        t = DASH.replace(t, "，")
        val words = WORD.findAll(t).flatMap { parts(it.value) }.map { it.lowercase() }.toSet()
        if (words.isEmpty()) return t
        look(words)
        return WORD.replace(t) { m -> parts(m.value).joinToString(" ", " ", " ") { say(it) } }
    }

    private fun parts(w: String) = PART.findAll(w).map { it.value }.toList()

    private fun say(w: String): String {
        val low = w.lowercase()
        // VIP、NPC 这样的短缩写逐个字母读；HELLO 这样的大写单词照常读
        val initials = w.length in 2..3 && w.all { it.isUpperCase() }
        return if (!initials && known[low] == true) low else low.filter { it != '\'' }.toList().joinToString(" ")
    }

    /** 词典有几 MB，不整个留在内存里，遇到新词才翻一遍 */
    private fun look(words: Set<String>) {
        val left = words.filterTo(HashSet()) { it !in known }
        if (left.isEmpty()) return
        if (known.size > 5000) { known.clear(); left.addAll(words) }
        left.forEach { known[it] = false }
        runCatching {
            lexicon.bufferedReader().use { r ->
                while (left.isNotEmpty()) {
                    val line = r.readLine() ?: break
                    val end = line.indexOf(' ')
                    val word = if (end > 0) line.substring(0, end) else continue
                    if (left.remove(word)) known[word] = true
                }
            }
        }
    }

    companion object {
        private const val PIECE = 24
        private const val COMMAS = "，、；：,;"

        /** 在停顿处分开，每段不少于 [PIECE] 个字；分得太碎语调会断 */
        fun pieces(s: String): List<String> {
            val out = ArrayList<String>()
            var from = 0
            for (i in s.indices) if (s[i] in COMMAS && i + 1 - from >= PIECE && s.length - i - 1 >= PIECE / 2) { out.add(s.substring(from, i + 1)); from = i + 1 }
            out.add(s.substring(from))
            return out
        }

        private val PERCENT = Regex("([0-9０-９]+(?:[.．][0-9０-９]+)?)\\s*[%％]")
        private val DASH = Regex("[—―─]+|--+")
        private val WORD = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
        /** WiFi → Wi Fi，iPhone → i Phone，CEO、HELLO 不拆 */
        private val PART = Regex("[A-Z]+(?![a-z'])|[A-Z]?[a-z]+(?:'[A-Za-z]+)*|[A-Z]+(?:'[A-Za-z]+)*")
    }
}
