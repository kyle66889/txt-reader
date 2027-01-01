package app.tingshu.reader.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import app.tingshu.reader.core.*
import app.tingshu.reader.library.Library
import app.tingshu.reader.web.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.MessageDigest

data class Progress(val chapter: Int, val offset: Int, val percent: Float, val time: Long)

data class BookMeta(val id: String, val title: String, val chars: Int, val chapters: Int, val added: Long,
    /** 原文件字节数，去重时先比大小；1.0 导入的书没有记录，为 0 */
    val bytes: Long = 0,
    /** 来自书源的书，正文按章从网上取 */
    val web: Boolean = false, val author: String = "",
    /** 网上的书现在用的是哪个书源的哪个网址；换源后和 id 不同 */
    val from: String = "",
    /** en 英文，hant 繁体中文，zh 其他；旧版本导入的书没有记录，打开时补上 */
    val lang: String = "",
    val kind: Kind = Kind.NOVEL) {
    val english get() = lang == "en"
}

open class Book(val meta: BookMeta, val chapters: List<Chapter>, private val textFile: File?, private val convert: Simplified? = null) {
    /** 正文按 UTF-16 存放，字符位置乘 2 就是文件位置，读一章不必载入整本书。 */
    open fun load(index: Int): ChapterText {
        val c = chapters[index]
        val b = ByteArray((c.end - c.start) * 2)
        RandomAccessFile(textFile!!, "r").use { it.seek(c.start * 2L); it.readFully(b) }
        return ChapterText.format(String(b, Charsets.UTF_16LE).let { convert?.convert(it) ?: it }, c.hasHeading)
    }

    /** 不联网、能马上拿到的正文；null 表示要先用 [load] 下载 */
    open fun ready(index: Int): ChapterText? = load(index)

    /** 提前下载从 index 开始的几章；本地的书什么都不用做 */
    open fun ahead(index: Int) = Unit

