package app.tingshu.reader.web

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/** 用全部书源搜同一个词，结果陆续送回主线程 */
class SourceSearch(private val store: SourceStore, private val keys: List<String>, private val word: String, private val onUpdate: (List<WebResult>, SourceSearch) -> Unit) {
    val total = keys.size
    var done = 0; private set
    var failed = 0; private set
    /** 要用户先登录或验证的书源，和要打开的网址 */
    val locked = ArrayList<Pair<BookSource, String>>()
    /** 没有响应的，不算要验证的 */
    val silent get() = failed - locked.size
    val finished get() = done == total
    @Volatile private var cancelled = false
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(24.coerceAtMost(maxOf(1, total)))
    /** 要开浏览器的书源很慢，单独排队，不占别人的位置 */
    private val slow = Executors.newFixedThreadPool(Browser.SLOTS)

    fun start(): SourceSearch {
        for (k in keys) pool.execute {
            val s = if (cancelled) null else runCatching { store.get(k) }.getOrNull()
            if (s?.browserSearch == true) runCatching { slow.execute { run(s) } }.onFailure { report(null) } else run(s)
        }
        pool.shutdown()
        return this
    }

    private val started = System.currentTimeMillis()

    private fun run(s: BookSource?) = report(if (cancelled || s == null || s.browserSearch && System.currentTimeMillis() - started > PATIENCE) null else runCatching { SourceClient(s, 12_000).search(word) }.getOrElse { e -> if (e is VerifyException) main.post { if (!cancelled) locked.add(s to e.url) }; null })

    private fun report(found: List<WebResult>?) { main.post {
        if (cancelled) return@post
        done++
        if (found == null) failed++
        if (finished) slow.shutdown()
        onUpdate(found.orEmpty(), this)
    } }

    fun cancel() { cancelled = true; pool.shutdownNow(); slow.shutdownNow() }

    /** 开浏览器的书源排队超过这个时间就不等了 */
    private companion object { const val PATIENCE = 90_000L }
}
