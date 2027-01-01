package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.web.*
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 阅读界面的“换源”：在其他书源里找同一本书，换过去接着读 */
class SourceSwitcher(private val a: Activity, private val book: WebBook, private val place: () -> Pair<Int, Int>, private val onSwitched: (chapter: Int, offset: Int) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val found = ArrayList<WebResult>()
    private var search: SourceSearch? = null
    private var dialog: AlertDialog? = null
    private lateinit var status: TextView

    fun open() {
        val view = a.layoutInflater.inflate(R.layout.dialog_switch, null)
        status = view.findViewById(R.id.status)
        view.findViewById<ListView>(R.id.choices).apply { adapter = this@SourceSwitcher.adapter; setOnItemClickListener { _, _, i, _ -> if (i > 0) switchTo(found[i - 1]) else if (form) a.startActivity(LoginActivity.intent(a, book.source)) } }
        val d = AlertDialog.Builder(a).setTitle("换源").setView(view).setPositiveButton("关闭", null).setNegativeButton("重新找", null)
            .setNeutralButton("打开原网站") { _, _ -> a.startActivity(BrowserActivity.intent(a, book.url(place().first) ?: book.bookUrl, book.source)) }
            .setOnDismissListener { close() }.show()
        dialog = d
        again.setOnClickListener { find() }
        // 搜书时或上次换源时找到过的，直接列出来
        again.isEnabled = false
        io.execute {
            val l = BookStore.get(a).others(book.meta.id).filter { same(it) }
            main.post { if (d.isShowing) { found.addAll(l); adapter.notifyDataSetChanged(); if (l.isEmpty()) find() else { again.isEnabled = true; status.text = "上次找到 ${l.size} 个，点一个换过去" } } }
        }
    }

    private val again get() = dialog!!.getButton(AlertDialog.BUTTON_NEGATIVE)

    private fun find() {
        val store = SourceStore.get(a)
        val keys = store.searchable(book.meta.kind)
        if (keys.isEmpty()) { status.text = "还没有导入${book.meta.kind.label}的书源"; return }
        again.isEnabled = false
        status.text = "正在找《${book.meta.title}》 0/${keys.size}"
        search = SourceSearch(store, keys, book.meta.title) { list, s ->
            for (r in list) if (same(r)) found.indexOfFirst { it.source.key == r.source.key }.let { i -> if (i < 0) found.add(r) else found[i] = r }
            adapter.notifyDataSetChanged()
            if (s.finished) { again.isEnabled = true; save() }
            status.text = (if (!s.finished) "正在找《${book.meta.title}》 ${s.done}/${s.total} · 找到 ${found.size} 个" else if (found.isEmpty()) "其他书源里没有找到这本书" else "找到 ${found.size} 个，点一个换过去") +
                if (s.finished && s.locked.isNotEmpty()) "\n另有 ${s.locked.size} 个书源要先验证，可以在“网上搜书”里处理" else ""
        }.start()
    }

    private fun save() { if (found.isNotEmpty()) BookStore.get(a).saveOthers(book.meta.id, found) }

    private fun same(r: WebResult): Boolean {
        val m = book.meta
        return Tidy.key(r.name) == Tidy.key(m.title) && (r.author.isEmpty() || m.author.isEmpty() || Tidy.key(r.author) == Tidy.key(m.author)) && !(r.source.key == book.sourceKey && r.bookUrl == book.bookUrl)
    }

    fun close() { search?.cancel(); save(); io.shutdownNow() }

    private val form = book.source.hasForm
    private val adapter = object : BaseAdapter() {
        override fun getCount() = found.size + 1
        override fun getItem(i: Int) = i
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: a.layoutInflater.inflate(R.layout.item_switch, parent, false)
            val r = found.getOrNull(i - 1)
            view.findViewById<TextView>(R.id.name).text = r?.source?.name ?: book.sourceName
            view.findViewById<TextView>(R.id.latest).text = if (r == null) (if (form) "点这里登录或设置 · " else "") + "共 ${book.chapters.size} ${book.meta.kind.unit} · ${book.chapters.last().title}" else listOfNotNull(if (r.author.isEmpty()) "作者不详" else null, if (r.latest.isEmpty()) "没有最新章节信息" else "最新：${r.latest}").joinToString(" · ")
            view.findViewById<View>(R.id.current).visibility = if (r == null) View.VISIBLE else View.GONE
            return view
        }
    }

    /** 先取到目录和当前这一章，确认能读再换，换不成时原来的书不受影响 */
    private fun switchTo(r: WebResult) {
        var task: Future<*>? = null
        val busy = AlertDialog.Builder(a).setMessage("正在换到“${r.source.name}”…").setCancelable(false).setNegativeButton("取消") { _, _ -> task?.cancel(true) }.show()
        val (at, offset) = place()
        task = io.submit {
            val got = runCatching {
                val c = SourceClient(r.source)
                val info = c.info(r)
                val i = Tidy.align(book.chapters.map { it.title }, at, info.chapters.map { it.title })
                val about = mapOf("name" to book.meta.title, "author" to book.meta.author, "bookUrl" to r.bookUrl)
                val next = info.chapters.getOrNull(i + 1)?.url
                when (book.meta.kind) {
                    Kind.COMIC -> c.pictures(about, info.vars, info.chapters[i], next)
                    Kind.AUDIO -> c.audio(about, info.vars, info.chapters[i], next)
                    else -> c.content(about, info.vars, info.chapters[i], next)
                }
                info to i
            }
            main.post {
                if (a.isDestroyed || !busy.isShowing) return@post // 已取消
                busy.dismiss()
                got.mapCatching { (info, i) ->
                    Downloads.stop(book.meta.id) // 还在下的是旧书源的
                    BookStore.get(a).switchWeb(book.meta.id, r, info, i, offset)
                    // 原来的书源也留在名单里，随时能换回去
                    found.remove(r); found.add(0, book.asResult())
                    dialog?.dismiss()
                    a.toast("已换到“${r.source.name}”")
                    onSwitched(i, offset)
                }.onFailure { e -> a.sourceFailed(e, r.source, "没有换成", "原来的书源没有变。可以换一个试试。") }
            }
        }
    }
}

/** 取不到内容时的说明；需要登录或验证的，给出打开网站的入口 */
fun Activity.sourceFailed(e: Throwable, s: BookSource, title: String, hint: String) {
    val b = AlertDialog.Builder(this).setTitle(title).setMessage(((e as? RuleException)?.message ?: (e as? app.tingshu.reader.data.ImportException)?.message ?: "网站没有响应") + "。" + (if (e is VerifyException) "可以打开网站自己完成，再回来重试。" else hint)).setPositiveButton("知道了", null)
    if (e is VerifyException) b.setNeutralButton("打开网站") { _, _ -> startActivity(BrowserActivity.intent(this, e.url, s)) }
    else if (s.hasForm) b.setNeutralButton("登录/设置") { _, _ -> startActivity(LoginActivity.intent(this, s)) }
    b.show()
}