    open fun percent(chapter: Int, fraction: Float): Float {
        val c = chapters.getOrNull(chapter) ?: return 0f
        return ((c.start + (c.end - c.start) * fraction) / meta.chars.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
}

class ImportException(message: String) : Exception(message)

class BookStore private constructor(private val context: Context) {
    private val root = File(context.filesDir, "books").apply { mkdirs() }
    /** 书 → 原 TXT 文件的位置，用于“同时删除原文件” */
    private val sources = context.getSharedPreferences("sources", Context.MODE_PRIVATE)
    private val progress = context.getSharedPreferences("progress", Context.MODE_PRIVATE)

    fun list(): List<BookMeta> = root.listFiles().orEmpty()
        .filter { !it.name.endsWith(TMP) }
        .mapNotNull { runCatching { readMeta(it) }.getOrNull() }
        .sortedByDescending { maxOf(it.added, progress(it.id)?.time ?: 0) }

    fun open(id: String): Book? = runCatching {
        val dir = File(root, id)
        val a = JSONArray(File(dir, "chapters.json").readText())
        val list = (0 until a.length()).map { i ->
            a.getJSONArray(i).let { Chapter(it.getString(0), it.getInt(1), it.getInt(2), it.getInt(3) == 1) }
        }
        var meta = readMeta(dir)
        if (meta.web) { Browser.init(context); return WebBook(meta, list, dir, WebBook.cache(context, id), WebBook.store(context, id)) }
        if (meta.kind == Kind.AUDIO) return LocalAudio(meta, list, JSONArray(File(dir, "audio.json").readText()).let { a -> (0 until a.length()).map { a.getString(it) } })
        val file = File(dir, "text.u16")
        if (meta.lang.isEmpty()) meta = meta.copy(lang = language(middle(file))).also { writeMeta(dir, it) }
        // 逐字转换，字数不变，所以阅读位置在简体和繁体里是同一个
        val simple = if (meta.lang == "hant" && Prefs.get(context).simplified) Library.simplified(context) else null
        Book(meta, if (simple == null) list else list.map { it.copy(title = simple.convert(it.title)) }, file, simple)
    }.getOrNull()

    private fun middle(f: File): String = RandomAccessFile(f, "r").use { r ->
        val n = r.length() / 2
        val b = ByteArray(minOf(n, SAMPLE.toLong()).toInt() * 2)
        r.seek((n - b.size / 2) / 2 * 2)
        r.readFully(b)
        String(b, Charsets.UTF_16LE)
    }

    private fun language(t: String): String {
        if (Language.english(t)) return "en"
        val simple = Library.simplified(context).convert(t)
        return if (t.indices.count { t[it] != simple[it] } * 20 > t.count(Language::han)) "hant" else "zh"
    }

    /** 已经在书架上的古登堡的书 */
    fun findLibrary(key: String): String? = list().firstOrNull { it.from == key }?.id

    /** 把从古登堡下载的 TXT 整理好，放上书架 */
    fun addLibrary(key: String, title: String, author: String, bytes: ByteArray): BookMeta {
        findLibrary(key)?.let { return readMeta(File(root, it)) }
        if (TextDecoder.looksBinary(bytes)) throw ImportException("下载到的不是文本")
        val id = hash(bytes)
        // 同一个文件以前当作普通 TXT 导入过，沿用那一本和它的进度
        runCatching { readMeta(File(root, id)) }.getOrNull()?.let { old -> return old.copy(from = key, author = old.author.ifEmpty { author }).also { writeMeta(File(root, id), it) } }
        return save(id, title, author, key, TextDecoder.decode(bytes), bytes.size.toLong())
    }

    /** 导入一本书；内容相同的文件不会重复导入，直接返回已有的书。 */
    fun import(resolver: ContentResolver, uri: Uri): BookMeta {
        val name = displayName(resolver, uri)
        val bytes = (resolver.openInputStream(uri) ?: throw ImportException("无法打开文件")).use { readAll(it) }
        if (bytes.isEmpty()) throw ImportException("文件是空的")
        if (TextDecoder.looksBinary(bytes)) throw ImportException("不是 TXT 文本文件")
        val id = hash(bytes)
        val dir = File(root, id)
        if (shared(uri) != null || runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)) sources.edit().putString(id, uri.toString()).apply()
        if (dir.exists()) runCatching {
            val old = readMeta(dir)
            return if (old.bytes > 0) old else old.copy(bytes = bytes.size.toLong()).also { writeMeta(dir, it) }
        }

        val text = try { TextDecoder.decode(bytes) } catch (e: OutOfMemoryError) { throw ImportException("文件太大，内存不足") }
        return save(id, name, "", "", text, bytes.size.toLong())
    }

    /** 把手机里一个文件夹的音频放上书架。再选一次同一个文件夹，就是更新目录 */
    fun addAudio(f: AudioFolder.Found): BookMeta {
        val id = hash(f.id.toByteArray())
        val dir = File(root, id)
        val old = runCatching { readMeta(dir) }.getOrNull()
        val meta = BookMeta(id, old?.title ?: f.name, 0, f.items.size, old?.added ?: System.currentTimeMillis(), kind = Kind.AUDIO)
        dir.mkdirs()
        replaceFile(File(dir, "chapters.json"), JSONArray().also { a -> f.items.forEach { a.put(JSONArray().put(it.name.substringBeforeLast('.').trim()).put(0).put(0).put(0)) } }.toString())
        replaceFile(File(dir, "audio.json"), JSONArray(f.items.map { it.uri.toString() }).toString())
        if (!cover(id).exists()) AudioFolder.cover(context, f.items[0].uri)?.takeIf { it.size < MAX_COVER }?.let { b -> runCatching { cover(id).writeBytes(b) } }
        writeMeta(dir, meta)
        return meta
    }

    private fun save(id: String, name: String, author: String, from: String, raw: String, size: Long): BookMeta {
        val dir = File(root, id)
        val (text, chapters) = if (Gutenberg.matches(raw)) Gutenberg.prepare(raw) else raw to Gutenberg.chapters(raw)
        if (chapters.isEmpty()) throw ImportException("文件里没有文字")

        // 先写临时目录再改名，中途被杀也不会留下半本书
        val tmp = File(root, id + TMP).apply { deleteRecursively(); mkdirs() }
        BufferedOutputStream(FileOutputStream(File(tmp, "text.u16")), 1 shl 16).use { out ->
            var i = 0
            val buf = ByteArray(1 shl 16)
            while (i < text.length) {
                val n = minOf(buf.size / 2, text.length - i)
                for (k in 0 until n) {
                    val c = text[i + k].code
                    buf[k * 2] = c.toByte(); buf[k * 2 + 1] = (c shr 8).toByte()
                }
                out.write(buf, 0, n * 2)
                i += n
            }
        }
        val arr = JSONArray()
        chapters.forEach { arr.put(JSONArray().put(it.title).put(it.start).put(it.end).put(if (it.hasHeading) 1 else 0)) }
        File(tmp, "chapters.json").writeText(arr.toString())
        val meta = BookMeta(id, name, text.length, chapters.size, System.currentTimeMillis(), size, author = author, from = from,
            lang = language(text.substring(maxOf(0, text.length - SAMPLE) / 2).take(SAMPLE)))
        writeMeta(tmp, meta)
        dir.deleteRecursively()
        if (!tmp.renameTo(dir)) throw ImportException("保存失败，请检查存储空间")
        return meta
    }

    /** 把书源里找到的书放上书架；已经有了就更新目录 */
    fun addWeb(b: WebResult, info: WebInfo, known: String? = null): BookMeta {
        val from = webId(b)
        // 同一个 id 的书可能已经换到别的书源，这时不能覆盖它
        val id = known ?: findWeb(b) ?: if (File(root, from).exists()) hash("$from\n${System.nanoTime()}".toByteArray()) else from
        val dir = File(root, id)
        val old = runCatching { readMeta(dir) }.getOrNull()
        val meta = BookMeta(id, old?.title ?: info.name.ifEmpty { b.name }, 0, info.chapters.size, old?.added ?: System.currentTimeMillis(), 0, true, info.author.ifEmpty { old?.author.orEmpty() }, from, kind = b.source.kind ?: Kind.NOVEL)
        val out = if (old == null) File(root, id + TMP).apply { deleteRecursively(); mkdirs() } else dir
        write(out, b, info)
        cover(out, b, info)
        writeMeta(out, meta)
        if (old == null) { dir.deleteRecursively(); if (!out.renameTo(dir)) throw ImportException("保存失败，请检查存储空间") }
        return meta
    }

    /** 换成另一个书源的目录和正文，书名、书架位置不变 */
    fun switchWeb(id: String, b: WebResult, info: WebInfo, chapter: Int, offset: Int) {
        val dir = File(root, id)
        val meta = runCatching { readMeta(dir) }.getOrNull() ?: throw ImportException("这本书已经删除")
        write(dir, b, info)
        writeMeta(dir, meta.copy(chapters = info.chapters.size, author = meta.author.ifEmpty { info.author }, from = webId(b)))
        cover(dir, b, info)
        saveProgress(id, chapter, offset, chapter / info.chapters.size.coerceAtLeast(1).toFloat())
    }

    private fun write(dir: File, b: WebResult, info: WebInfo) {
        WebBook.write(dir, b, info)
        val arr = JSONArray()
        info.chapters.forEach { arr.put(JSONArray().put(it.title).put(0).put(0).put(1)) }
        replaceFile(File(dir, "chapters.json"), arr.toString())
    }

    /** 封面图片的位置；没有就按书名画一个 */
    fun cover(id: String): File = File(File(root, id), "cover")

    /** 下载封面放在书里，断网也看得到。取不到就算了 */
    private fun cover(dir: File, b: WebResult, info: WebInfo) {
        val f = File(dir, "cover")
        if (f.exists()) return
        for (u in listOf(b.cover, info.cover).filter { it.isNotEmpty() }.distinct()) {
            val bytes = runCatching { SourceClient(b.source, 6_000).picture(u, true) }.getOrNull() ?: continue
            if (bytes.size < MAX_COVER && Pictures.size(bytes) != null) { runCatching { File(dir, "cover.new").let { it.writeBytes(bytes); it.renameTo(f) } }; return }
        }
    }

    private fun webId(key: String, url: String) = hash("$key\n$url".toByteArray())
    private fun webId(b: WebResult) = webId(b.source.key, b.bookUrl)

    /** 书架上正在用这个书源、这个网址的书 */
    fun findWeb(b: WebResult): String? = webId(b).let { w -> list().firstOrNull { it.web && it.from.ifEmpty { (open(it.id) as? WebBook)?.let { o -> webId(o.sourceKey, o.bookUrl) } } == w }?.id }

    /** 记下这本书在别的书源里的网址，换源时不用重新搜 */
    fun saveOthers(id: String, l: List<WebResult>) {
        val dir = File(root, id)
        if (!dir.exists()) return
        val a = JSONArray()
        l.distinctBy { it.source.key }.take(80).forEach { r -> a.put(JSONObject().put("key", r.source.key).put("name", r.name).put("author", r.author).put("url", r.bookUrl).put("latest", r.latest).put("vars", JSONObject(r.vars))) }
        replaceFile(File(dir, "others.json"), a.toString())
    }

    /** 上次记下的；书源已经删除的不再列出 */
    fun others(id: String): List<WebResult> = runCatching {
        val a = JSONArray(File(File(root, id), "others.json").readText())
        val store = SourceStore.get(context)
        (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            val v = o.getJSONObject("vars")
            store.get(o.getString("key"))?.let { s -> WebResult(o.getString("name"), o.getString("author"), o.getString("url"), "", o.getString("latest"), "", s, v.keys().asSequence().associateWith { v.getString(it) }) }
        }
    }.getOrDefault(emptyList())

    /** 重新获取目录，返回新增的章数。阅读位置按章节网址对齐，网站中间插入章节也不会错位 */
    fun updateWeb(id: String): Int {
        val book = open(id) as? WebBook ?: throw ImportException("这本书打不开了")
        val (b, info) = book.refresh(SourceStore.get(context))
        if (!File(root, id).exists()) throw ImportException("这本书已经删除")
        val p = progress(id)
        val at = p?.let { book.url(it.chapter) }
        addWeb(b, info, id)
        val now = at?.let { u -> info.chapters.indexOfFirst { it.url == u } } ?: -1
        if (p != null) saveProgress(id, if (now >= 0) now else p.chapter.coerceIn(info.chapters.indices), if (now >= 0) p.offset else 0, p.percent * book.chapters.size / info.chapters.size.coerceAtLeast(1))
        return info.chapters.size - book.chapters.size
    }

    fun rename(id: String, title: String) {
        val dir = File(root, id)
        writeMeta(dir, readMeta(dir).copy(title = title))
    }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
        WebBook.cache(context, id).deleteRecursively()
        WebBook.store(context, id).deleteRecursively()
        progress.edit().remove(id).apply()
        sources.edit().remove(id).apply()
    }

