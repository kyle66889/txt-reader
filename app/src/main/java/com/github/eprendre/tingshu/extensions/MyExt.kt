@file:Suppress("unused", "UNUSED_PARAMETER")
package com.github.eprendre.tingshu.extensions

import app.tingshu.reader.web.Http
import com.github.eprendre.tingshu.utils.Book
import org.jsoup.Connection
import java.net.URL
import java.net.URLDecoder

fun splitQuery(url: URL): LinkedHashMap<String, String> = url.query.orEmpty().split("&").filter { it.isNotEmpty() }
    .associateTo(LinkedHashMap()) { URLDecoder.decode(it.substringBefore("="), "UTF-8") to URLDecoder.decode(it.substringAfter("=", ""), "UTF-8") }

fun getMobileUA(): String = Http.AGENT
fun getDesktopUA(): String = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
fun Connection.config(isDesktop: Boolean = false): Connection = userAgent(if (isDesktop) getDesktopUA() else getMobileUA()).timeout(15_000)

// 登录信息、正在听的书都不交给程序包
fun getCookie(url: String): String? = null
fun getCurrentBook(): Book? = null
fun todayPlaybackTime(): Long = 0
fun showToast(msg: String) {}
fun notifyLoadingEpisodes(pageInfo: String?) {}
fun playerControl(action: String) {}
