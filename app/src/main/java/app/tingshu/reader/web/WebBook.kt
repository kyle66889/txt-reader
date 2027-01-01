package app.tingshu.reader.web

import app.tingshu.reader.core.Chapter
import app.tingshu.reader.core.ChapterText
import app.tingshu.reader.data.Book
import app.tingshu.reader.data.BookMeta
import app.tingshu.reader.data.BookStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 书源里的书。目录存在本地，正文读到哪里下载到哪里并缓存，看过的章节断网也能读。
 * 书源在加入时存了一份在书里，以后删掉书源不影响这本书。
 */
class WebBook(meta: BookMeta, chapters: List<Chapter>, private val dir: File) : Book(meta, chapters, null) {
    private val web = JSONObject(File(dir, "web.json").readText())
    private val urls = web.getJSONArray("chapters")
    private val vars = web.getJSONObject("vars").let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
    private val client by lazy { SourceClient(BookSource(web.getJSONObject("source"))) }
    private fun info(i: Int) = mapOf("name" to meta.title, "author" to meta.author, "bookUrl" to bookUrl, "tocUrl" to bookUrl, "origin" to sourceKey, "originName" to sourceName, "intro" to "", "kind" to "", "type" to 0,
        "durChapterIndex" to i, "durChapterTitle" to chapters.getOrNull(i)?.title.orEmpty(), "totalChapterNum" to chapters.size)

    val source: BookSource get() = BookSource(web.getJSONObject("source"))
    val sourceName: String get() = source.name
    val sourceKey: String get() = source.key
    val bookUrl: String get() = web.getString("bookUrl")

    fun asResult() = WebResult(meta.title, meta.author, bookUrl, "", chapters.lastOrNull()?.title.orEmpty(), "", source, vars)

    fun url(i: Int): String? = urls.optJSONArray(i)?.getString(0)

    private fun file(i: Int) = File(File(dir, "text"), MessageDigest.getInstance("SHA-1").digest(url(i)!!.toByteArray()).joinToString("") { "%02x".format(it) })

    override fun ready(index: Int): ChapterText? = runCatching { file(index).takeIf { it.exists() }?.readText()?.let { format(index, it) } }.getOrNull()

    /** 没有缓存就下载。阅读和朗读同时要同一章时只下载一次 */
    override fun load(index: Int): ChapterText {
        ready(index)?.let { return it }
        val f = file(index)
        synchronized(locks.getOrPut(f.path) { Any() }) {
            ready(index)?.let { return it }
            val c = urls.getJSONArray(index)
            val text = client.content(info(index), vars, WebChapter(chapters[index].title, c.getString(0), c.optInt(1) == 1), url(index + 1))
            // 下载期间书可能被删除，不能把文件夹又建出来
            if (!dir.exists()) throw IOException("书已删除")
            f.parentFile!!.mkdirs()
            BookStore.replaceFile(f, text)
            return format(index, text)
        }
    }

    private fun format(i: Int, raw: String): ChapterText {
        val title = chapters[i].title
        // 正文里常常又写了一遍章名
        val first = raw.trimStart().substringBefore('\n').trim()
        val body = if (first.length < title.length + 12 && squeeze(first) == squeeze(title)) raw.trimStart().substringAfter('\n', "") else raw
        return ChapterText.format("$title\n$body", true)
    }

    private fun squeeze(s: String) = s.filter { it.isLetterOrDigit() }

    override fun ahead(index: Int) {
        for (i in index until minOf(index + AHEAD, chapters.size)) pool.execute { if (dir.exists() && !file(i).exists()) runCatching { load(i) } }
    }

    override fun percent(chapter: Int, fraction: Float) = ((chapter + fraction.coerceIn(0f, 1f)) / chapters.size.coerceAtLeast(1)).coerceIn(0f, 1f)

    /** 重新取目录；书源库里有更新过的规则就用新的 */
    fun refresh(sources: SourceStore): Pair<WebResult, WebInfo> {
        val s = BookSource(web.getJSONObject("source")).let { sources.get(it.key) ?: it }
        val u = web.getString("bookUrl")
        return WebResult(meta.title, meta.author, u, "", "", "", s, vars) to SourceClient(s).info(u, meta.title, meta.author, "", vars)
    }

    companion object {
        /** 朗读时提前缓存的章数，大约够听半小时以上 */
        private const val AHEAD = 5
        private val locks = ConcurrentHashMap<String, Any>()
        private val pool = Executors.newSingleThreadExecutor()

        fun write(dir: File, b: WebResult, info: WebInfo) {
            val a = JSONArray()
            info.chapters.forEach { c -> a.put(JSONArray().put(c.url).put(if (c.vip) 1 else 0)) }
            BookStore.replaceFile(File(dir, "web.json"), JSONObject().put("source", b.source.json).put("bookUrl", b.bookUrl)
                .put("vars", JSONObject(info.vars)).put("chapters", a).toString())
        }
    }
}
