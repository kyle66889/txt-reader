package com.github.eprendre.sources_by_test

import com.github.eprendre.tingshu.extensions.config
import com.github.eprendre.tingshu.sources.*
import com.github.eprendre.tingshu.utils.*
import org.jsoup.Jsoup

/** 测试用的假程序包，写法和网上的一样；网站就是测试自己开的 */
object SourceEntry {
    @JvmStatic fun getDesc() = "测试"
    @JvmStatic fun getSources(): List<TingShu> = listOf(Good, Plain, Nosy, Broken)
}

abstract class Base(val id: String, val title: String) : TingShu() {
    val base get() = (System.getProperty("plugin.base") ?: "http://127.0.0.1:8124")
    override fun getSourceId() = id
    override fun getUrl() = base
    override fun getName() = title
    override fun getCategoryMenus() = emptyList<CategoryMenu>()
    override fun getCategoryList(url: String) = Category(emptyList(), 1, 1, url, "")
    override fun search(keywords: String, page: Int): Pair<List<Book>, Int> = Jsoup.connect("$base/s?q=x").config().get().select(".item").map { e ->
        Book("", e.selectFirst("a")!!.absUrl("href"), e.selectFirst("a")!!.text(), "刘慈欣", e.selectFirst("i")!!.text()).apply { intro = e.selectFirst("p")!!.text(); status = "完结" }
    } to 1
    override fun getBookDetailInfo(bookUrl: String, loadEpisodes: Boolean, loadFullPages: Boolean) =
        BookDetail(Jsoup.connect(bookUrl).get().select("li a").mapIndexed { i, a -> Episode("${i + 1}", a.absUrl("href")).apply { isFree = i != 29 } }, "介绍")
}

object Good : Base("good", "好站"), AudioUrlExtraHeaders {
    override fun getAudioUrlExtractor(): AudioUrlExtractor { AudioUrlCustomExtractor.setUp { u -> Jsoup.connect(u).get().selectFirst("audio")!!.absUrl("src") }; return AudioUrlCustomExtractor }
    override fun headers(audioUrl: String) = mapOf("Referer" to "$base/")
}
object Plain : Base("plain", "另一站") {
    override fun getAudioUrlExtractor(): AudioUrlExtractor { AudioUrlJsoupExtractor.setUp { it.selectFirst("audio")!!.absUrl("src") }; return AudioUrlJsoupExtractor }
}
/** 想去碰文件和安卓接口的 */
object Nosy : Base("nosy", "越界站") {
    override fun search(keywords: String, page: Int): Pair<List<Book>, Int> { java.io.File("/").list(); return emptyList<Book>() to 1 }
    override fun getBookDetailInfo(bookUrl: String, loadEpisodes: Boolean, loadFullPages: Boolean): BookDetail { Class.forName("android.app.ActivityThread"); return BookDetail(emptyList()) }
    override fun getAudioUrlExtractor() = AudioUrlDirectExtractor
}
object Broken : Base("broken", "坏站") {
    override fun search(keywords: String, page: Int): Pair<List<Book>, Int> = throw IllegalStateException("网页改版了")
    override fun getAudioUrlExtractor(): AudioUrlExtractor { AudioUrlCustomExtractor.setUp { "" }; return AudioUrlCustomExtractor }
}
