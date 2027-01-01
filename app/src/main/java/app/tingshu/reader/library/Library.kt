package app.tingshu.reader.library

import android.content.Context
import app.tingshu.reader.core.Simplified
import app.tingshu.reader.web.Tidy
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

/** 古登堡计划的书目，随应用带着，搜索不用联网；按下载量从多到少排 */
class Library private constructor(val chinese: List<Item>, val english: List<Item>) {
    /** [name] 是简体书名；[author] 有中文名时用中文名 */
    class Item(val id: Int, val title: String, val name: String, val author: String, val english: Boolean, others: String) {
        internal val key = fold(name)
        internal val all = key + "\n" + fold(title) + "\n" + fold(author) + "\n" + fold(others)
        val storeKey get() = "gutenberg:$id"
    }

    /** 繁体、简体、大小写、重音符号都不影响搜索 */
    fun search(list: List<Item>, q: String): List<Item> {
        val words = Tidy.words(simple.convert(q)).map { fold(it) }
        if (words.isEmpty()) return list
        val whole = words.joinToString("")
        return list.filter { i -> whole in i.all || words.all { it in i.all } }.sortedBy { if (it.key == whole) 0 else if (it.key.startsWith(whole)) 1 else if (whole in it.key) 2 else 3 }
    }

    companion object {
        lateinit var simple: Simplified private set
        @Volatile private var loaded: Library? = null

        private val MARKS = Regex("\\p{Mn}+")
        private fun fold(s: String) = Tidy.key(if (s.all { it.code < 128 || it.code >= 0x2E80 }) s else MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), ""))

        fun simplified(c: Context): Simplified = synchronized(this) {
            if (!this::simple.isInitialized) simple = Simplified(c.assets.open("library/t2s.txt").reader().use { it.readText() })
            simple
        }

        /** 第一次要读几 MB，放在后台线程调用 */
        fun get(c: Context): Library {
            val s = simplified(c)
            return synchronized(Library::class.java) { loaded ?: Library(read(c, "zh", s), read(c, "en", null)).also { loaded = it } }
        }

        /** 离开书库页面后不再占内存 */
        fun release() { loaded = null }

        private fun read(c: Context, lang: String, s: Simplified?) = c.assets.open("library/$lang.tsv").bufferedReader().useLines { l ->
            l.map { it.split('\t') }.map { f -> Item(f[0].toInt(), f[1], s?.convert(f[1]) ?: f[1], f.getOrElse(2) { "" }, s == null, f.getOrElse(3) { "" }) }.toList()
        }

        internal var site = "https://www.gutenberg.org"
        private const val MAX = 60 * 1024 * 1024

        /** 下载一本书的 TXT。[progress] 收到已下载的字节数，返回 false 就中止 */
        fun download(id: Int, progress: (Int) -> Boolean): ByteArray {
            var error: IOException? = null
            for (path in listOf("/cache/epub/$id/pg$id.txt", "/ebooks/$id.txt.utf-8")) {
                val c = URL(site + path).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.setRequestProperty("User-Agent", "TxtReader-Android/2.0")
                try {
                    val code = c.responseCode
                    if (code == 404) { error = IOException("这本书没有 TXT 版本"); continue }
                    if (code != 200) throw IOException("古登堡网站返回 $code，请稍后再试")
                    val out = ByteArrayOutputStream(1 shl 20)
                    c.inputStream.use { input ->
                        val buf = ByteArray(1 shl 15)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > MAX) throw IOException("这本书太大了")
                            if (!progress(out.size())) throw InterruptedException()
                        }
                    }
                    return out.toByteArray()
                } finally { c.disconnect() }
            }
            throw error!!
        }
    }
}
