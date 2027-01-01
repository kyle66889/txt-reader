package app.tingshu.reader.web

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor
import java.io.IOException
import java.security.MessageDigest

/** 书架、搜索都按类型分开。[code] 是书源里 bookSourceType 的值 */
enum class Kind(val code: Int, val label: String, val unit: String, val verb: String) {
    NOVEL(0, "小说", "章", "看"), COMIC(2, "漫画", "话", "看"), AUDIO(1, "有声书", "集", "听");
    /** 这一类书源的叫法 */
    val sources get() = if (this == AUDIO) "有声书源" else label + "书源"
    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } }
}

/** 一个 Legado（3.0 格式）书源 */
class BookSource(val json: JSONObject) {
    val url: String = json.optString("bookSourceUrl").trim()
    val name: String = json.optString("bookSourceName").let(::title).ifEmpty { url }
    val group: String = json.optString("bookSourceGroup").trim().let { if (it == "null") "" else it }
    val updated: Long = json.optLong("lastUpdateTime")
    val searchUrl: String = json.optString("searchUrl").trim().let { if (it == "null") "" else it }
    val kind: Kind? = Kind.of(json.optInt("bookSourceType")).let { if (it == Kind.NOVEL && sounds()) Kind.AUDIO else it }
    val base: String get() = url.substringBefore("#").trim()
    /** 不是规则，而是程序包里的一个网站，见 [Plugins] */
    val plugin: JSONObject? = json.optJSONObject("plugin")

    /** 网址相同就是同一个书源 */
    val key: String = normalize(url)
    /** 有人在网址后加 #备注 重复发布同一份规则，按“网站 + 规则”也能认出来 */
    val fingerprint: String = MessageDigest.getInstance("SHA-1")
        .digest((normalize(base) + searchUrl + plugin?.optString("id").orEmpty() + listOf("ruleSearch", "ruleToc", "ruleContent").joinToString { k -> rules(k).entries.sortedBy { it.key }.joinToString() }).toByteArray())
        .joinToString("") { "%02x".format(it) }

    fun rules(part: String): Map<String, String> {
        val o = json.opt(part).let { v -> v as? JSONObject ?: (v as? String)?.let { runCatching { JSONObject(it) }.getOrNull() } } ?: return emptyMap()
        return o.keys().asSequence().filter { !o.isNull(it) }.associateWith { o.optString(it) }.filterValues { it.isNotBlank() }
    }

    /** 有些网站整理的有声书源丢了类型，都写成小说。从分组和正文规则认出来 */
    private fun sounds() = GROUP_AUDIO.containsMatchIn(json.optString("bookSourceGroup")) || RULE_AUDIO.containsMatchIn(rules("ruleContent")["content"].orEmpty())

    /**
     * 正文规则。旧版（2.0）写法：$ 开头是要用浏览器打开再取，$$ 开头是抓取网页加载的文件，
     * 后面可以跟 @operate: 加要在网页里运行的脚本。$. 和 $[ 开头的是普通 JSONPath
     */
    val content: Map<String, String> by lazy {
        val r = rules("ruleContent"); val c = r["content"]?.trim().orEmpty()
        when {
            c.startsWith("$$") -> { val p = c.drop(2).split("@operate:", limit = 2)
                r + mapOf("content" to "", "sourceRegex" to Regex.escape(p[0].trim())) + (p.getOrNull(1)?.let { mapOf("webJs" to it) } ?: emptyMap()) }
            c.startsWith("$") && !c.startsWith("$.") && !c.startsWith("$[") -> r + mapOf("content" to c.drop(1), BROWSER to "1")
            else -> r
        }
    }

    /** 正文规则留空，或者写的就是网址本身：目录里的网址就是音频 */
    val direct get() = content["content"].orEmpty().trim() in SELF && content["webJs"] == null && content["sourceRegex"] == null

    /** 正文规则取的就是浏览器里播放器的网址 */
    val player get() = BROWSER in content && PLAYER.containsMatchIn(content["content"].orEmpty())