    fun source(id: String): Uri? = sources.getString(id, null)?.let(Uri::parse)

    /** 已导入的原文件，重新扫描时用来标注 */
    fun importedSources(): Set<String> = list().mapNotNullTo(HashSet()) { sources.getString(it.id, null) }

    enum class SourceDeletion { DELETED, MISSING, CHANGED, DENIED }

    /** 删除手机里的原 TXT。删除不可恢复，所以先确认那里仍是当初导入的同一个文件。 */
    fun deleteSource(resolver: ContentResolver, id: String): SourceDeletion {
        val uri = source(id) ?: return SourceDeletion.MISSING
        val bytes = try {
            resolver.openInputStream(uri)?.use { readAll(it) } ?: return SourceDeletion.MISSING
        } catch (e: FileNotFoundException) { return SourceDeletion.MISSING
        } catch (e: IllegalArgumentException) { return SourceDeletion.MISSING // 有的系统用它表示文件不存在
        } catch (e: SecurityException) { return SourceDeletion.DENIED
        } catch (e: Exception) { return SourceDeletion.CHANGED }
        if (hash(bytes) != id) return SourceDeletion.CHANGED
        val file = shared(uri)
        val ok = if (file != null) file.delete() else runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
        return if (ok) SourceDeletion.DELETED else SourceDeletion.DENIED
    }

