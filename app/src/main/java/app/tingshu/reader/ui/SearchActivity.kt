package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.ImportException
import app.tingshu.reader.web.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 用导入的书源在网上搜书 */
class SearchActivity : Activity() {
    /** 书名和作者都相同的，合并成一条，点开再选书源 */
    private class Hit(val first: WebResult) { val all = arrayListOf(first) }

    private val main = Handler(Looper.getMainLooper())
    private val hits = LinkedHashMap<String, Hit>()
    private var shown: List<Hit> = emptyList()
    private var word = ""
    private var gen = 0
    private var pool: ExecutorService? = null
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_search)
        edgeToEdge { b ->
            findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0)
            findViewById<View>(R.id.results).setPadding(b.side, 0, b.side, b.bottom)
        }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.sources).setOnClickListener { startActivity(Intent(this, SourcesActivity::class.java)) }
        findViewById<View>(R.id.go).setOnClickListener { search() }
        findViewById<EditText>(R.id.query).setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) search(); true }
        findViewById<ListView>(R.id.results).apply { adapter = this@SearchActivity.adapter; setOnItemClickListener { _, _, i, _ -> choose(shown[i]) } }
    }

    override fun onResume() { super.onResume(); if (word.isEmpty()) idle() }
    override fun onDestroy() { gen++; pool?.shutdownNow(); io.shutdownNow(); super.onDestroy() }

    private fun status(s: String) { findViewById<TextView>(R.id.status).text = s }

    private fun idle() {
        val n = SourceStore.get(this).searchable().size
        status(if (n == 0) "还没有书源，先点右边导入" else "可用书源 $n 个")
    }

    private fun search() {
        val q = findViewById<EditText>(R.id.query)
        val key = q.text.toString().trim()
        if (key.isEmpty()) return
        val store = SourceStore.get(this)
        val sources = store.searchable()
        if (sources.isEmpty()) { startActivity(Intent(this, SourcesActivity::class.java)); return }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(q.windowToken, 0)
        q.clearFocus()
        pool?.shutdownNow()
        val g = ++gen
        word = key
        hits.clear(); refresh()
        var done = 0
        var failed = 0
        status("正在搜索 0/${sources.size}")
        val p = Executors.newFixedThreadPool(minOf(24, sources.size)).also { pool = it }
        for (k in sources) p.execute {
            val r = runCatching { store.get(k)?.let { SourceClient(it, 12_000).search(key) }.orEmpty() }
            main.post {
                if (g != gen) return@post
                done++
                if (r.isFailure) failed++
                r.getOrNull()?.let { if (it.isNotEmpty()) add(it) }
                status(if (done < sources.size) "正在搜索 $done/${sources.size} · 找到 ${shown.size} 本"
                    else if (shown.isEmpty()) (if (failed == done) "书源都没有响应，请检查网络或书源" else "没有找到") else "找到 ${shown.size} 本" + if (failed > 0) " · $failed 个书源没有响应" else "")
            }
        }
        p.shutdown()
    }

    private fun add(list: List<WebResult>) {
        for (r in list) {
            val k = "${r.name}\n${r.author}"
            val h = hits[k]
            if (h == null) hits[k] = Hit(r) else if (h.all.none { it.source.key == r.source.key && it.bookUrl == r.bookUrl }) h.all.add(r)
        }
        refresh()
    }

    private fun refresh() {
        fun rank(h: Hit) = when { h.first.name == word -> 0; h.first.author == word -> 1; word in h.first.name -> 2; word in h.first.author -> 3; else -> 4 }
        shown = hits.values.sortedWith(compareBy({ rank(it) }, { -it.all.size }))
        adapter.notifyDataSetChanged()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: layoutInflater.inflate(R.layout.item_result, parent, false)
            val h = shown[i]
            view.findViewById<TextView>(R.id.name).text = h.first.name
            view.findViewById<TextView>(R.id.author).text = listOf(h.first.author.ifEmpty { "作者不详" }, h.first.kind, if (h.all.size > 1) "${h.all.size} 个书源" else h.first.source.name).filter { it.isNotEmpty() }.joinToString(" · ")
            view.findViewById<TextView>(R.id.intro).apply {
                text = h.all.firstOrNull { it.intro.isNotEmpty() }?.intro?.replace(Regex("\\s+"), " ").orEmpty().ifEmpty { h.first.latest.let { if (it.isEmpty()) "" else "最新：$it" } }
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
            return view
        }
    }

    private fun choose(h: Hit) {
        if (h.all.size == 1) return open(h.first)
        AlertDialog.Builder(this).setTitle("《${h.first.name}》选择书源")
            .setItems(h.all.map { it.source.name + if (it.latest.isNotEmpty()) "\n${it.latest}" else "" }.toTypedArray()) { _, i -> open(h.all[i]) }.show()
    }

    /** 取目录，放上书架并打开 */
    private fun open(r: WebResult) {
        val store = BookStore.get(this)
        store.open(store.webId(r))?.let { startActivity(ReaderActivity.intent(this, it.meta.id)); return }
        var task: Future<*>? = null
        val busy = AlertDialog.Builder(this).setMessage("正在取目录…").setNegativeButton("取消") { _, _ -> task?.cancel(true) }.setCancelable(false).show()
        task = io.submit {
            val got = runCatching { store.addWeb(r, SourceClient(r.source).info(r)) }
            main.post {
                if (isDestroyed || !busy.isShowing) { got.getOrNull()?.let { store.delete(it.id) }; return@post } // 已取消
                busy.dismiss()
                got.onSuccess { toast("已加入书架，共 ${it.chapters} 章"); startActivity(ReaderActivity.intent(this, it.id)) }
                    .onFailure { e -> AlertDialog.Builder(this).setTitle("没有打开").setMessage(((e as? RuleException)?.message ?: (e as? ImportException)?.message ?: "网站没有响应") + "。可以换一个书源试试。").setPositiveButton("知道了", null).show() }
            }
        }
    }
}
