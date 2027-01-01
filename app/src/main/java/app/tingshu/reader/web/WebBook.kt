package app.tingshu.reader.web

import app.tingshu.reader.core.Chapter
import app.tingshu.reader.core.ChapterText
import app.tingshu.reader.data.AudioBook
import app.tingshu.reader.data.Book
import app.tingshu.reader.data.BookMeta
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.Track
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
class WebBook(meta: BookMeta, chapters: List<Chapter>, private val dir: File, private val cache: File, /** 用户下载到本地的，不参加系统备份 */ private val store: File) : Book(meta, chapters, null), AudioBook {
    private val web = JSONObject(File(dir, "web.json").readText())
    private val urls = web.getJSONArray("chapters")
    private val vars = web.getJSONObject("vars").let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
    private val client by lazy { SourceClient(BookSource(web.getJSONObject("source"))) }
    private fun info(i: Int) = mapOf("name" to meta.title, "author" to meta.author, "bookUrl" to bookUrl, "tocUrl" to bookUrl, "origin" to sourceKey, "originName" to sourceName, "intro" to "", "kind" to "", "type" to (meta.kind.code),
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

    /** 漫画这一章的每张图片，没有缓存就取一次 */
    fun pictures(index: Int): List<String> {
        val f = file(index)
        synchronized(locks.getOrPut(f.path) { Any() }) {
            runCatching { f.takeIf { it.exists() }?.readLines()?.filter { it.isNotEmpty() } }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
            val c = urls.getJSONArray(index)
            val l = client.pictures(info(index), vars, WebChapter(chapters[index].title, c.getString(0), c.optInt(1) == 1), url(index + 1))
            if (!dir.exists()) throw IOException("书已删除")
            f.parentFile!!.mkdirs()
            BookStore.replaceFile(f, l.joinToString("\n"))
            return l
        }
    }

    /** 图片网址常常过一阵就失效，这时要重新取这一章 */
    fun forget(index: Int) { file(index).delete() }

    /** 图片文件。看的时候存在系统可以清理的缓存里；[keep] 是用户要求缓存的，一直留着 */
    fun picture(url: String, keep: Boolean = false): File {
        val name = MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val kept = File(File(store, "pictures"), name)
        val seen = File(cache, name)
        synchronized(locks.getOrPut(kept.path) { Any() }) {
            if (kept.length() > 0) return kept
            if (seen.length() == 0L) {
                val b = client.picture(url)
                if (Pictures.size(b) == null) throw RuleException("图片打不开")
                if (!dir.exists()) throw IOException("书已删除")
                seen.parentFile!!.mkdirs()
                File(seen.path + ".new").let { it.writeBytes(b); if (!it.renameTo(seen)) throw IOException("手机存储空间不足") }
            }
            if (!keep) return seen
            kept.parentFile!!.mkdirs()
            val t = File(kept.path + ".new")
            seen.copyTo(t, true)
            if (!t.renameTo(kept)) throw IOException("手机存储空间不足")
            seen.delete()
            return kept
        }
    }

    private fun sound(index: Int): Pair<File, File> = file(index).name.let { File(File(store, "audio"), it) to File(cache, it) }

    init {
        // 2.3 以前下载在书的文件夹里，会被系统拿去备份，太大时连进度都备份不了
        for (n in listOf("audio", "pictures")) File(dir, n).let { old -> if (old.isDirectory) { val to = File(store, n); store.mkdirs(); if (to.exists() || !old.renameTo(to)) old.listFiles()?.forEach { f -> to.mkdirs(); f.renameTo(File(to, f.name)) }; old.delete() } }
    }

    private fun mark(index: Int) = File(File(store, "pictures"), file(index).name + ".ok")

    /** 这一章已经下载到本地 */
    fun kept(index: Int) = when (meta.kind) { Kind.NOVEL -> file(index); Kind.COMIC -> mark(index); Kind.AUDIO -> sound(index).first }.exists()
    fun kept(): Set<Int> {
        val names = (if (meta.kind == Kind.NOVEL) File(dir, "text") else File(store, if (meta.kind == Kind.COMIC) "pictures" else "audio")).list()?.toHashSet().orEmpty()
        return if (names.isEmpty()) emptySet() else chapters.indices.filterTo(HashSet()) { file(it).name + (if (meta.kind == Kind.COMIC) ".ok" else "") in names }
    }
    fun keptSize() = store.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    fun dropKept() { store.deleteRecursively() }
    val room get() = dir.usableSpace

    /** 把这一章下载到本地 */
    fun keep(index: Int, stop: () -> Boolean) {
        when (meta.kind) {
            Kind.NOVEL -> load(index)
            Kind.AUDIO -> download(index, true, stop)
            Kind.COMIC -> {
                fun all(l: List<String>) = l.forEach { if (stop()) throw InterruptedException(); picture(it, true) }
                // 网址过期的重新取一次
                try { all(pictures(index)) } catch (e: HttpException) { forget(index); all(pictures(index)) }
                mark(index).writeText("")
            }
        }
        if (!dir.exists()) { store.deleteRecursively(); throw IOException("书已删除") }
    }

    /** 有声书的一集：下载过就放本机的，没有就现取网址。网址常常很快失效，所以不存 */
    override fun track(index: Int, attempt: Int, stop: () -> Boolean): Track {
        val (kept, seen) = sound(index)
        if (attempt == 1 && kept.length() == 0L) seen.delete() // 刚才放的是它，可能下坏了
        for (f in listOf(kept, seen)) if (f.length() > 0) return Track(android.net.Uri.fromFile(f))
        val found = address(index)
        val link = if (attempt == 0) found else client.verify(found, url(index).orEmpty())
        val (url, headers) = client.stream(link)
        if (attempt >= 2 && !Media.isList(url)) { download(index, false, link, stop); if (seen.length() > 0) return Track(android.net.Uri.fromFile(seen)) }
        return Track(android.net.Uri.parse(url), headers, true)
    }

    private fun address(index: Int): String {
        val c = urls.getJSONArray(index)
        return client.audio(info(index), vars, WebChapter(chapters[index].title, c.getString(0), c.optInt(1) == 1), url(index + 1))
    }

    /** 下载一集；[keep] 是用户要求缓存的，一直留着 */
    fun download(index: Int, keep: Boolean, stop: () -> Boolean) = download(index, keep, null, stop)

    private fun download(index: Int, keep: Boolean, link: String?, stop: () -> Boolean) {
        val (kept, seen) = sound(index)
        synchronized(locks.getOrPut(kept.path) { Any() }) {
            if (kept.length() > 0 || !keep && seen.length() > 0) return
            val to = if (keep) kept else seen
            to.parentFile!!.mkdirs()
            val t = File(to.path + ".new")
            try {
                if (keep && seen.length() > 0) seen.copyTo(t, true) else {
                    fun get(u: String) = client.download(u, t) { stop() || !dir.exists() }
                    val u = link ?: address(index)
                    // 服务器不肯给时，查一下是不是要带上来自哪个网页
                    try { get(u) } catch (e: HttpException) { if (link != null) throw e; get(client.verify(u, url(index).orEmpty())) }
                }
                if (t.length() < 1024) throw RuleException("下载到的不是音频")
                if (!t.renameTo(to)) throw IOException("手机存储空间不足")
                if (keep) seen.delete()
            } finally { t.delete() }
        }
        if (!dir.exists()) { dir.deleteRecursively(); cache.deleteRecursively(); store.deleteRecursively() }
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
        /** 看过的漫画图片和提前下载的有声书，总共留这么多，超过就先删最早的 */
        private const val ROOM = 600L shl 20
        private fun caches(context: android.content.Context) = File(context.cacheDir, "comic")
        fun cache(context: android.content.Context, id: String) = File(caches(context), id)
        fun store(context: android.content.Context, id: String) = File(File(context.noBackupFilesDir, "downloads"), id)
        fun trim(context: android.content.Context, room: Long = ROOM) {
            val all = caches(context).walkBottomUp().filter { it.isFile }.map { Triple(it, it.length(), it.lastModified()) }.sortedByDescending { it.third }.toList()
            var sum = 0L
            for ((f, n, _) in all) { sum += n; if (sum > room) f.delete() }
        }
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
