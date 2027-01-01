@file:Suppress("unused")
package com.github.eprendre.tingshu.sources

import com.github.eprendre.tingshu.utils.Book
import com.github.eprendre.tingshu.utils.BookDetail
import com.github.eprendre.tingshu.utils.Category
import com.github.eprendre.tingshu.utils.CategoryMenu
import com.github.eprendre.tingshu.utils.ConfigItem

// 这个包里的名字和参数都是“我的听书”公开给源作者用的接口，改了名字，别人做好的程序包就找不到它们。
// 里面的实现是我们自己的，见 web/Plugins.kt

/** 一个网站 */
abstract class TingShu {
    abstract fun getSourceId(): String
    abstract fun getUrl(): String
    abstract fun getName(): String
    open fun getDesc(): String = ""
    abstract fun search(keywords: String, page: Int): Pair<List<Book>, Int>
    abstract fun getAudioUrlExtractor(): AudioUrlExtractor
    abstract fun getCategoryMenus(): List<CategoryMenu>
    abstract fun getCategoryList(url: String): Category
    open fun isMultipleEpisodePages(): Boolean = false
    abstract fun getBookDetailInfo(bookUrl: String, loadEpisodes: Boolean = true, loadFullPages: Boolean = true): BookDetail
    open fun reset() {}
    open fun isSearchable(): Boolean = true
    open fun isDiscoverable(): Boolean = true
    open fun isCacheable(): Boolean = true
    open fun isWebViewNotRequired(): Boolean = false
    open fun isWebViewCompatible(): Boolean = false
}

interface AudioUrlExtractor { fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean = false) }
interface AudioUrlExtraHeaders { fun headers(audioUrl: String): Map<String, String> }
interface CoverUrlExtraHeaders { fun coverHeaders(coverUrl: String, headers: MutableMap<String, String>): Boolean }
interface ILogin { fun getLoginUrl(): String; fun isLoginDesktop(): Boolean = false }

// 下面几个我们用不到，但源实现了它们时，没有这些名字就加载不了
interface IAd { fun adUrl(): String = ""; fun showAdByDefault(): Boolean = false }
interface IPlaybackStateCallback { fun onPlaybackStateChanged(state: String) }
interface ConfigurableSource { fun getCustomConfigItems(): List<ConfigItem> }
interface ILrc { fun saveLrcConfig(hashMap: HashMap<String, String>, sourceId: String, bookUrl: String) {}; fun downloadLrc(url: String): String }
interface ISearchVerification {
    fun getSearchVerificationUrl(keywords: String): String
    fun isSearchValidated(): Boolean = false
    fun getSearchVerificationUA(): String = com.github.eprendre.tingshu.extensions.getMobileUA()
    fun getSearchDelayMs(): Long = 0
}
