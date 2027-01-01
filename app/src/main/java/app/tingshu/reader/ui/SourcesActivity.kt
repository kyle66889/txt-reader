package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.web.*
import java.util.concurrent.Executors

/** 书源管理：导入、检测、筛选、删除。小说、漫画、有声书各管各的 */
class SourcesActivity : Activity() {
    private val store by lazy { SourceStore.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var all: List<SourceRow> = emptyList()
    private var shown: List<SourceRow> = emptyList()
    private val picked = HashSet<String>()
    private var filter: SourceState? = null
    /** 只看自带登录表单的 */
    private var forms = false
    private val kind by lazy { Kind.entries.getOrElse(intent.getIntExtra("kind", 0)) { Kind.NOVEL } }
    @Volatile private var cancelled = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_sources)
        edgeToEdge { b ->
            val dp = resources.displayMetrics.density
            findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0)
            findViewById<View>(R.id.list).setPadding(b.side, 0, b.side, b.bottom + (80 * dp).toInt())
            findViewById<View>(R.id.delete).let { (it.layoutParams as FrameLayout.LayoutParams).bottomMargin = b.bottom + (14 * dp).toInt(); it.requestLayout() }
        }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.add).setOnClickListener { chooseImport() }
        findViewById<View>(R.id.check).setOnClickListener { check() }
        findViewById<View>(R.id.filter).setOnClickListener { chooseFilter() }
        findViewById<View>(R.id.all).setOnClickListener { val keys = shown.map { it.key }; if (picked.containsAll(keys)) picked.removeAll(keys.toSet()) else picked.addAll(keys); update() }
        findViewById<View>(R.id.delete).setOnClickListener { confirmDelete() }
        findViewById<ListView>(R.id.list).apply {
            adapter = this@SourcesActivity.adapter
            setOnItemClickListener { _, _, i, _ -> shown[i].key.let { if (!picked.remove(it)) picked.add(it) }; update() }
            setOnItemLongClickListener { _, _, i, _ -> menu(shown[i]); true }
        }
        reload()
    }

    override fun onDestroy() { cancelled = true; io.shutdown(); super.onDestroy() }

    private fun reload() {
        all = store.list().filter { it.kind == kind }
        if (filter != null && all.none { it.state == filter }) filter = null
        if (forms && all.none { it.form }) forms = false
        show()
    }

    private fun show() {
        shown = if (forms) all.filter { it.form } else if (filter == null) all else all.filter { it.state == filter }
        // 看不见的书源不能还处于选中状态，免得误删
        picked.retainAll(shown.mapTo(HashSet()) { it.key })
        update()
    }

    private fun update() {
        fun vis(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        findViewById<TextView>(R.id.title).text = kind.sources + if (all.isEmpty()) "" else " ${all.size}"
        findViewById<CheckBox>(R.id.all).apply { isChecked = shown.isNotEmpty() && picked.size == shown.size; text = "全选（已选 ${picked.size} / ${shown.size}）" }
        findViewById<TextView>(R.id.filter).text = "筛选：${if (forms) FORMS else filter?.label ?: "全部"} ▾"
        findViewById<TextView>(R.id.empty).text = "还没有${kind.sources}\n\n点右上角“导入”，可以粘贴书源网址或内容，也可以选 JSON 文件。文件里混着别的类型时，会自动分开放。应用不自带书源。"
        vis(R.id.bar, all.isNotEmpty()); vis(R.id.check, all.isNotEmpty()); vis(R.id.empty, all.isEmpty()); vis(R.id.delete, picked.isNotEmpty())
        findViewById<TextView>(R.id.delete).text = "删除 ${picked.size} 个"
        adapter.notifyDataSetChanged()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: layoutInflater.inflate(R.layout.item_source, parent, false)
            val s = shown[i]
            view.findViewById<CheckBox>(R.id.check).isChecked = s.key in picked
            view.findViewById<TextView>(R.id.name).text = s.name
            view.findViewById<TextView>(R.id.url).text = if (s.note.isEmpty()) s.url else "${s.note} · ${s.url}"
            view.findViewById<TextView>(R.id.state).apply { text = if (s.state == SourceState.UNKNOWN) "" else s.state.label; setTextColor(getColor(if (s.state == SourceState.DEAD) R.color.brand else R.color.dim)) }
            view.findViewById<View>(R.id.login).apply { visibility = if (s.form) View.VISIBLE else View.GONE; setOnClickListener { login(s.key) } }
            return view
        }
    }

    private fun chooseFilter() {
        val options = listOf(null) + SourceState.entries
        val names = options.map { o -> "${o?.label ?: "全部"}（${if (o == null) all.size else all.count { it.state == o }}）" } + all.count { it.form }.let { if (it > 0) listOf("$FORMS（$it）") else emptyList() }
        AlertDialog.Builder(this).setTitle("筛选").setItems(names.toTypedArray()) { _, i -> forms = i == options.size; filter = options.getOrNull(i); show() }.show()
    }

    private fun confirmDelete() {
        val keys = picked.toList()
        val names = all.filter { it.key in picked }.take(8).joinToString("\n") { it.name }
        AlertDialog.Builder(this).setTitle("删除选中的 ${keys.size} 个书源？").setMessage(names + (if (keys.size > 8) "\n…" else "") + "\n\n已经加入书架的书不受影响。")
            .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> store.delete(keys); picked.clear(); reload(); toast("已删除 ${keys.size} 个书源") }.show()
    }

    private fun login(key: String) { store.get(key)?.let { startActivity(LoginActivity.intent(this, it)) } }

    private fun menu(r: SourceRow) {
        val s = store.get(r.key) ?: return
        val login = s.string("loginUrl")?.trim()?.takeIf { it.startsWith("http", true) }
        val items = listOfNotNull<Pair<String, () -> Unit>>(
            if (s.hasForm) "登录/设置" to { login(r.key) } else null,
            "打开网站（登录或验证）" to { startActivity(BrowserActivity.intent(this, login ?: s.base, s)) },
            "删除" to { picked.clear(); picked.add(r.key); update(); confirmDelete() },
            if (Browser.hasLogins) "退出所有网站的登录" to { Browser.clearLogins(); toast("已经退出") } else null)
        AlertDialog.Builder(this).setTitle(r.name).setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }.show()
    }

    // ---- 检测 ----

    private fun check() {
        cancelled = false
        val keys = shown.map { it.key }
        val busy = AlertDialog.Builder(this).setTitle("正在检测书源").setMessage("0/${keys.size}").setCancelable(false).setNegativeButton("停止") { _, _ -> cancelled = true }.show()
        io.execute {
            val ok = store.check(keys, { cancelled }) { n, total -> main.post { if (!isDestroyed) busy.setMessage("$n/$total") } }
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                reload()
                if (!ok) { alert("没有得出结果", "所有书源都连不上或太慢，多半是手机的网络不通，所以没有标记任何书源。请检查网络后再试。"); return@post }
                val checked = all.filter { it.key in keys }
                val dead = checked.filter { it.state == SourceState.DEAD }
                val count = SourceState.entries.drop(1).joinToString("，") { s -> "${s.label} ${checked.count { it.state == s }} 个" }
                if (dead.isEmpty()) alert(if (cancelled) "检测已停止" else "检测完成", "$count。") else {
                    // 列出打不开的并全部选中，由用户确认后再删除
                    filter = SourceState.DEAD; forms = false
                    picked.clear(); picked.addAll(dead.map { it.key })
                    show()
                    alert(if (cancelled) "检测已停止" else "检测完成", "$count。\n\n打不开和太慢的已经列出并选中，看过没问题就点下面的“删除”。")
                }
            }
        }
    }

    private fun alert(title: String, message: String) { AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("知道了", null).show() }

    // ---- 导入 ----

    private fun chooseImport() {
        AlertDialog.Builder(this).setTitle("导入书源").setItems(arrayOf("粘贴网址或内容", "选择 JSON 文件")) { _, w -> if (w == 0) paste() else pick() }.show()
    }

    private fun paste() {
        val edit = EditText(this).apply { hint = "书源网址，或整段 JSON"; maxLines = 6; textSize = 15f }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(edit) }
        AlertDialog.Builder(this).setTitle("导入书源").setView(box).setNegativeButton("取消", null)
            .setPositiveButton("导入") { _, _ -> edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let { t -> take { if (t.startsWith("[") || t.startsWith("{")) t else download(t) } } }.show()
    }

    private fun download(s: String) = Http.fetch(Request.parse(BookSource.link(s)), 30_000).body()

    @Suppress("DEPRECATION")
    private fun pick() = try {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            // 只列出 JSON。Android 9 及更早不认识 .json，当作 octet-stream
            .putExtra(Intent.EXTRA_MIME_TYPES, listOfNotNull("application/json", "text/json", "application/x-json", "application/octet-stream".takeIf { android.os.Build.VERSION.SDK_INT < 29 }).toTypedArray()), 1)
    } catch (e: ActivityNotFoundException) { toast("系统没有文件选择器") }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result == RESULT_OK) take { contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) } }
    }

    /** 程序包和规则不一样，里面的代码会在手机上运行，要用户明白后再装 */
    private fun confirm(o: Plugins.Offer) {
        AlertDialog.Builder(this).setTitle("导入程序包？").setMessage("这是“我的听书”用的源。它不是规则，而是别人写的程序，会在这个应用里运行。\n\n" +
            "应用限制了它能用的功能，但做不到完全隔开，它仍有可能读到应用里的数据。只导入你信得过的。以后作者更新了，不会自动换，要重新导入。\n\n来自：${o.url}" + (if (o.note.isEmpty()) "" else "\n说明：${o.note.take(200)}"))
            .setNegativeButton("取消", null).setPositiveButton("导入") { _, _ -> import { Plugins.install(o) { u -> Http.fetch(Request.parse(u).also { it.binary = true }, 30_000).raw ?: ByteArray(0) } } }.show()
    }

    private fun take(read: () -> String) = import { val t = read(); Plugins.offer(t)?.let { throw Ask(it) }; BookSource.parse(t) { download(it) } }
    private class Ask(val offer: Plugins.Offer) : Exception()

    private fun import(read: () -> List<BookSource>) {
        val busy = AlertDialog.Builder(this).setMessage("正在导入…").setCancelable(false).show()
        io.execute {
            val r = runCatching { store.import(read()) }
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                reload()
                (r.exceptionOrNull() as? Ask)?.let { confirm(it.offer); return@post }
                r.onSuccess { i ->
                    val lines = listOfNotNull("新增 ${i.kinds[kind] ?: 0} 个${kind.sources}", i.kinds.filterKeys { it != kind }.map { (k, n) -> "$n 个${k.sources}" }.takeIf { it.isNotEmpty() }?.joinToString("、", "另有 ", "，已放到各自的管理页"), if (i.updated > 0) "更新 ${i.updated} 个旧书源的规则" else null, if (i.duplicates > 0) "跳过 ${i.duplicates} 个重复的" else null, if (i.relogin > 0) "有 ${i.relogin} 个书源的规则换了，以前填的账号已经清掉，要重新登录" else null) +
                        i.skipped.map { (why, n) -> "跳过 $n 个：$why" }
                    alert("导入完成", lines.joinToString("\n"))
                }.onFailure { e -> alert("没有导入", when (e) { is java.net.UnknownHostException -> "网址打不开，请检查网络"; is java.io.IOException, is RuleException -> e.message ?: "读取失败"; else -> "内容不是可用的书源" }) }
            }
        }
    }

    companion object {
        private const val FORMS = "可以登录"
        fun intent(c: android.content.Context, kind: Kind): Intent = Intent(c, SourcesActivity::class.java).putExtra("kind", kind.ordinal)
    }
}
