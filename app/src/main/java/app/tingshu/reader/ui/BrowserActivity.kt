package app.tingshu.reader.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import app.tingshu.reader.R
import app.tingshu.reader.web.*

/** 打开书源的原网站，由用户自己登录或完成验证。应用只在之后访问这个网站时带上它的 cookie */
class BrowserActivity : Activity() {
    private var web: WebView? = null
    private val visited = LinkedHashSet<String>()
    private val owner get() = intent.getStringExtra("owner").orEmpty()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_browser)
        edgeToEdge { b -> findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0); findViewById<View>(R.id.web).setPadding(b.side, 0, b.side, b.bottom) }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.done).setOnClickListener {
            web?.url?.let { if (it.startsWith("http", true)) visited.add(it) } // 网站换了域名时，以最后停下的为准
            visited.forEach { Browser.remember(it, owner) }; setResult(RESULT_OK); finish()
        }
        val url = intent.getStringExtra("url").orEmpty().substringBefore(",{").trim()
        findViewById<TextView>(R.id.title).text = intent.getStringExtra("title")
        if (!url.startsWith("http", true)) { toast("这个书源没有可以打开的网址"); finish(); return }
        Browser.init(this)
        val w = try { WebView(this) } catch (e: Exception) { toast("手机上没有可用的 WebView"); finish(); return }
        web = w
        // 标识要和以后取内容时一致，否则网站不认
        Browser.configure(w, intent.getStringExtra("agent") ?: Http.AGENT).apply { useWideViewPort = true; loadWithOverviewMode = true; builtInZoomControls = true; displayZoomControls = false }
        w.webChromeClient = object : WebChromeClient() {}
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = !(r.url.scheme.equals("http", true) || r.url.scheme.equals("https", true)) // 不跳去别的应用
            override fun onPageStarted(v: WebView, u: String?, icon: android.graphics.Bitmap?) { shown(u) }
            override fun onPageFinished(v: WebView, u: String?) { shown(u) }
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail?): Boolean { toast("网页崩溃了"); finish(); return true }
        }
        findViewById<FrameLayout>(R.id.web).addView(w)
        visited.add(url)
        shown(url)
        w.loadUrl(url)
    }

    private fun shown(u: String?) {
        if (u == null || !u.startsWith("http", true)) return
        // 只记书源自己的网站，中途跳去的第三方登录页不算
        if (Browser.same(u, visited.first())) { visited.add(u); Browser.keep(u, owner) } else Browser.keep(u, Browser.NOBODY)
        findViewById<TextView>(R.id.address).text = Rules.host(u)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web?.canGoBack() == true) web!!.goBack() else @Suppress("DEPRECATION") super.onBackPressed() }

    override fun onDestroy() { web?.run { (parent as? android.view.ViewGroup)?.removeView(this); destroy() }; web = null; super.onDestroy() }

    companion object {
        fun intent(c: Context, url: String, s: BookSource, title: String = "") = Intent(c, BrowserActivity::class.java).putExtra("url", url).putExtra("title", title.ifBlank { s.name }).putExtra("owner", s.key)
            .putExtra("agent", runCatching { SourceClient(s).agent }.getOrDefault(Http.AGENT))
    }
}
