package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.ImportException
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.library.Library
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 免费名著：古登堡计划里版权已过期的书。搜索不联网，加入书架时下载整本 */
class LibraryActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val net = Executors.newCachedThreadPool()
    private val store by lazy { BookStore.get(this) }
    private var library: Library? = null
    private var found = listOf<List<Library.Item>>(emptyList(), emptyList())
    private var english = false
    private var turn = 0
    private var have = emptySet<String>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_library)
        edgeToEdge { b ->
            findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0)
            findViewById<View>(R.id.results).setPadding(b.side, 0, b.side, b.bottom)
        }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.tab_zh).setOnClickListener { english = false; show() }
        findViewById<View>(R.id.tab_en).setOnClickListener { english = true; show() }
        english = state?.getBoolean("en") ?: false
        findViewById<EditText>(R.id.query).apply {
            if (state == null) setText(intent.getStringExtra("q").orEmpty())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) { main.removeCallbacks(search); main.postDelayed(search, 200) }
            })
            setOnEditorActionListener { _, _, _ -> main.removeCallbacks(search); search.run(); hideKeyboard(); true }
        }
        findViewById<ListView>(R.id.results).apply {
            adapter = this@LibraryActivity.adapter
            setOnItemClickListener { _, _, i, _ -> items.getOrNull(i)?.let { add(it) } }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(v: AbsListView?, s: Int) { if (s == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) hideKeyboard() }
                override fun onScroll(v: AbsListView?, a: Int, b: Int, c: Int) = Unit
            })
        }
        show()
        search.run()
    }

    override fun onSaveInstanceState(s: Bundle) { super.onSaveInstanceState(s); s.putBoolean("en", english) }
    override fun onResume() { super.onResume(); have = store.list().mapTo(HashSet()) { it.from }; adapter.notifyDataSetChanged() }
    override fun onDestroy() { main.removeCallbacksAndMessages(null); io.shutdownNow(); net.shutdownNow(); if (isFinishing) Library.release(); super.onDestroy() }

    private fun hideKeyboard() {
        val q = findViewById<View>(R.id.query)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(q.windowToken, 0)
        q.clearFocus()
    }

    private val items get() = found[if (english) 1 else 0]

    private val search = Runnable {
        val q = findViewById<EditText>(R.id.query).text.toString().trim()
        val n = ++turn
        io.execute {
            val l = Library.get(this)
            val r = listOf(l.search(l.chinese, q), l.search(l.english, q))
            main.post {
                if (n != turn || isDestroyed) return@post
                library = l
                found = r
                // 只有另一种语言里有，就直接翻到那边
                if (q.isNotEmpty() && items.isEmpty() && found[if (english) 0 else 1].isNotEmpty()) english = !english
                show()
                findViewById<ListView>(R.id.results).setSelection(0)
            }
        }
    }

    private fun show() {
        for ((id, en) in listOf(R.id.tab_zh to false, R.id.tab_en to true)) findViewById<TextView>(id).apply {
            val on = en == english
            text = (if (en) "英文" else "中文") + if (library == null) "" else " ${found[if (en) 1 else 0].size}"
            isSelected = on
            setTextColor(getColor(if (on) R.color.brand else R.color.ink))
            background = pill(withAlpha(getColor(if (on) R.color.brand else R.color.ink), if (on) 26 else 14), if (on) getColor(R.color.brand) else 0, 18 * resources.displayMetrics.density, getColor(R.color.ink))
        }
        findViewById<TextView>(R.id.status).text = when {
            library == null -> "正在打开书目…"
            items.isEmpty() -> "没有找到。这里只有版权已过期的老书，英文书请用英文搜"
            english -> "来自古登堡计划，免费。英文书用英文声音朗读"
            else -> "来自古登堡计划，免费。点一本就加入书架"
        }
        adapter.notifyDataSetChanged()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(i: Int) = i
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: layoutInflater.inflate(R.layout.item_result, parent, false).apply { for (id in intArrayOf(R.id.latest, R.id.intro, R.id.more)) findViewById<View>(id).visibility = View.GONE }
            val b = items[i]
            view.findViewById<CoverView>(R.id.cover).show(title(b), "", null) { null }
            view.findViewById<TextView>(R.id.name).text = title(b)
            view.findViewById<TextView>(R.id.author).text = b.author.ifEmpty { "作者不详" }
            view.findViewById<TextView>(R.id.count).apply { text = "已在书架"; visibility = if (b.storeKey in have) View.VISIBLE else View.GONE }
            return view
        }
    }

    private fun title(b: Library.Item) = if (Prefs.get(this).simplified) b.name else b.title

    private fun add(b: Library.Item) {
        store.findLibrary(b.storeKey)?.let { startActivity(ReaderActivity.intent(this, it)); return }
        hideKeyboard()
        val off = AtomicBoolean()
        val before = store.list().mapTo(HashSet()) { it.id }
        val busy = AlertDialog.Builder(this).setTitle("《${title(b)}》").setMessage("正在下载…").setNegativeButton("取消") { _, _ -> off.set(true) }.setCancelable(false).show()
        net.execute {
            var last = 0L
            val got = runCatching {
                val bytes = Library.download(b.id) { n ->
                    val now = System.currentTimeMillis()
                    if (now - last > 300) { last = now; main.post { if (busy.isShowing) busy.setMessage("已下载 ${if (n < 1_000_000) "${n / 1000} KB" else "%.1f MB".format(n / 1e6)}") } }
                    !off.get()
                }
                if (off.get()) throw InterruptedException()
                main.post { if (busy.isShowing) busy.setMessage("正在整理章节…") }
                store.addLibrary(b.storeKey, title(b), b.author, bytes)
            }
            main.post {
                if (isDestroyed || off.get()) { got.getOrNull()?.let { if (it.id !in before) store.delete(it.id) }; return@post } // 已取消；原来就有的书不能删
                busy.dismiss()
                got.onSuccess { toast("已加入书架，共 ${it.chapters} 章"); startActivity(ReaderActivity.intent(this, it.id)) }.onFailure { e ->
                    AlertDialog.Builder(this).setTitle("没有下载成功").setMessage(when {
                        e is ImportException -> e.message
                        e is IOException && e.message.orEmpty().any { it in '一'..'鿿' } -> e.message
                        e is IOException -> "连不上古登堡网站（gutenberg.org），请检查网络后再试。"
                        else -> "出错了：${e.message}"
                    }).setPositiveButton("知道了", null).show()
                }
            }
        }
    }

    companion object { fun intent(c: Context, q: String): Intent = Intent(c, LibraryActivity::class.java).putExtra("q", q) }
}
