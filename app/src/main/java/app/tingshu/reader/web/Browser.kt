package app.tingshu.reader.web

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.*
import org.json.JSONTokener
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** 网站要求登录或人机验证。用户在 [app.tingshu.reader.ui.BrowserActivity] 里自己完成后再试 */
class VerifyException(val url: String) : RuleException("这个网站要先登录或验证")

/**
 * 用看不见的 WebView 打开网页：有些网站的内容由网页脚本生成，直接下载拿不到。
 * 用户在应用内浏览器里登录或验证过的网站，cookie 也从这里取。
 */
object Browser {
    class Page(val url: String, val html: String)

    /**
     * 听书网站大多由网页脚本向服务器要到音频网址，再填进播放器，所以要反复看，直到播放器里有网址为止。
     * 播放器也可能在同一网站的内嵌网页里
     */
    const val LISTEN = """(function(){function f(d){var t=['audio','video'];for(var k=0;k<2;k++){var l=d.querySelectorAll(t[k]+','+t[k]+' source');for(var i=0;i<l.length;i++){var s=l[i].currentSrc||l[i].src||'';if(/^https?:/i.test(s)&&s.split('#')[0]!==d.location.href.split('#')[0])return s}}var w=d.querySelectorAll('iframe');for(var j=0;j<w.length;j++){try{var r=f(w[j].contentDocument);if(r)return r}catch(e){}}return ''}return f(document)})()"""
    private val NOTICE = Regex("[本该此章集需请要].{0,10}(?:收费|付费|购买)|登录后|过快|过于频繁|(?:无法|不能)(?:播放|收听)|已?下架|版权(?:原因|问题|限制|方)")

    /** 网页上说明为什么不能听的那句话 */
    internal fun notice(text: String): String? = text.lineSequence().map { it.trim() }.firstOrNull { it.length in 4..60 && NOTICE.containsMatchIn(it) }

    /** 每个 WebView 都很占内存，搜索时同时最多开三个 */
    const val SLOTS = 3
    /** 多留一个给正在读的书 */
    private val slots = Semaphore(SLOTS + 1)
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val trusted: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val seeded: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private fun prefs(c: Context) = c.getSharedPreferences("browser", Context.MODE_PRIVATE)

    /** 测试时换成假的浏览器 */
    @Volatile internal var engine: ((Request, String?, String?, Regex?, Int) -> Page)? = null

    fun init(context: Context) {
        if (app === context.applicationContext) return
        app = context.applicationContext
        SourceData.init(app!!)
        Plugins.init(app!!)
        trusted.clear(); seeded.clear()
        trusted.addAll(prefs(app!!).getStringSet("hosts", emptySet())!!)
    }

    // ---- 登录、验证 ----

    /** 登录状态按整个网站算，子域名也在内 */
    internal fun site(url: String): String {
        val h = Rules.host(url).lowercase()
        val p = h.split('.')
        if (p.size < 3 || p.all { it.toIntOrNull() != null }) return h
        return p.takeLast(if (p.last().length == 2 && p[p.size - 2] in setOf("com", "net", "org", "gov", "edu", "co")) 3 else 2).joinToString(".")
    }
    fun same(a: String, b: String) = site(a) == site(b)
    private fun entry(url: String, owner: String) = "${site(url)}\n$owner"
    private fun known(url: String) = site(url).let { s -> s.isNotEmpty() && synchronized(trusted) { trusted.any { it.substringBefore('\n') == s } } }

    /** 用户为这个书源打开过这个网站 */
    fun visited(url: String, owner: String) = entry(url, owner) in trusted

    /** 用户在这里的登录状态是给别的书源用的，这个书源的脚本既不能读，也不能带着它访问 */
    fun locked(url: String, owner: String) = known(url) && !visited(url, owner)

    /** 用户在应用内浏览器里为书源 [owner] 打开过这个网站：以后这个书源请求它时带上那里的 cookie */
    fun remember(url: String, owner: String) {
        if (site(url).isEmpty()) return
        keep(url, owner)
        copyCookies(url)
        runCatching { CookieManager.getInstance().flush() }
    }

    /** 用户一打开网站就先锁上，中途退出也不会让别的书源用到登录状态 */
    fun keep(url: String, owner: String) { if (site(url).isNotEmpty() && trusted.add(entry(url, owner))) save() }
    private fun save() { app?.let { prefs(it).edit().putStringSet("hosts", synchronized(trusted) { HashSet(trusted) }).apply() } }

