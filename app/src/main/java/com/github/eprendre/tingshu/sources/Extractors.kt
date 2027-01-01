package com.github.eprendre.tingshu.sources

import app.tingshu.reader.web.Extract
import com.github.eprendre.tingshu.extensions.config
import com.github.kittinunf.fuel.json.FuelJson
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/** 每集的网址就是音频 */
object AudioUrlDirectExtractor : AudioUrlExtractor {
    override fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean) = Extract.answer(url)
}

/** 由源自己从每集的网址算出音频网址 */
object AudioUrlCustomExtractor : AudioUrlExtractor {
    private val job = Extract.Slot<(String) -> String>()
    fun setUp(parse: (String) -> String) { job.value = parse }
    override fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean) = Extract.answer(job.value?.invoke(url))
}

/** 下载网页，由源从里面找出音频网址 */
object AudioUrlJsoupExtractor : AudioUrlExtractor {
    private val job = Extract.Slot<Pair<Boolean, (Document) -> String>>()
    @JvmOverloads fun setUp(isDesktop: Boolean = false, parse: (Document) -> String) { job.value = isDesktop to parse }
    override fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean) = Extract.answer(job.value?.let { (d, f) -> f(Jsoup.connect(url).config(d).get()) })
}

/** 网站返回 JSON */
object AudioUrlJsonExtractor : AudioUrlExtractor {
    private val job = Extract.Slot<Pair<Boolean, (FuelJson) -> String>>()
    @JvmOverloads fun setUp(isDesktop: Boolean = false, parse: (FuelJson) -> String) { job.value = isDesktop to parse }
    override fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean) =
        Extract.answer(job.value?.let { (d, f) -> f(FuelJson(Jsoup.connect(url).config(d).ignoreContentType(true).execute().body())) })
}

/** 用浏览器打开，运行脚本，由源从结果里找出音频网址；返回 null 表示还没好，要再等 */
object AudioUrlWebViewExtractor : AudioUrlExtractor {
    private class Job(val desktop: Boolean, val script: String, val parse: (String) -> String?)
    private val job = Extract.Slot<Job>()
    @JvmOverloads fun setUp(isDeskTop: Boolean = false, script: String = "document.documentElement.outerHTML", parse: (String) -> String?) { job.value = Job(isDeskTop, script, parse) }
    override fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean) { job.value?.let { Extract.answer(Extract.page(url, it.desktop, it.script, it.parse)) } }
}

/** 用浏览器打开，等它去加载音频 */
object AudioUrlWebViewSniffExtractor : AudioUrlExtractor {
    private val job = Extract.Slot<Pair<Boolean, ((String) -> Boolean)?>>()
    @JvmOverloads fun setUp(isDeskTop: Boolean = false, validateUrl: ((String) -> Boolean)? = null) { job.value = isDeskTop to validateUrl }
    override fun extract(url: String, autoPlay: Boolean, isCache: Boolean, isDebug: Boolean) {
        val (desktop, ok) = job.value ?: (false to null)
        Extract.answer(Extract.sniff(url, desktop)?.takeIf { ok == null || ok(it) })
    }
}