    /** 扫描“下载”时得到的是普通文件。只认“下载”里的，别的路径一概不记、不删 */
    private fun shared(uri: Uri): File? = uri.path?.takeIf { uri.scheme == "file" }?.let { File(it).canonicalFile }?.takeIf { it.path.startsWith(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).canonicalPath + File.separator) }

    private fun hash(b: ByteArray) = hex(MessageDigest.getInstance("SHA-1").digest(b))
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** 文件内容对应的书 id；读不了时返回 null */
    fun contentId(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.openInputStream(uri)!!.use { s ->
            val d = MessageDigest.getInstance("SHA-1")
            val buf = ByteArray(1 shl 16)
            while (true) { val n = s.read(buf); if (n < 0) break; d.update(buf, 0, n) }
            hex(d.digest())
        }
    }.getOrNull()

    fun progress(id: String): Progress? {
        val p = progress.getString(id, null)?.split(":") ?: return null
        return runCatching { Progress(p[0].toInt(), p[1].toInt(), p[2].toFloat(), p[3].toLong()) }.getOrNull()
    }

    fun saveProgress(id: String, chapter: Int, offset: Int, percent: Float) {
        if (File(root, id).exists()) progress.edit().putString(id, "$chapter:$offset:$percent:${System.currentTimeMillis()}").apply()
    }

    private fun readMeta(dir: File) = JSONObject(File(dir, "meta.json").readText()).let {
        BookMeta(dir.name.removeSuffix(TMP), it.getString("title"), it.getInt("chars"), it.getInt("chapters"), it.getLong("added"), it.optLong("bytes"), it.optBoolean("web"), it.optString("author"), it.optString("from"), it.optString("lang"), Kind.of(it.optInt("kind")) ?: Kind.NOVEL)
    }

    private fun writeMeta(dir: File, m: BookMeta) = File(dir, "meta.json").writeText(
        JSONObject().put("title", m.title).put("chars", m.chars).put("chapters", m.chapters).put("added", m.added).put("bytes", m.bytes).put("web", m.web).put("author", m.author).put("from", m.from).put("lang", m.lang).put("kind", m.kind.code).toString()
    )

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(1 shl 20)
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > MAX_BYTES) throw ImportException("文件超过 60 MB")
        }
    }

    companion object {
        /** 写完再替换，中途被杀不会留下半个文件 */
        internal fun replaceFile(f: File, text: String) {
            val t = File(f.path + ".new").apply { writeText(text) }
            if (!t.renameTo(f)) { f.delete(); t.renameTo(f) }
        }

        private const val MAX_COVER = 4 shl 20
        private const val SAMPLE = 40_000
        private const val TMP = ".tmp"
        private const val MAX_BYTES = 60 * 1024 * 1024
        @Volatile private var instance: BookStore? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: BookStore(context.applicationContext).also { instance = it } }

        fun displayName(resolver: ContentResolver, uri: Uri): String {
            val n = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "未命名"
            return n.replace(Regex("\\.txt$", RegexOption.IGNORE_CASE), "").trim().ifEmpty { "未命名" }
        }
    }
}
