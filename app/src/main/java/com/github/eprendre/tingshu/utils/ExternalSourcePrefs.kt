package com.github.eprendre.tingshu.utils

import app.tingshu.reader.web.SourceData

/** 源自己存的小设置。和书源的登录信息分开放，互相看不到 */
object ExternalSourcePrefs {
    private val data get() = SourceData.of("tingshu-prefs")
    fun putString(key: String, value: String?) { data["p:$key"] = value }
    fun getString(key: String, defValue: String?): String? = data["p:$key"] ?: defValue
}
