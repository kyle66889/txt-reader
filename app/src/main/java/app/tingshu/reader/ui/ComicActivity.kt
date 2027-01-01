package app.tingshu.reader.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.web.HttpException
import app.tingshu.reader.web.RuleException
import app.tingshu.reader.web.VerifyException
import app.tingshu.reader.web.WebBook
import java.io.File
import java.util.concurrent.Executors

/** 看漫画 */
class ComicActivity : Activity(), ComicView.Host {
    private val store by lazy { BookStore.get(this) }
    private val prefs by lazy { Prefs.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(2)
    private lateinit var book: WebBook
    private lateinit var view: ComicView
    /** 正在取的章 */
    private val fetching = HashSet<Int>()
    private var generation = 0
    private var switcher: SourceSwitcher? = null
    /** 还没打开成功时，要去的位置 */
    private var target = 0 to 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_comic)
        view = findViewById(R.id.comic)
        edgeToEdge { b ->
            findViewById<View>(R.id.top_bar).setPadding(b.side, b.top, b.side, 0)
            findViewById<View>(R.id.menu).setPadding(b.side, 0, b.side, b.bottom)
            findViewById<View>(R.id.toc).setPadding(b.side, b.top, 0, b.bottom)
            findViewById<View>(R.id.badge).let { (it.layoutParams as FrameLayout.LayoutParams).bottomMargin = b.bottom + (8 * resources.displayMetrics.density).toInt(); it.requestLayout() }
        }
        setDarkBars(true)
        book = intent.getStringExtra("book")?.let { store.open(it) } as? WebBook ?: run { toast("这本漫画打不开了"); finish(); return }
        view.host = this
        view.mode = ComicView.Mode.entries[prefs.comicMode]
        fun click(id: Int, f: () -> Unit) = findViewById<View>(id).setOnClickListener { f() }
        findViewById<TextView>(R.id.book_title).text = book.meta.title
        click(R.id.back) { finish() }
        click(R.id.scrim) { show(0) }
        click(R.id.source) {
            show(0)
            switcher = SourceSwitcher(this, book, { chapter to 0 }) { c, _ -> reopen(c) }.also { it.open() }
        }
        click(R.id.prev_chapter) { open(chapter - 1, 0) }
        click(R.id.next_chapter) { open(chapter + 1, 0) }
        click(R.id.btn_toc) { show(R.id.toc) }
        click(R.id.btn_mode) {
            val modes = ComicView.Mode.entries
            val m = modes[(view.mode.ordinal + 1) % modes.size]
            prefs.comicMode = m.ordinal; view.mode = m; dress(); toast(m.label)
        }
        click(R.id.btn_dim) { prefs.comicDim = (prefs.comicDim + 1) % 3; dress() }
        click(R.id.retry) { open(target.first, target.second) }
        findViewById<SeekBar>(R.id.page_seek).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { if (user) findViewById<TextView>(R.id.chapter_label).text = label(v) }
            override fun onStartTrackingTouch(s: SeekBar) = Unit
            override fun onStopTrackingTouch(s: SeekBar) { view.go(chapter, s.progress) }
        })
        findViewById<TextView>(R.id.toc_title).text = book.meta.title
        findViewById<ListView>(R.id.toc_list).setOnItemClickListener { _, _, i, _ -> show(0); open(i, 0) }
        show(0); dress()
        val p = store.progress(book.meta.id)
        open(p?.chapter ?: 0, p?.offset ?: 0)
    }

    private fun reopen(c: Int) {
        book = store.open(book.meta.id) as? WebBook ?: return finish()
        open(c, 0)
    }

    private val chapter get() = view.current?.chapter ?: target.first

    private fun dress() {
        findViewById<TextView>(R.id.btn_mode_text).text = view.mode.label
        findViewById<TextView>(R.id.btn_dim_text).text = listOf("亮度正常", "调暗一些", "调得更暗")[prefs.comicDim]
        findViewById<View>(R.id.dim).apply { visibility = if (prefs.comicDim > 0) View.VISIBLE else View.GONE; setBackgroundColor(if (prefs.comicDim == 2) 0xA0000000.toInt() else 0x60000000) }
    }

    // ---- 章节 ----

    /** 位置：第几张 × 10000 + 这一张看到万分之几 */
    private fun open(c: Int, at: Int) {
        if (c !in book.chapters.indices) { toast(if (c < 0) "已经是第一章" else "已经是最后一章"); return }
        generation++; fetching.clear(); failed.clear(); synchronized(renewed) { renewed.clear() }
        target = c to at
        view.reset(emptyList(), 0, 0f); view.visibility = View.INVISIBLE
        message("正在打开…", false)
        fetch(c) { list ->
            view.visibility = View.VISIBLE; message(null, false)
            view.reset(list, (at / SCALE).coerceAtMost(list.size - 1), at % SCALE / SCALE.toFloat())
            ended()
            store.saveProgress(book.meta.id, c, at, percent(c, at / SCALE, list.size))
        }
    }

    private fun fetch(c: Int, done: (List<ComicView.Page>) -> Unit) {
        if (!fetching.add(c)) return
        val g = generation; val b = book
        io.execute {
            val got = runCatching { b.pictures(c).let { l -> l.mapIndexed { i, u -> ComicView.Page(c, i, l.size, b.chapters[c].title, u) } } }
            main.post {
                if (isDestroyed || g != generation) return@post
                fetching.remove(c)
                got.onSuccess(done).onFailure { e ->
                    if (view.visibility == View.VISIBLE) { failed.add(c); if (view.last == c - 1) view.footer = "下一章没有取到，点菜单里的“下一章”重试"; return@onFailure }
                    message((e as? RuleException)?.message ?: (e as? HttpException)?.message ?: "网站没有响应，请检查网络", true)
                    if (e is VerifyException) sourceFailed(e, b.source, "没有打开", "可以换一个书源试试。")
                }
            }
        }
    }
    /** 自动接不上的章，不反复去取 */
    private val failed = HashSet<Int>()

    private fun message(s: String?, retry: Boolean) {
        findViewById<View>(R.id.message).visibility = if (s == null) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.message_text).text = s.orEmpty()
        badge()
        findViewById<View>(R.id.retry).visibility = if (retry) View.VISIBLE else View.GONE
    }

    private fun ended() { view.footer = if (view.last == book.chapters.size - 1) "已经看到最后一章" else null }

    override fun onEdge(direction: Int) {
        val c = (if (direction > 0) view.last?.plus(1) else view.first?.minus(1)) ?: return
        if (c !in book.chapters.indices || c in failed) return
        fetch(c) { l -> if (direction > 0) { if (view.last == c - 1) { view.append(l); ended() } } else if (view.first == c + 1) view.prepend(l) }
    }

    override fun onLimit(direction: Int) {
        val c = (if (direction > 0) view.last?.plus(1) else view.first?.minus(1)) ?: return
        toast(if (c < 0) "已经是第一章" else if (c >= book.chapters.size) "已经是最后一章" else if (c in failed) "这一章没有取到，请点菜单里的“${if (direction > 0) "下一章" else "上一章"}”重试" else "正在取…")
    }

    /** 图片网址过期时，重新取一次这一章再试 */
    override fun picture(p: ComicView.Page): File = try { book.picture(p.url) } catch (e: HttpException) {
        if (e.code !in listOf(401, 403, 404, 410)) throw e
        val l = synchronized(renewed) { renewed.getOrPut(p.chapter) { book.forget(p.chapter); book.pictures(p.chapter) } }
        // 新网址也不行：这次算失败，点重试时再取一次
        if (l.size != p.count || l[p.index] == p.url) { synchronized(renewed) { renewed.remove(p.chapter) }; throw e }
        p.url = l[p.index]
        book.picture(p.url)
    }
    private val renewed = HashMap<Int, List<String>>()

    // ---- 菜单 ----

    private fun label(i: Int) = view.current?.let { "${it.title} · ${i + 1}/${it.count}" }.orEmpty()

    override fun onMoved() {
        val p = view.current ?: return
        if (p !== saved) save() // 每换一张就存，应用被系统结束也不丢
        findViewById<TextView>(R.id.badge).text = "${p.index + 1}/${p.count}"
        if (findViewById<View>(R.id.menu).visibility != View.VISIBLE) return
        findViewById<TextView>(R.id.chapter_label).text = label(p.index)
        findViewById<SeekBar>(R.id.page_seek).apply { max = p.count - 1; if (!isPressed) progress = p.index }
    }

    override fun onMenu() = show(R.id.menu)

    /** 看的时候收起状态栏和导航栏，打开菜单时再出来 */
    private fun bars(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.run {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) show(WindowInsets.Type.systemBars()) else hide(WindowInsets.Type.systemBars())
        } else @Suppress("DEPRECATION") window.decorView.run {
            val full = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            systemUiVisibility = if (on) systemUiVisibility and full.inv() else systemUiVisibility or full
        }
    }

    private fun badge() { findViewById<View>(R.id.badge).visibility = if (view.visibility == View.VISIBLE && findViewById<View>(R.id.scrim).visibility != View.VISIBLE) View.VISIBLE else View.GONE }

    private fun show(what: Int) {
        for (id in intArrayOf(R.id.scrim, R.id.top_bar, R.id.menu, R.id.toc)) findViewById<View>(id).visibility = if (what != 0 && id == R.id.scrim || what == id || what == R.id.menu && id == R.id.top_bar) View.VISIBLE else View.GONE
        bars(what != 0)
        badge(); if (what == R.id.menu) onMoved()
        if (what == R.id.toc) findViewById<TextView>(R.id.toc_count).text = "共 ${book.chapters.size} 话"
        if (what == R.id.toc) findViewById<ListView>(R.id.toc_list).apply {
            val now = chapter
            adapter = object : ArrayAdapter<String>(this@ComicActivity, R.layout.item_chapter, book.chapters.map { it.title }) {
                override fun getView(i: Int, v: View?, parent: ViewGroup) = (super.getView(i, v, parent) as TextView).apply { setTextColor(if (i == now) getColor(R.color.brand) else 0xFFD5D3CF.toInt()) }
            }
            setSelection((now - 4).coerceAtLeast(0))
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() { if (findViewById<View>(R.id.scrim).visibility == View.VISIBLE) show(0) else super.onBackPressed() }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean = when (code) {
        KeyEvent.KEYCODE_VOLUME_DOWN -> { view.turn(1); true }
        KeyEvent.KEYCODE_VOLUME_UP -> { view.turn(-1); true }
        else -> super.onKeyDown(code, e)
    }
    override fun onKeyUp(code: Int, e: KeyEvent) = code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || super.onKeyUp(code, e)

    /** 看漫画时不熄屏；十分钟没碰手机就不再拦着 */
    private val sleep = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    override fun onUserInteraction() { super.onUserInteraction(); window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); main.removeCallbacks(sleep); main.postDelayed(sleep, 10 * 60_000L) }

    override fun onResume() { super.onResume(); onUserInteraction() }

    override fun onPause() {
        super.onPause()
        save()
    }

    private var saved: ComicView.Page? = null
    private fun save() {
        if (view.visibility != View.VISIBLE) return
        saved = view.current
        view.place?.let { (p, f) -> store.saveProgress(book.meta.id, p.chapter, p.index * SCALE + (f * (SCALE - 1)).toInt(), percent(p.chapter, view.current?.index ?: p.index, p.count)) }
    }

    private fun percent(c: Int, i: Int, n: Int) = book.percent(c, (i + 1f) / n.coerceAtLeast(1))

    override fun onDestroy() {
        super.onDestroy()
        switcher?.close()
        if (::view.isInitialized) view.close()
        main.removeCallbacksAndMessages(null)
        val app = applicationContext
        io.execute { WebBook.trim(app) }
        io.shutdown()
    }

    companion object {
        internal const val SCALE = 10_000
        fun intent(c: Context, id: String): Intent = Intent(c, ComicActivity::class.java).putExtra("book", id)
    }
}