    fun string(k: String): String? = if (json.isNull(k)) null else json.optString(k).takeIf { it.isNotBlank() }

    /** 自带登录或设置表单 */
    val hasForm: Boolean get() = string("loginUi")?.trim().orEmpty().let { it.length > 4 && (it.startsWith("[") || it.startsWith("{") || it.startsWith("@js:", true) || it.startsWith("<js>", true)) }

    /** 搜索时要开浏览器，比较慢 */
    val browserSearch: Boolean get() = "webView" in searchUrl && !Regex("webView[\"']?\\s*:\\s*[\"']?false").containsMatchIn(searchUrl)

    /** 不能用的原因；null 表示可以导入 */
    val unsupported: String? get() = when {
        kind == null -> "不是小说、漫画或有声书"
        url.isEmpty() || !base.startsWith("http", true) -> "没有网址"
        plugin != null -> if (plugin.optBoolean("search", true)) null else "不支持搜索"
        searchUrl.isEmpty() || rules("ruleSearch")["bookList"] == null -> "不支持搜索"
        rules("ruleToc")["chapterList"] == null || kind != Kind.AUDIO && rules("ruleContent")["content"] == null -> "缺少目录或正文规则"
        else -> null
    }

    companion object {
        const val BROWSER = "browser"
        /** 名字末尾的表情在转存时常变成问号 */
        fun title(s: String) = s.trim().trimEnd('?', '\uFFFD', ' ')
        private val SELF = setOf("", "@js:baseUrl", "{{baseUrl}}")
        private val PLAYER = Regex("(?:jp_audio\\w*|\\b(?:audio|source|video))(?:\\.-?\\d+)?@src$")
        private val GROUP_AUDIO = Regex("有声|听书|音频")
        private val RULE_AUDIO = Regex("jp_audio|\\b(?:audio|source)(?:\\.\\d+)?@src|\\.(?:mp3|m4a)\\b", RegexOption.IGNORE_CASE)
        fun normalize(u: String) = u.trim().trimEnd('/').lowercase().replace(Regex("^https?://"), "").removePrefix("www.").replace("/#", "#")

        /** 解析导入内容：单个书源、书源数组，或 {"sourceUrls":[…]}（通过 [fetch] 继续下载） */
        fun parse(text: String, depth: Int = 0, fetch: (String) -> String): List<BookSource> {
            val v = runCatching { JSONTokener(text.trim().removePrefix("\uFEFF")).nextValue() }.getOrNull()
            return when (v) {
                is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }.map { BookSource(it) }
                is JSONObject -> v.optJSONArray("sourceUrls")?.takeIf { depth < 2 }?.let { a -> (0 until minOf(a.length(), 20)).flatMap { parse(fetch(a.getString(it)), depth + 1, fetch) } }
                    ?: listOf(BookSource(v))
                else -> throw IOException("内容不是书源 JSON")
            }.also { l -> if (l.none { it.json.has("bookSourceUrl") }) throw IOException("里面没有找到书源") }
        }

        /** 分享链接 legado://…?src=网址 里取出真正的网址 */
        fun link(s: String): String {
            val t = s.trim()
            if (!t.startsWith("legado://", true) && !t.startsWith("yuedu://", true)) return t
            return java.net.URLDecoder.decode(t.substringAfter("src=", ""), "UTF-8")
        }
    }
}

data class WebResult(val name: String, val author: String, val bookUrl: String, val intro: String, val latest: String, val kind: String, val source: BookSource, val vars: Map<String, String>, val cover: String = "")
data class WebChapter(val title: String, val url: String, val vip: Boolean)
class WebInfo(val name: String, val author: String, val intro: String, val chapters: List<WebChapter>, val vars: Map<String, String>, val cover: String = "")

