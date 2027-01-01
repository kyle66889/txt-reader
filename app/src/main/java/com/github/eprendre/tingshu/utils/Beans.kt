@file:Suppress("unused")
package com.github.eprendre.tingshu.utils

data class Book(var coverUrl: String, val bookUrl: String, var title: String, var author: String, /** 演播 */ var artist: String) {
    var id: Int? = null
    var intro: String = ""
    var currentEpisodeUrl: String? = null
    var currentEpisodeName: String? = null
    var currentEpisodePosition: Long = 0
    var skipBeginning: Long = 0
    var skipEnd: Long = 0
    var volumeBoostLevel: Int = 0
    var playOrderType: Int = 0
    var playSpeed: Float = 1f
    var isFree: Boolean = true
    var isEpisodesReversed: Boolean = false
    var episodeList: List<Episode>? = null
    var hasFullEpisodes: Boolean = false
    var isShowBriefChapterTitle: Boolean = false
    var sourceId: String? = null
    var status: String = ""
    var episodesUpdateTime: Long = 0
    var isTransientEpisodes: Boolean = false
    var isCompleted: Boolean = false
}

/** 一集 */
data class Episode(val title: String, val url: String) {
    var isFree: Boolean = true
    var isCached: Boolean = false
    var progress: Int = 0
    var coverUrl: String = ""
    var transcript: String = ""
}

data class BookDetail(val playList: List<Episode>, val intro: String? = "", val artist: String = "", val author: String = "", val episodesCount: Int = 0, val coverUrl: String = "") { val title: String = "" }

// 分类浏览：我们没有这个功能，只是让源能加载
interface IMenu { fun getType(): Int }
data class CategoryTab(val title: String, val url: String) : IMenu { override fun getType() = 1 }
data class CategoryMenu(val title: String, val tabs: List<CategoryTab>) : IMenu { override fun getType() = 0 }
data class Category(val list: List<Book>, val currentPage: Int, val totalPage: Int, val currentUrl: String, val nextUrl: String)

sealed class ConfigItem(val key: String, val label: String) {
    class Button(label: String, val click: () -> Unit) : ConfigItem("", label)
    class Text(key: String, label: String, var default: String = "") : ConfigItem(key, label)
    class Select(key: String, label: String, val options: List<String>, var default: String) : ConfigItem(key, label)
    class Switch(key: String, label: String, var default: Boolean) : ConfigItem(key, label)
    class MultiSelect(key: String, label: String, val options: List<String>, var default: List<String> = listOf()) : ConfigItem(key, label)
}
