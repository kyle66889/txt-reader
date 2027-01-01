package app.tingshu.reader.voice

import java.io.File

/**
 * Kokoro 遇到词典里没有的词会一声不响地跳过，所以先改写成它会读的样子：
 * CEO 逐个字母读，iPhone 拆成 i phone，12% 读作百分之十二，破折号当作停顿。
 */
class KokoroText(private val lexicon: File) {
    private val known = HashMap<String, Boolean>()

    fun rewrite(s: String): String {
        val t = SpeechText.marks(s)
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
        const val MOST = 48
        private const val COMMAS = "，、；：,;"

        /**
         * 在停顿处分开，每段不少于 [PIECE] 个字；分得太碎语调会断。
         * 一段越长，合成时占的内存越多，所以没有停顿也不能超过 [MOST] 个字。
         */
        fun pieces(s: String, least: Int = PIECE): List<String> {
            val out = ArrayList<String>()
            var from = 0
            for (i in s.indices) if (s[i] in COMMAS && i + 1 - from >= least && s.length - i - 1 >= PIECE / 2) { out.add(s.substring(from, i + 1)); from = i + 1 }
            out.add(s.substring(from))
            return out.flatMap { cut(it) }
        }

        private fun cut(s: String): List<String> {
            if (s.length <= MOST) return listOf(s)
            // 先找靠中间的停顿，其次是空格，实在没有就从字中间断开，但不拆开英文单词和数字
            val middle = MOST * 2 / 3
            fun near(ok: (Int) -> Boolean) = (MOST / 3 until MOST).filter(ok).minByOrNull { Math.abs(it - middle) }
            val at = near { s[it] in COMMAS || s[it] in "…—”）》" } ?: near { s[it].isWhitespace() } ?: near { !(s[it].code < 128 && s[it + 1].code < 128) && !s[it].isHighSurrogate() && !s[it + 1].isLowSurrogate() } ?: (MOST - 1)
            return listOf(s.substring(0, at + 1)) + cut(s.substring(at + 1))
        }

        private val WORD = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
        /** WiFi → Wi Fi，iPhone → i Phone，CEO、HELLO 不拆 */
        private val PART = Regex("[A-Z]+(?![a-z'])|[A-Z]?[a-z]+(?:'[A-Za-z]+)*|[A-Z]+(?:'[A-Za-z]+)*")
    }
}
