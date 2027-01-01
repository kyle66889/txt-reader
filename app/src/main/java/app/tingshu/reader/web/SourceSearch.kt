package app.tingshu.reader.web

import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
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
    /** 用户中途停止 */
    var stopped = false; private set
    val finished get() = stopped || done == total
    @Volatile private var cancelled = false
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(THREADS.coerceAtMost(maxOf(1, total)))
    /** 要开浏览器的书源很慢，单独排队，不占别人的位置 */
    private val slow = Executors.newFixedThreadPool(Browser.SLOTS)
    private val started = System.currentTimeMillis()
    private val times = ConcurrentHashMap<String, Long>()
    private val flaky by lazy { store.flaky() }

    fun start(): SourceSearch {
        for (k in keys) pool.execute {
            val s = if (cancelled) null else runCatching { store.get(k) }.getOrNull()
            if (s?.browserSearch == true) runCatching { slow.execute { run(s) } }.onFailure { report(null) } else run(s)
        }
        pool.shutdown()
        return this
    }

    private fun run(s: BookSource?) {
        if (cancelled || s == null || s.browserSearch && System.currentTimeMillis() - started > PATIENCE) return report(null)
        val t = System.currentTimeMillis()
        // 老是连不上的书源少等一会儿
        val got = runCatching { SourceClient(s, if (s.key in flaky) 5_000 else 12_000).search(word) }
        val e = got.exceptionOrNull()
        // 被停止打断的不算它的错
        if (!cancelled) times[s.key] = if (e is IOException && e !is HttpException) -1 else System.currentTimeMillis() - t
        report(got.getOrNull(), (e as? VerifyException)?.let { s to it.url })
    }

    private fun report(found: List<WebResult>?, verify: Pair<BookSource, String>? = null) { main.post {
        if (cancelled) return@post
        done++
        if (found == null) failed++
        verify?.let { locked.add(it) }
        if (finished) { slow.shutdown(); save() }
        onUpdate(found.orEmpty(), this)
    } }

    private fun save() { val t = HashMap(times); Thread { runCatching { store.record(t) } }.start() }

    /** 不再等剩下的书源，已经找到的留着 */
    fun stop() { if (finished || cancelled) return; stopped = true; cancel(); save(); onUpdate(emptyList(), this) }

    fun cancel() { cancelled = true; pool.shutdownNow(); slow.shutdownNow() }

    private companion object {
        const val THREADS = 32
        /** 开浏览器的书源排队超过这个时间就不等了 */
        const val PATIENCE = 90_000L
    }
}
