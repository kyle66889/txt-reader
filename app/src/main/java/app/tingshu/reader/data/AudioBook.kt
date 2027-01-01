package app.tingshu.reader.data

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import app.tingshu.reader.core.Chapter

/** 一集的声音从哪里来 */
class Track(val uri: Uri, val headers: Map<String, String> = emptyMap(), val remote: Boolean = false)

/** 能放声音的书 */
interface AudioBook {
    /**
     * 取这一集，可能要联网。[attempt] 是第几次：0 直接取；1 上次没放出来，先查清服务器肯不肯给；
     * 2 播放器还是放不了，整集下载后再放。[stop] 返回 true 时放弃
     */
    fun track(index: Int, attempt: Int = 0, stop: () -> Boolean = { false }): Track
}

/** 手机里一个文件夹的音频。只记位置，不复制文件 */
class LocalAudio(meta: BookMeta, chapters: List<Chapter>, private val uris: List<String>) : Book(meta, chapters, null), AudioBook {
    override fun track(index: Int, attempt: Int, stop: () -> Boolean) = Track(Uri.parse(uris[index]))
    override fun percent(chapter: Int, fraction: Float) = ((chapter + fraction.coerceIn(0f, 1f)) / chapters.size.coerceAtLeast(1)).coerceIn(0f, 1f)
}

/** 从手机的文件夹里找音频，一个文件夹是一本书 */
object AudioFolder {
    class Item(val path: String, val uri: Uri) { val name get() = path.substringAfterLast('/') }
    class Found(val id: String, val name: String, val items: List<Item>)

    private val TYPES = setOf("mp3", "m4a", "m4b", "aac", "ogg", "opus", "flac", "wav", "amr", "mka", "3gp")
    fun isAudio(name: String) = name.substringAfterLast('.', "").lowercase() in TYPES
    /** 一本书分成几张碟、几卷放的，文件夹名只差一个数字 */
    private val PART = Regex("(?:cd|disc|disk|part|vol|第)?\\s*[._-]?\\s*[0-9一二三四五六七八九十百]+\\s*[碟卷部册集回]?", RegexOption.IGNORE_CASE)

    fun scan(resolver: ContentResolver, tree: Uri): List<Found> {
        val all = ArrayList<Item>()
        val top = DocumentsContract.getTreeDocumentId(tree)
        val queue = ArrayDeque(listOf(Triple(top, "", 0)))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        while (queue.isNotEmpty() && all.size < 20_000) {
            val (dir, path, depth) = queue.removeFirst()
            runCatching {
                resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir), cols, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) { if (depth < 5) queue.add(Triple(c.getString(0), "$path$name/", depth + 1)) }
                        else if (isAudio(name)) all.add(Item(path + name, DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))))
                    }
                }
            } // 个别子目录读不了就跳过
        }
        val title = top.substringAfterLast('/').substringAfterLast(':').ifEmpty { "有声书" }
        return group(all, title).map { (name, items) -> Found("$tree\n$name", name, items) }
    }

    /** 直接放着音频的文件夹是一本书；只有子文件夹的，每个子文件夹是一本 */
    internal fun group(all: List<Item>, title: String): List<Pair<String, List<Item>>> {
        if (all.isEmpty()) return emptyList()
        val subs = all.groupBy { if ('/' in it.path) it.path.substringBefore('/') else "" }
        val one = "" in subs || subs.keys.all { PART.matches(it.removePrefix(title).trim()) }
        return if (one) listOf(title to sort(all)) else subs.toSortedMap(::compare).map { (k, v) -> k to sort(v) }
    }

    private fun sort(l: List<Item>) = l.sortedWith { a, b -> compare(a.path, b.path) }

    /** 第2集排在第10集前面 */
    internal fun compare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            if (a[i] in '0'..'9' && b[j] in '0'..'9') {
                val x = a.substring(i).takeWhile { it in '0'..'9' }; val y = b.substring(j).takeWhile { it in '0'..'9' }
                i += x.length; j += y.length
                val p = x.trimStart('0'); val q = y.trimStart('0')
                if (p.length != q.length) return p.length - q.length
                if (p != q) return p.compareTo(q)
            } else {
                val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /** 音频文件里带的封面 */
    fun cover(context: Context, uri: Uri): ByteArray? = MediaMetadataRetriever().let { m -> try { m.setDataSource(context, uri); m.embeddedPicture } catch (e: Exception) { null } finally { runCatching { m.release() } } }
}
