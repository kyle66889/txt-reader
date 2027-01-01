package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.web.*
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 用导入的书源在网上搜书 */
class SearchActivity : Activity() {
    /** 书名和作者都相同的，合并成一条，点开再选书源 */
    private class Hit(val first: WebResult, val key: String) { val all = arrayListOf(first); var author = first.author; var good = false; var rank = 0 }

    private var kind = Kind.NOVEL
    private val main = Handler(Looper.getMainLooper())
    private val hits = ArrayList<Hit>()
    private val byName = HashMap<String, ArrayList<Hit>>()
    private var stale = false
    private var shown: List<Hit> = emptyList()
    private var word = ""
    /** 书名、作者都对不上的，先收起来 */
    private var rest: List<Hit> = emptyList()
    private var showAll = false
    private var searching: SourceSearch? = null
    private val io = Executors.newCachedThreadPool()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_search)
        edgeToEdge { b ->
            findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0)
            findViewById<View>(R.id.results).setPadding(b.side, 0, b.side, b.bottom)
        }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        kind = Kind.entries.getOrElse(intent.getIntExtra("kind", 0)) { Kind.NOVEL }
        for ((i, k) in Kind.entries.withIndex()) findViewById<LinearLayout>(R.id.kinds).addView(TextView(this).apply {
            text = k.label; textSize = 14f; gravity = android.view.Gravity.CENTER
            val dp = resources.displayMetrics.density
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            setOnClickListener { if (kind != k) { kind = k; dress(); again() } }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * resources.displayMetrics.density).toInt()).apply { if (i > 0) marginStart = (8 * resources.displayMetrics.density).toInt() })
        dress()
        findViewById<View>(R.id.sources).setOnClickListener { startActivity(Intent(this, SourcesActivity::class.java)) }
        findViewById<View>(R.id.library).setOnClickListener { startActivity(LibraryActivity.intent(this, findViewById<EditText>(R.id.query).text.toString().trim())) }
        findViewById<View>(R.id.go).setOnClickListener { searching?.takeIf { !it.finished }?.stop() ?: search() }
        findViewById<View>(R.id.status).setOnClickListener { unlock() }
        findViewById<EditText>(R.id.query).setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) search(); true }
        findViewById<ListView>(R.id.results).apply { adapter = this@SearchActivity.adapter; setOnItemClickListener { _, _, i, _ -> rows.getOrNull(i)?.let { h -> choose(h) } ?: run { showAll = true; this@SearchActivity.adapter.notifyDataSetChanged() } } }
    }

    override fun onResume() { super.onResume(); if (word.isEmpty()) idle() }
    override fun onDestroy() { searching?.cancel(); main.removeCallbacksAndMessages(null); io.shutdownNow(); super.onDestroy() }

    private fun dress() {
        val kinds = findViewById<LinearLayout>(R.id.kinds)
        Kind.entries.forEachIndexed { i, k -> (kinds.getChildAt(i) as TextView).apply {
            isSelected = k == kind
            setTextColor(if (isSelected) android.graphics.Color.WHITE else getColor(R.color.ink)); setBackgroundResource(if (isSelected) R.drawable.btn_primary else R.drawable.btn_secondary)
        } }
        findViewById<View>(R.id.library).visibility = if (kind == Kind.NOVEL) View.VISIBLE else View.GONE
        findViewById<EditText>(R.id.query).hint = when (kind) { Kind.NOVEL -> "书名或作者"; Kind.COMIC -> "漫画名"; Kind.AUDIO -> "有声书名或主播" }
    }

    /** 换了类型：搜过的词接着在新类型里搜 */
    private fun again() {
        searching?.cancel(); searching = null
        hits.clear(); byName.clear(); shown = emptyList(); rest = emptyList(); word = ""; findViewById<TextView>(R.id.go).text = "搜索"
        adapter.notifyDataSetChanged()
        if (findViewById<EditText>(R.id.query).text.isNotBlank() && SourceStore.get(this).searchable(kind).isNotEmpty()) search() else idle()
    }

    private fun status(s: String) { findViewById<TextView>(R.id.status).text = s }

    private fun idle() {
        val n = SourceStore.get(this).searchable(kind).size
        status(if (n == 0) "还没有${if (kind == Kind.NOVEL) "" else kind.label + "的"}书源，先点“管理书源”导入" else "可用书源 $n 个")
    }

    private fun search() {
        val q = findViewById<EditText>(R.id.query)
        val key = q.text.toString().trim()
        if (key.isEmpty()) return
        val store = SourceStore.get(this)
        val sources = store.searchable(kind)
        if (sources.isEmpty()) { startActivity(Intent(this, SourcesActivity::class.java)); return }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(q.windowToken, 0)
        q.clearFocus()
        searching?.cancel()
        word = key
        hits.clear(); byName.clear(); shown = emptyList(); showAll = false; refresh()
        findViewById<ListView>(R.id.results).setSelection(0)
        findViewById<TextView>(R.id.go).text = "停止"
        status("正在搜索 0/${sources.size}")
        searching = SourceSearch(store, sources, key) { found, p ->
            if (found.isNotEmpty()) add(found)
            if (p.finished) { main.removeCallbacks(redraw); redraw.run(); findViewById<TextView>(R.id.go).text = "搜索" }
            val n = shown.size
            val done = if (p.stopped) "已停止 · " else ""
            status(if (!p.finished) "正在搜索 ${p.done}/${p.total} · 找到 $n 本"
                else if (hits.isEmpty() && p.locked.isEmpty()) done + (if (p.failed == p.done && !p.stopped) "书源都没有响应，请检查网络或书源" else "没有找到")
                else done + "找到 $n 本" + (if (p.silent > 0) " · ${p.silent} 个书源没有响应" else "") + if (p.locked.isNotEmpty()) " · ${p.locked.size} 个要验证，点这里" else "")
        }.start()
    }

    /** 逐个去原网站登录或验证，回来后重新搜 */
    private fun unlock() {
        val l = searching?.takeIf { it.finished }?.locked?.ifEmpty { null } ?: return
        AlertDialog.Builder(this).setTitle("要登录或验证的书源").setItems(l.map { it.first.name }.toTypedArray()) { _, i ->
            val (s, url) = l[i]
            @Suppress("DEPRECATION") startActivityForResult(BrowserActivity.intent(this, url, s), VERIFY)
        }.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(q: Int, r: Int, d: Intent?) { @Suppress("DEPRECATION") super.onActivityResult(q, r, d); if (q == VERIFY && r == RESULT_OK) search() }

    private fun add(list: List<WebResult>) {
        val w = Tidy.key(word)
        for (r in list) {
            val name = Tidy.key(r.name).ifEmpty { r.name }
            val author = Tidy.key(r.author)
            val same = byName.getOrPut(name) { ArrayList() }
            // 有的书源不写作者，并到同名的那一本里
            var h = same.firstOrNull { Tidy.key(it.author) == author } ?: if (author.isEmpty()) same.firstOrNull() else same.firstOrNull { it.author.isEmpty() }
            if (h == null) { h = Hit(r, name); same.add(h); hits.add(h) }
            else if (h.all.none { it.source.key == r.source.key && it.bookUrl == r.bookUrl }) h.all.add(r)
            if (h.author.isEmpty()) h.author = r.author
            if (!h.good) h.good = Tidy.relevant(r, word)
            h.rank = when { name == w -> 0; Tidy.key(h.author) == w -> 1; name.startsWith(w) -> 2; else -> 3 }
        }
        // 上百个书源几乎同时返回时，合在一起刷新，界面才不会卡
        if (!stale) { stale = true; main.postDelayed(redraw, 300) }
    }

    private val redraw = Runnable { stale = false; refresh() }

    private fun refresh() {
        val (good, other) = hits.partition { it.good }
        val sorted = good.sortedWith(compareBy({ it.rank }, { -it.all.size }))
        // 正在往下翻时不重新排序，免得要点的那本突然跑掉；新找到的接在后面
        shown = if (findViewById<ListView>(R.id.results).firstVisiblePosition == 0) sorted else shown.toHashSet().let { old -> shown + sorted.filter { it !in old } }
        rest = other
        adapter.notifyDataSetChanged()
    }

    private val rows get() = if (showAll) shown + rest else shown

    private val adapter = object : BaseAdapter() {
        private val footer get() = rest.isNotEmpty() && !showAll
        override fun getCount() = rows.size + if (footer) 1 else 0
        override fun getItem(i: Int) = i
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: layoutInflater.inflate(R.layout.item_result, parent, false)
            val h = rows.getOrNull(i)
            fun text(id: Int, s: CharSequence) = view.findViewById<TextView>(id).run { text = s; visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }
            view.findViewById<View>(R.id.card).visibility = if (h == null) View.GONE else View.VISIBLE
            text(R.id.more, if (h == null) "另有 ${rest.size} 本${if (kind == Kind.NOVEL) "书名" else "名字"}里没有“$word”，点这里显示" else "")
            if (h == null) return view
            view.findViewById<CoverView>(R.id.cover).let { cover(it, h) }
            text(R.id.name, marked(h.first.name))
            view.findViewById<TextView>(R.id.author).text = listOf(h.author.ifEmpty { "作者不详" }, h.all.firstOrNull { it.kind.isNotEmpty() }?.kind.orEmpty()).filter { it.isNotEmpty() }.joinToString(" · ")
            text(R.id.count, if (h.all.size > 1) "${h.all.size} 个书源" else h.first.source.name)
            text(R.id.latest, h.all.firstOrNull { it.latest.isNotEmpty() }?.let { "最新：${it.latest}" }.orEmpty())
            text(R.id.intro, h.all.firstOrNull { it.intro.isNotEmpty() }?.let { "简介：${it.intro}" }.orEmpty())
            return view
        }
    }

    /** 书名里搜的字标成红色 */
    private fun marked(name: String): CharSequence {
        val t = SpannableString(name)
        for (w in Tidy.words(word)) name.indexOf(w, ignoreCase = true).let { i -> if (i >= 0) t.setSpan(ForegroundColorSpan(getColor(R.color.brand)), i, i + w.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        return t
    }

    private fun choose(h: Hit) {
        val head = layoutInflater.inflate(R.layout.dialog_book, null)
        fun text(id: Int, s: String) = head.findViewById<TextView>(id).run { text = s; visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }
        cover(head.findViewById(R.id.cover), h)
        text(R.id.name, h.first.name)
        text(R.id.author, h.author.ifEmpty { "作者不详" })
        text(R.id.kind, h.all.firstOrNull { it.kind.isNotEmpty() }?.kind.orEmpty())
        text(R.id.latest, h.all.firstOrNull { it.latest.isNotEmpty() }?.let { "最新：${it.latest}" }.orEmpty())
        text(R.id.intro, h.all.maxByOrNull { it.intro.length }?.intro.orEmpty())
        head.findViewById<TextView>(R.id.intro).movementMethod = android.text.method.ScrollingMovementMethod()
        text(R.id.pick, if (h.all.size > 1) "从哪个书源${kind.verb}（${h.all.size} 个）" else "")
        val b = AlertDialog.Builder(this).setNegativeButton("取消", null)
        if (h.all.size == 1) b.setView(head).setPositiveButton("加入书架，开始${kind.verb}") { _, _ -> open(h.first, h) }
        else b.setCustomTitle(head).setItems(h.all.map { it.source.name + if (it.latest.isNotEmpty()) "\n${it.latest}" else "" }.toTypedArray()) { _, i -> open(h.all[i], h) }
        b.show()
    }

    private fun cover(v: CoverView, h: Hit) {
        val r = h.all.firstOrNull { it.cover.isNotEmpty() }
        v.show(h.first.name, h.author, r?.cover) { SourceClient(r!!.source, 8_000).picture(r.cover, true) }
    }

    /** 取目录，放上书架并打开 */
    private fun open(r: WebResult, h: Hit) {
        val store = BookStore.get(this)
        store.findWeb(r)?.let { startActivity(bookIntent(this, it, kind)); return }
        var task: Future<*>? = null
        val busy = AlertDialog.Builder(this).setMessage("正在取目录…").setNegativeButton("取消") { _, _ -> task?.cancel(true) }.setCancelable(false).show()
        task = io.submit {
            val got = runCatching { store.addWeb(r, SourceClient(r.source).info(r)).also { m -> store.saveOthers(m.id, h.all - r) } }
            main.post {
                if (isDestroyed || !busy.isShowing) { got.getOrNull()?.let { store.delete(it.id) }; return@post } // 已取消
                busy.dismiss()
                got.onSuccess { toast("已加入书架，共 ${it.chapters} ${it.kind.unit}"); startActivity(if (it.kind == Kind.AUDIO) AudioActivity.intent(this, it.id, true) else bookIntent(this, it.id, it.kind)) }
                    .onFailure { e -> sourceFailed(e, r.source, "没有打开", "可以换一个书源试试。") }
            }
        }
    }

    companion object {
        private const val VERIFY = 7
        fun intent(c: Context, kind: Kind): Intent = Intent(c, SearchActivity::class.java).putExtra("kind", kind.ordinal)
    }
}
