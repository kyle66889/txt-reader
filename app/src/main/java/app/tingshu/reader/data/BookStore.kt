package app.tingshu.reader.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.tingshu.reader.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.MessageDigest

data class Progress(val chapter: Int, val offset: Int, val percent: Float, val time: Long)

data class BookMeta(val id: String, val title: String, val chars: Int, val chapters: Int, val added: Long)

class Book(val meta: BookMeta, val chapters: List<Chapter>, private val textFile: File) {
    /** 正文按 UTF-16 存放，字符位置乘 2 就是文件位置，读一章不必载入整本书。 */
    fun load(index: Int): ChapterText {
        val c = chapters[index]
        val b = ByteArray((c.end - c.start) * 2)
        RandomAccessFile(textFile, "r").use { it.seek(c.start * 2L); it.readFully(b) }
        return ChapterText.format(String(b, Charsets.UTF_16LE), c.hasHeading)
    }

    fun percent(chapter: Int, fraction: Float): Float {
        val c = chapters.getOrNull(chapter) ?: return 0f
        return ((c.start + (c.end - c.start) * fraction) / meta.chars.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
}

class ImportException(message: String) : Exception(message)

class BookStore private constructor(context: Context) {
    private val root = File(context.filesDir, "books").apply { mkdirs() }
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
        Book(readMeta(dir), list, File(dir, "text.u16"))
    }.getOrNull()

    /** 导入一本书；内容相同的文件不会重复导入，直接返回已有的书。 */
    fun import(resolver: ContentResolver, uri: Uri): BookMeta {
        val name = displayName(resolver, uri)
        val bytes = (resolver.openInputStream(uri) ?: throw ImportException("无法打开文件")).use { readAll(it) }
        if (bytes.isEmpty()) throw ImportException("文件是空的")
        if (TextDecoder.looksBinary(bytes)) throw ImportException("不是 TXT 文本文件")
        val id = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(root, id)
        if (dir.exists()) runCatching { return readMeta(dir) }

        val text = try { TextDecoder.decode(bytes) } catch (e: OutOfMemoryError) { throw ImportException("文件太大，内存不足") }
        val chapters = ChapterParser.parse(text)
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
        val meta = BookMeta(id, name, text.length, chapters.size, System.currentTimeMillis())
        writeMeta(tmp, meta)
        dir.deleteRecursively()
        if (!tmp.renameTo(dir)) throw ImportException("保存失败，请检查存储空间")
        return meta
    }

    fun rename(id: String, title: String) {
        val dir = File(root, id)
        writeMeta(dir, readMeta(dir).copy(title = title))
    }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
        progress.edit().remove(id).apply()
    }

    fun progress(id: String): Progress? {
        val p = progress.getString(id, null)?.split(":") ?: return null
        return runCatching { Progress(p[0].toInt(), p[1].toInt(), p[2].toFloat(), p[3].toLong()) }.getOrNull()
    }

    fun saveProgress(id: String, chapter: Int, offset: Int, percent: Float) {
        if (File(root, id).exists()) progress.edit().putString(id, "$chapter:$offset:$percent:${System.currentTimeMillis()}").apply()
    }

    private fun readMeta(dir: File) = JSONObject(File(dir, "meta.json").readText()).let {
        BookMeta(dir.name.removeSuffix(TMP), it.getString("title"), it.getInt("chars"), it.getInt("chapters"), it.getLong("added"))
    }

    private fun writeMeta(dir: File, m: BookMeta) = File(dir, "meta.json").writeText(
        JSONObject().put("title", m.title).put("chars", m.chars).put("chapters", m.chapters).put("added", m.added).toString()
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