    /** 书源的登录表单访问过 [url]：得到的 cookie 存进浏览器，以后只给这个书源用 */
    internal fun adopt(url: String, owner: String) {
        if (locked(url, owner) || site(url).isEmpty()) return
        val own = Http.cookies(url).ifEmpty { return }
        keep(url, owner)
        runCatching { CookieManager.getInstance().run { own.forEach { setCookie(url, "${it.name}=${it.value}; Path=/; Max-Age=31536000") }; flush() } }
    }

    /** 退出一个网站的登录 */
    internal fun forget(url: String) {
        val names = Http.siteCookies(url).keys + runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty().split(";").map { it.substringBefore("=").trim() }.filter { it.isNotEmpty() }
        val site = site(url)
        runCatching { CookieManager.getInstance().run { for (h in setOf(Rules.host(url), site, "www.$site", "m.$site")) for (n in names) { setCookie("https://$h/", "$n=; Path=/; Max-Age=0"); setCookie("https://$h/", "$n=; Domain=$site; Path=/; Max-Age=0") }; flush() } }
        Http.clearSiteCookies(url)
    }

    /** 中途经过的第三方登录页：哪个书源都不能用 */
    const val NOBODY = "-"

    val hasLogins get() = trusted.isNotEmpty() || SourceData.hasLogins
    /** 退出所有网站的登录 */
    fun clearLogins() {
        runCatching { CookieManager.getInstance().run { removeAllCookies(null); flush() }; WebStorage.getInstance().deleteAllData() }
        Http.clearAllCookies(); SourceData.clearLogins()
        trusted.clear(); seeded.clear(); save()
    }

    /** 应用重启后第一次访问登录过的网站时，把保存的 cookie 取回来 */
    internal fun seed(url: String) { if (known(url) && seeded.add(Rules.host(url))) copyCookies(url) }

    private fun copyCookies(url: String) { runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.let { Http.setCookies(url, it) } }

    // ---- 打开网页 ----

    /** 打开网页并返回脚本执行完之后的内容。[js] 的结果不为空时才算完成；[source] 不为空时返回匹配到的资源网址 */
    fun load(r: Request, html: String? = null, js: String? = null, source: Regex? = null, timeout: Int = 15_000): Page {
        if (r.url.isNotEmpty() && !r.url.startsWith("http://", true) && !r.url.startsWith("https://", true)) throw IOException("网址不正确：${r.url.take(80)}")
        if (locked(r.url, r.owner)) throw VerifyException(r.url)
        engine?.let { return it(r, html, js, source, timeout) }
        val c = app ?: throw IOException("浏览器还没有准备好")
        check(Looper.myLooper() != Looper.getMainLooper())
        if (!slots.tryAcquire(60, TimeUnit.SECONDS)) throw IOException("同时打开的网页太多")
        val job = Job(c, r, html, js, source)
        try {
            main.post { job.start() }
            job.begun.await(20, TimeUnit.SECONDS) // 第一次启动 WebView 要几秒，不算在打开网页的时间里
            // 到点还没完成时，用已经显示出来的内容
            if (!job.done.await(timeout.coerceAtLeast(10_000).toLong(), TimeUnit.MILLISECONDS)) { main.post { job.settle() }; job.done.await(3, TimeUnit.SECONDS) }
            job.error?.let { throw it }
            val p = job.page ?: throw IOException("网页没有响应")
            if (challenge(p.html)) throw VerifyException(p.url)
            copyCookies(p.url)
            return p
        } finally { main.post { job.close() }; slots.release() }
    }

