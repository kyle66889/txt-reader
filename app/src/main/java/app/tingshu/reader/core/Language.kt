package app.tingshu.reader.core

object Language {
    fun han(c: Char) = c in '\u3400'..'\u9FFF' || c in '\uF900'..'\uFAFF'
    private fun latin(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    /** 整段是不是英文：中文书里夹几个英文单词不算 */
    fun english(t: String): Boolean {
        var h = 0
        var l = 0
        for (c in t) if (han(c)) h++ else if (latin(c)) l++
        return l > 40 && l > h * 10
    }
}