/** 用一个书源完成搜索、取目录、取正文 */
class SourceClient internal constructor(val source: BookSource, private val timeout: Int, private val session: LoginSession?, private val fetch: (Request, Int, Boolean) -> Response) {
    constructor(source: BookSource, timeout: Int = 15_000, fetch: (Request, Int, Boolean) -> Response = Http::fetch) : this(source, timeout, null, fetch)

    // 取请求头的脚本本身不能再依赖请求头。两个线程各算一遍也没关系，但不能互相等
    private val resolving = ThreadLocal<Boolean>()
    private val fixed: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val h = source.string("header") ?: return@lazy emptyMap()
        val t = h.trim()
        resolving.set(true)
        try { Request.headers(if (t.startsWith("@js:", true) || t.startsWith("<js>", true)) Rules.text(runCatching { Rules("", source.base, scope()).string(t) }.getOrDefault("")) else t) } finally { resolving.remove() }
    }
    /** 书源写的请求头，加上用户登录后得到的 */
    private val headers: Map<String, String> get() = if (resolving.get() == true) emptyMap() else Request.headers(SourceData.of(source.key)[SourceData.HEADER]).let { login -> if (login.isEmpty()) fixed else fixed.filterKeys { k -> login.keys.none { it.equals(k, true) } } + login }
    private val js: Js by lazy { Js(source.string("jsLib"), { r, follow -> send(r, follow) }, { headers }, source.key, session) }

    private val gap: Long = source.string("concurrentRate")?.let { r ->
        val p = r.split("/").mapNotNull { it.trim().toLongOrNull() }
        if (p.size == 2 && p[0] > 0) p[1] / p[0] else p.firstOrNull()
    }?.coerceIn(0, 10_000) ?: 0
    private var last = 0L

    private fun send(r: Request, follow: Boolean = true): Response {
        r.owner = source.key
        if (session != null) {
            val t = System.currentTimeMillis()
            session.sites.add(r.url)
            try { return deliver(r, follow).also { session.sites.add(it.url) } } finally { Js.extend(System.currentTimeMillis() - t) }
        }
        return deliver(r, follow)
    }

    private fun deliver(r: Request, follow: Boolean): Response {
        if (gap > 0) synchronized(this) {
            val wait = last + gap - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            last = System.currentTimeMillis()
        }
        if (r.browser) return browse(r)
        return try { fetch(r, timeout, follow) } catch (e: VerifyException) {
            // 用户已经验证过，网站仍然只认浏览器：那就用浏览器打开
            if (Browser.visited(r.url, source.key)) browse(r) else throw e
        }
    }

    private fun browse(r: Request, source: Regex? = null): Response = Browser.load(r.also { it.owner = this.source.key }, null, r.js, source, timeout).let { Response(it.url, 200, emptyMap(), it.html) }

    /** 打开原网站时用的请求头里的浏览器标识，要和取内容时一致，验证才有效 */
    val agent: String get() = Browser.agent(headers)

    internal fun scope(vars: MutableMap<String, String> = HashMap(), extra: Map<String, Any?> = emptyMap()) = Rules.Scope(js, vars,
        mapOf("source" to SourceBridge(source) { headers }, "src" to "", "book" to emptyMap<String, Any>()) + extra)

    /** 运行登录表单里的脚本，[input] 是用户填的内容 */
    internal fun run(code: String, input: Map<String, String>): Any? = Rules("", source.base, scope()).js(code, input)

    private fun load(url: String, extra: Map<String, Any?> = emptyMap()): Response {
        val r = send(Request.parse(url, headers))
        // 书源自己检查有没有登录、解密内容的脚本。它出错时照常用原来的内容
        val check = source.string("loginCheckJs") ?: return r
        return try { (Rules(r.body(), source.base, scope(extra = mapOf("key" to null, "page" to 1, "ruleUrl" to url) + extra)).js(check, ScriptResponse(r, source.key)) as? ScriptResponse)?.r ?: r }
        catch (e: VerifyException) { throw e } catch (e: ScriptMessage) { throw e } catch (e: InterruptedException) { throw e } catch (e: Exception) { r }
    }

    /** 搜索请求的网址（可能带 ,{选项}） */
    fun searchUrl(key: String, page: Int = 1, vars: MutableMap<String, String> = HashMap()): String {
        val sc = scope(vars, mapOf("key" to key, "page" to page))
        var u = source.searchUrl
        val rules = Rules("", source.base, sc)
        // 网址本身可以由脚本生成
        for ((isJs, body) in Rules.steps(u).let { s -> if (s.any { it.first }) s.also { u = "" } else emptyList() }) {
            u = if (isJs) Rules.text(rules.js(body, u)) else body.replace("@result", u)
        }
        u = PAGES.replace(u) { m -> m.groupValues[1].split(",").let { it[(page - 1).coerceIn(0, it.size - 1)].trim() } }
        u = rules.template(u).replace("searchKey", key).replace("searchPage", page.toString())
        return Rules.resolve(source.base, u)
    }

    private val site by lazy { Plugins.guard { Plugins.of(source) } }

    private fun ask(key: String, page: Int): List<WebResult> = Plugins.guard { site!!.search(key, page).first.take(60).mapNotNull { b ->
        val name = Tidy.name(clean(b.title))
        if (name.isEmpty() || name.length > 60 || b.bookUrl.isBlank()) null
        else WebResult(name, Tidy.author(clean(b.author)), b.bookUrl, Tidy.intro(clean(b.intro), name), Tidy.latest(clean(b.status)), clean(b.artist).let { if (it.isEmpty()) "" else "演播：" + it.replace(Regex("^(?:演播|播音|主播)[:：]\\s*"), "") }, source, emptyMap(), b.coverUrl.takeIf { it.startsWith("http", true) }.orEmpty())
    } }

    private fun detail(url: String, name: String, author: String, intro: String): WebInfo = Plugins.guard {
        val d = site!!.getBookDetailInfo(url, loadEpisodes = true, loadFullPages = true)
        val list = d.playList.filter { it.url.isNotBlank() }.map { e -> WebChapter(episode(clean(e.title).replace('\n', ' ')), e.url, !e.isFree) }.distinctBy { it.url }
        if (list.isEmpty()) throw RuleException("没有取到目录")
        WebInfo(name, author.ifEmpty { Tidy.author(clean(d.author)) }, clean(d.intro.orEmpty()).ifEmpty { intro }, list, emptyMap(), d.coverUrl.takeIf { it.startsWith("http", true) }.orEmpty())
    }

    /** 只写了数字的集名 */
    private fun episode(s: String) = if (s.isNotEmpty() && s.all(Char::isDigit)) "第${s}集" else s

    fun search(key: String, page: Int = 1): List<WebResult> {
        if (source.plugin != null) return ask(key, page)
        val vars = HashMap<String, String>()
        val r = load(searchUrl(key, page, vars), mapOf("key" to key, "page" to page))
        val rule = source.rules("ruleSearch")
        val sc2 = scope(vars, mapOf("key" to key, "page" to page, "src" to r.body()))
        val items = listOf(Rules(r.body(), r.url, sc2), rule["bookList"].orEmpty())
        val (reverse, list) = direction(items[1] as String)
        val found = (items[0] as Rules).list(list).take(60).mapNotNull { item ->
            // 每本书的 @put 变量各自独立
            val own = HashMap(vars)
            val x = Rules(item, r.url, scope(own, mapOf("key" to key, "page" to page, "src" to r.body())))
            val name = Tidy.name(clean(x.string(rule["name"])))
            if (name.isEmpty() || name.length > 60) return@mapNotNull null
            fun soft(k: String) = runCatching { clean(x.string(rule[k])) }.getOrDefault("") // 次要信息取不到不影响使用
            rule.forEach { (k, v) -> if (k != "bookList" && PUT.containsMatchIn(v)) soft(k) }
            WebResult(name, Tidy.author(soft("author")), x.url(rule["bookUrl"]).ifEmpty { r.url }, Tidy.intro(soft("intro"), name), Tidy.latest(soft("lastChapter")), Tidy.kind(soft("kind")), source, own, cover(x, rule))
        }
        if (found.isEmpty()) {
            // 只有一个结果时，有些网站直接跳到书的页面
            val pattern = source.string("bookUrlPattern")
            if (pattern != null && runCatching { Regex(pattern).matches(r.url) }.getOrDefault(false)) {
                val x = Rules(r.body(), r.url, sc2)
                val info = source.rules("ruleBookInfo")
                val name = Tidy.name(clean(x.string(info["name"])))
                if (name.isNotEmpty()) return listOf(WebResult(name, Tidy.author(clean(x.string(info["author"]))), r.url, Tidy.intro(clean(x.string(info["intro"])), name), "", "", source, vars, cover(x, info)))
            }
        }
        return if (reverse) found.reversed() else found
    }

    fun info(b: WebResult): WebInfo = info(b.bookUrl, b.name, b.author, b.intro, b.vars)

    fun info(bookUrl: String, name: String, author: String, intro: String, known: Map<String, String>): WebInfo {
        if (source.plugin != null) return detail(bookUrl, name, author, intro)
        val vars = HashMap(known)
        val book = mapOf("name" to name, "author" to author, "bookUrl" to bookUrl, "intro" to intro)
        val r = load(bookUrl)
        val sc = scope(vars, mapOf("src" to r.body(), "book" to book))
        val rule = source.rules("ruleBookInfo")
        var x = Rules(r.body(), r.url, sc)
        rule["init"]?.let { init -> x.list(init).firstOrNull()?.let { x = x.on(it) } }
        fun soft(k: String) = runCatching { clean(x.string(rule[k])) }.getOrDefault("")
        // 有的书源把后面要用的编号存在字数、分类这些我们不显示的规则里
        rule.forEach { (k, v) -> if (k != "init" && k != "tocUrl" && PUT.containsMatchIn(v)) soft(k) }
        val n = name.ifEmpty { soft("name") }
        val toc = rule["tocUrl"]?.let { x.url(it) }.orEmpty().ifEmpty { bookUrl }
        val chapters = toc(if (toc == bookUrl || toc == r.url) r else load(toc), vars, book + ("tocUrl" to toc))
        if (chapters.isEmpty()) throw RuleException("没有取到目录")
        return WebInfo(n, author.ifEmpty { Tidy.author(soft("author")) }, soft("intro").ifEmpty { intro }, chapters, vars, cover(x, rule))
    }

    /** 封面只是好看，取不到不影响使用 */
    private fun cover(x: Rules, rule: Map<String, String>): String = rule["coverUrl"]?.let { r -> runCatching { x.url(r) }.getOrNull() }?.takeIf { it.startsWith("http", true) && it.length < 2000 }.orEmpty()

    private fun toc(first: Response, vars: MutableMap<String, String>, book: Map<String, Any?>): List<WebChapter> {
        val rule = source.rules("ruleToc")
        val (reverse, listRule) = direction(rule["chapterList"].orEmpty())
        val seen = hashSetOf(first.url)
        val queue = ArrayDeque<String>()
        val out = ArrayList<WebChapter>()
        var r: Response? = first
        var pages = 0
        while (r != null && pages++ < 300) {
            if (Thread.interrupted()) throw InterruptedException()
            val sc = scope(vars, mapOf("src" to r.body(), "book" to book))
            val x = Rules(r.body(), r.url, sc)
            for (item in x.list(listRule)) {
                val c = x.on(item)
                val title = clean(c.string(rule["chapterName"])).replace('\n', ' ').let { if (source.kind == Kind.AUDIO) episode(it) else it }
                val url = c.url(rule["chapterUrl"])
                val volume = yes(c.string(rule["isVolume"]))
                if (title.isEmpty() || volume || url.isEmpty()) continue // 分卷标题没有正文
                out.add(WebChapter(title, url, yes(c.string(rule["isVip"])) && !yes(c.string(rule["isPay"]))))
            }
            rule["nextTocUrl"]?.let { n -> x.urls(n).forEach { if (seen.add(it)) queue.add(it) } }
            r = null
            while (r == null && queue.isNotEmpty()) load(queue.removeFirst()).let { if (it.url !in seen || it.url != first.url) r = it }
        }
        // 网页顶部常有几条“最新章节”，和正式目录重复；保留后面出现的那一条
        val ordered = if (reverse) out.reversed() else out
        return ordered.reversed().distinctBy { it.url }.reversed()
    }

    fun content(book: Map<String, Any?>, vars: Map<String, String>, c: WebChapter, next: String?): String = read(book, vars, c, next) { s, _ -> WebText.plain(s) }.also {
        if (it.isEmpty()) throw RuleException(if (c.vip) "这是付费章节，请到原网站阅读" else "没有取到正文")
    }

    /** 漫画的一章：每张图片的网址，可能带 ,{选项} */
    fun pictures(book: Map<String, Any?>, vars: Map<String, String>, c: WebChapter, next: String?): List<String> = read(book, vars, c, next) { s, r -> Pictures.find(s, r.url).joinToString("\n") }.lines().filter { it.isNotEmpty() }.let { Pictures.find(it.joinToString("\n"), c.url) }.distinct().also {
        if (it.isEmpty()) throw RuleException(if (c.vip) "这是付费章节，请到原网站看" else "这一章没有取到图片")
    }

    /** 下载一张图片；[cover] 时是封面。有的书源要用自己的脚本还原图片 */
    fun picture(url: String, cover: Boolean = false): ByteArray {
        val r = Request.parse(url, headers).also { it.binary = true }
        val b = send(Request(r.url, r.method, if (r.headers.keys.any { it.equals("Referer", true) }) r.headers else r.headers + ("Referer" to source.base), r.body, r.charset).also { it.binary = true }).raw ?: ByteArray(0)
        val code = (if (cover) source.string("coverDecodeJs") else source.content["imageDecode"]) ?: return b
        return Rules("", r.url, scope(extra = mapOf("src" to url))).js(code, b) as? ByteArray ?: b
    }

    /** 有声书的一集：音频的网址，可能带 ,{选项} */
    fun audio(book: Map<String, Any?>, vars: Map<String, String>, c: WebChapter, next: String?): String {
        if (source.plugin != null) return Plugins.guard {
            // 它算不出来时，和别的有声书源一样，用浏览器打开网页等播放器
            val own = runCatching { Extract.run(site!!, c.url, source.key) }
            own.getOrNull() ?: run {
                val e = own.exceptionOrNull()?.let(Plugins::explain)
                if (e is InterruptedException || e is OutOfMemoryError) throw e
                if (c.vip) throw e ?: RuleException("这是付费内容，请到原网站听")
                val page = runCatching { listen(c.url) }
                page.getOrNull() ?: run {
                    val p = page.exceptionOrNull()
                    if (p is VerifyException || p is InterruptedException) throw p
                    // 两边都只是网络不通，过一会儿可以再试；否则把原因说出来
                    if (e is IOException && e !is HttpException && (p is IOException)) throw e
                    throw RuleException("这一集没有取到音频。${e?.let { "程序包：" + Http.reason(it) } ?: "程序包没有给出网址"}；网页：${p?.let(Http::reason) ?: "里面没有播放器的网址"}")
                }
            }
        }
        val rule = source.content
        if (source.direct) {
            if (Media.isFile(c.url) || sounds(c.url)) return c.url
            return (if (c.vip) null else listen(c.url)) ?: throw RuleException(if (c.vip) "这是付费内容，请到原网站听" else "这一集没有取到音频")
        }
        var page = source.player
        // 规则说的就是浏览器里播放器的网址，直接等它出现
        val found = if (source.player) null else Media.find(read(book, vars, c, next) { s, r ->
            val body = r.body().trim()
            page = body.startsWith("<")
            // 规则没有从抓到的网址里取出东西时，抓到的就是音频
            s.ifBlank { body.takeIf { Media.isLink(it) }.orEmpty() }
        }, c.url)
        return found ?: (if (page && !c.vip && rule["webJs"] == null && rule["sourceRegex"] == null) listen(c.url) else null)
            ?: throw RuleException(if (c.vip) "这是付费内容，请到原网站听" else "这一集没有取到音频")
    }

    /**
     * 播放器放不出来时用：看服务器肯不肯给声音。有的服务器要知道是从哪个网页来的，和浏览器一样如实带上再试。
     * 返回能用的网址；都不行就说明原因
     */
    fun verify(url: String, page: String): String {
        val why = probe(url) ?: return url
        val r = Request.parse(url)
        fun origin(u: String) = Regex("^https?://[^/?#]+", RegexOption.IGNORE_CASE).find(u)?.value?.plus("/")
        for (from in listOfNotNull(origin(page), origin(source.base), page.takeIf { it.startsWith("http", true) }?.substringBefore(",{")).distinct()) {
            val h = r.headers.filterKeys { !it.equals("Referer", true) } + ("Referer" to from)
            val u = r.url + "," + JSONObject().put("headers", JSONObject(h))
            if (probe(u) == null) return u
        }
        throw RuleException("音频服务器（${Rules.host(r.url)}）不肯给这一集：$why" + if (Browser.same(r.url, source.base)) "" else "。音频存在别家的服务器上，多半是链接失效或不让外用，重试没有用，要换书源")
    }

    /** 只要开头两个字节。能给声音返回 null，不能就返回原因；网络不通照常抛出 */
    private fun probe(url: String): String? {
        val r = Request.parse(url, headers).let { it.with(mapOf("Range" to "bytes=0-1")) }.also { it.owner = source.key }
        var type = ""
        try { Http.fetch(r, timeout, true) { _, t -> type = t.lowercase() } } catch (e: HttpException) { return if (e.code == 416) null else e.message }
        return if (type.startsWith("text/") && "mpegurl" !in type || "json" in type) "返回的不是音频" else null
    }

    /** 只看类型，不下载内容 */
    private fun sounds(url: String): Boolean {
        var type = ""
        Http.fetch(Request.parse(url, headers).also { it.owner = source.key }, timeout, true) { _, t -> type = t.lowercase() }
        return type.isNotEmpty() && !type.startsWith("text/") && "json" !in type && "xml" !in type
    }

    /** 网页源码里没有音频时，在看不见的浏览器里打开，等网页自己把网址填进播放器 */
    private fun listen(url: String): String? {
        val q = Request.parse(url, headers).also { it.owner = source.key }
        val p = Browser.load(q, null, Browser.LISTEN, null, maxOf(timeout, 20_000))
        val link = p.html.trim().takeIf { Media.isLink(it) } ?: return null
        if (q.headers.keys.any { it.equals("Referer", true) }) return link
        // 和网页里播放时一样，带上来自哪个网站
        val from = Regex("^https?://[^/?#]+", RegexOption.IGNORE_CASE).find(p.url)?.value ?: return link
        return link + "," + JSONObject().put("headers", JSONObject().put("Referer", "$from/"))
    }

    /** 播放器要用的网址和请求头 */
    fun stream(url: String): Pair<String, Map<String, String>> = Request.parse(url, headers).let { it.owner = source.key; it.url to Http.playerHeaders(it) }

    /** 下载到文件；[stop] 返回 true 时放弃 */
    fun download(url: String, to: java.io.File, stop: () -> Boolean) {
        val r = Request.parse(url, headers).also { it.owner = source.key }
        Http.fetch(r, timeout, true) { s, type ->
            if (Media.isList(r.url) || type.contains("mpegurl", true)) throw RuleException("这一集是分段播放的，不能下载")
            if (type.startsWith("text/", true) || type.contains("json", true)) throw RuleException("下载到的不是音频")
            to.outputStream().use { o -> val b = ByteArray(1 shl 16); while (true) { if (stop()) throw InterruptedException(); val n = s.read(b); if (n < 0) break; o.write(b, 0, n) } }
        }
    }

    private fun read(book: Map<String, Any?>, vars: Map<String, String>, c: WebChapter, next: String?, tidy: (String, Response) -> String): String {
        val rule = source.content
        val chapter = mapOf("title" to c.title, "url" to c.url, "index" to (book["durChapterIndex"] ?: 0), "isVip" to c.vip, "bookUrl" to book["bookUrl"])
        val webJs = rule["webJs"]
        val media = rule["sourceRegex"]?.let { runCatching { Regex(it) }.getOrNull() }
        val v = HashMap(vars)
        val seen = HashSet<String>()
        val out = StringBuilder()
        var url: String? = c.url
        val queue = ArrayDeque<String>()
        var pages = 0
        while (url != null && pages++ < 60) {
            if (!seen.add(url)) { url = queue.removeFirstOrNull(); continue }
            val r = if (webJs == null && media == null && BookSource.BROWSER !in rule) load(url) else Request.parse(url, headers).let { q -> browse(Request(q.url, q.method, q.headers, q.body, q.charset, true, webJs ?: q.js), media) }
            val sc = scope(v, mapOf("src" to r.body(), "book" to book, "chapter" to chapter, "title" to c.title, "nextChapterUrl" to next))
            val x = Rules(r.body(), r.url, sc)
            if (out.isNotEmpty()) out.append('\n')
            out.append(tidy(x.string(rule["content"]), r))
            rule["nextContentUrl"]?.let { n -> x.urls(n).forEach { if (it != next && it !in seen) queue.add(it) } }
            url = queue.removeFirstOrNull()
        }
        var text = out.toString()
        rule["replaceRegex"]?.let { text = Rules(text, c.url, scope(v, mapOf("src" to text, "book" to book, "chapter" to chapter, "title" to c.title, "nextChapterUrl" to next))).string(if (it.startsWith("##") || it.startsWith("@js:") || it.startsWith("<js>")) it else "##$it") }
        return text.trim()
    }

    private fun direction(rule: String) = if (rule.startsWith("-")) true to rule.drop(1) else false to rule.removePrefix("+")
    private fun yes(s: String) = s.trim().let { it.isNotEmpty() && it != "0" && it != "null" && !it.equals("false", true) && it != "否" }
    private fun clean(s: String) = WebText.plain(s).trim().let { if (it == "null") "" else it }

    private companion object { val PUT = Regex("@put:|\\bjava\\.put\\("); val PAGES = Regex("<([^<>]*,[^<>]*)>") }
}

object WebText {
    private val TAG = Regex("<[a-zA-Z/!][^>]*>")
    private val BLOCK = setOf("p", "div", "br", "li", "h1", "h2", "h3", "h4", "tr", "section", "article", "dd", "dt")

    /** 网页片段转纯文本，保留分段 */
    fun plain(s: String): String {
        if ('<' !in s && '&' !in s) return s
        if (!TAG.containsMatchIn(s) && !Regex("&#?\\w+;").containsMatchIn(s)) return s
        val sb = StringBuilder()
        val html = TAG.containsMatchIn(s)
        // 没有标签时换行有意义；有标签时也保留，正文里常见 \n 和 <br> 混用
        val doc = Jsoup.parseBodyFragment(s)
        doc.select("script, style, head, img, svg").remove()
        doc.body().traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) { if (node is TextNode) sb.append(node.wholeText) else if (html && node is Element && node.normalName() in BLOCK) sb.append('\n') }
            override fun tail(node: Node, depth: Int) { if (node is Element && node.normalName() != "br" && node.normalName() in BLOCK) sb.append('\n') }
        })
        return sb.toString().replace('\u00A0', ' ').replace(Regex("[ \\t]*\\n\\s*"), "\n").trim()
    }
}