    /** 常见的人机验证页面 */
    fun challenge(html: String) = html.length < 60_000 && ("cf-chl" in html || "challenges.cloudflare.com" in html && "Just a moment" in html || "_cf_chl_opt" in html)

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(w: WebView, agent: String) = w.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        userAgentString = agent
        // 网页碰不到手机里的文件
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    }

    fun agent(headers: Map<String, String>) = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: Http.AGENT

    private class Job(val context: Context, val r: Request, val html: String?, val js: String?, val source: Regex?) {
        val begun = CountDownLatch(1)
        val done = CountDownLatch(1)
        @Volatile var page: Page? = null
        @Volatile var error: Exception? = null
        private var view: WebView? = null
        private var polling = false
        private val listening = js == LISTEN
        private var length = -1
        private var closed = false

        fun start() {
            try {
                val w = WebView(context).also { view = it }
                configure(w, agent(r.headers)).blockNetworkImage = true
                w.layout(0, 0, 1080, 1920)
                w.webChromeClient = object : WebChromeClient() {
                    override fun onJsAlert(v: WebView, u: String?, m: String?, res: JsResult) = true.also { res.cancel() }
                    override fun onJsConfirm(v: WebView, u: String?, m: String?, res: JsResult) = true.also { res.cancel() }
                    override fun onJsPrompt(v: WebView, u: String?, m: String?, d: String?, res: JsPromptResult) = true.also { res.cancel() }
                }
                w.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, q: WebResourceRequest) = !web(q.url)
                    override fun onPageFinished(v: WebView, url: String?) { if (!polling) { polling = true; main.postDelayed({ poll() }, 500) } }
                    override fun onReceivedError(v: WebView, q: WebResourceRequest, e: WebResourceError) { if (q.isForMainFrame) fail(IOException("网页打不开")) }
                    override fun onReceivedSslError(v: WebView, h: SslErrorHandler, e: android.net.http.SslError?) { h.cancel(); fail(javax.net.ssl.SSLException("安全证书有问题")) }
                    override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail?): Boolean { fail(IOException("网页崩溃了")); close(); return true }
                    override fun shouldInterceptRequest(v: WebView, q: WebResourceRequest): WebResourceResponse? {
                        val u = q.url.toString()
                        if (page == null && (source?.containsMatchIn(u) ?: (listening && Media.isFile(u)))) finish(Page(r.url, u))
                        return null
                    }
                }
                if (r.url.isNotEmpty()) Http.cookies(r.url).forEach { c -> CookieManager.getInstance().setCookie(r.url, "${c.name}=${c.value}; Path=/") }
                val headers = r.headers.filterKeys { !it.equals("User-Agent", true) && !it.equals("Cookie", true) }
                if (html != null) w.loadDataWithBaseURL(r.url.ifEmpty { null }, html, "text/html", "UTF-8", null)
                else if (r.method == "POST") w.postUrl(r.url, r.bodyBytes() ?: ByteArray(0)) else w.loadUrl(r.url, headers)
                // 广告脚本可能一直打不开，不等网页全部加载完
                if (listening) { polling = true; main.postDelayed({ poll() }, 500) }
            } catch (e: Throwable) { fail(IOException("手机上没有可用的 WebView")) } // 个别手机停用了系统 WebView
            begun.countDown()
        }

        private fun web(u: Uri) = u.scheme.equals("http", true) || u.scheme.equals("https", true)
        private fun finish(p: Page) { if (page == null && error == null) { page = p; done.countDown() } }
        private fun fail(e: Exception) { if (page == null && error == null) { error = e; done.countDown() } }

        private fun read(then: (String) -> Unit) {
            val w = view ?: return
            // 网页自己跳到了别的书源登录过的网站
            w.url?.let { if (locked(it, r.owner)) return fail(VerifyException(it)) }
            w.evaluateJavascript(js ?: "document.documentElement.outerHTML") { s ->
                then(runCatching { JSONTokener(s).nextValue() }.getOrNull()?.takeIf { it != org.json.JSONObject.NULL }?.toString().orEmpty())
            }
        }

        /** 网页脚本可能还在往页面里填内容，等它不再变化 */
        private fun poll() {
            if (closed || done.count == 0L) return
            read { s ->
                val stable = if (js != null) s.isNotBlank() else s.length > 100 && s.length == length && !challenge(s)
                length = s.length
                if (stable && source == null) finish(Page(view?.url ?: r.url, s)) else main.postDelayed({ poll() }, 500)
            }
        }

        fun settle() { if (listening) explain() else if (!closed && source == null) read { s -> if (s.length > 100 || js != null && s.isNotBlank()) finish(Page(view?.url ?: r.url, s)) else fail(java.net.SocketTimeoutException("网页没有响应")) } else fail(java.net.SocketTimeoutException("网页没有响应")) }

        private fun explain() {
            val w = view ?: return fail(java.net.SocketTimeoutException("网页没有响应"))
            w.evaluateJavascript("document.body?document.body.innerText:''") { s ->
                val text = runCatching { JSONTokener(s).nextValue() }.getOrNull() as? String
                val why = notice(text.orEmpty())
                if (why != null) fail(RuleException("网站提示：$why")) else if (text.isNullOrBlank()) fail(java.net.SocketTimeoutException("网页没有响应")) else finish(Page(w.url ?: r.url, ""))
            }
        }

        fun close() { closed = true; view?.run { stopLoading(); destroy() }; view = null }
    }
}
