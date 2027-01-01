package app.tingshu.reader.web

import org.jsoup.parser.Parser

/** 从有声书源取到的内容里找出音频网址 */
object Media {
    private val TAG = Regex("<(?:audio|source|video)\\b[^>]*?\\ssrc\\s*=\\s*[\"']?([^\"'\\s>]+)", RegexOption.IGNORE_CASE)
    private val FILE = Regex("(?:https?:)?//[^\\s\"'<>\\\\]+?\\.(?:mp3|m4a|m4b|aac|ogg|opus|flac|wav|amr|m3u8|mp4)(?:\\?[^\\s\"'<>\\\\]*)?(?![\\w/])", RegexOption.IGNORE_CASE)
    private val LINE = Regex("^(?:(?:https?:)?//|/)\\S+", RegexOption.IGNORE_CASE)

    private val SOUND = Regex("^https?://[^?#]+\\.(?:mp3|m4a|m4b|aac|ogg|opus|flac|wav|amr|m3u8)(?:[?#,]|$)", RegexOption.IGNORE_CASE)
    /** 看网址就知道是音频 */
    fun isFile(url: String) = SOUND.containsMatchIn(url)

    fun isLink(s: String) = s.length < 4000 && s.startsWith("http", true) && s.none { it == '<' || it == '\n' }
    /** 分段播放的列表，不是一个完整的文件 */
    fun isList(url: String) = url.substringBefore('?').endsWith(".m3u8", true)

    fun find(text: String, base: String): String? {
        val s = text.trim()
        val line = s.lineSequence().map { it.trim() }.firstOrNull { LINE.containsMatchIn(it) }
        val raw = line ?: TAG.find(s)?.groupValues?.get(1)?.let { Parser.unescapeEntities(it, true) } ?: FILE.find(s.replace("\\/", "/"))?.value ?: return null
        return Rules.resolve(base, raw).takeIf { it.startsWith("http", true) }
    }
}
