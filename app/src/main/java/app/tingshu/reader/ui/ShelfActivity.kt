package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.core.LogFilter
import app.tingshu.reader.core.TextDecoder
import app.tingshu.reader.data.*
import app.tingshu.reader.tts.Listening
import app.tingshu.reader.web.HttpException
import app.tingshu.reader.web.Kind
import app.tingshu.reader.web.RuleException
import app.tingshu.reader.web.WebBook
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 书架 */
class ShelfActivity : Activity(), Listening.Listener {
    private val store by lazy { BookStore.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { Prefs.get(this) }
    /** 现在看的是哪个书架 */
    private var kind = Kind.NOVEL
    private var books: List<BookMeta> = emptyList()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_shelf)
        edgeToEdge { b ->
            findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0)
            bottomInset = b.bottom
            onListeningChanged()
        }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.add).setOnClickListener { chooseSource() }
        kind = Kind.entries.getOrElse(prefs.shelf) { Kind.NOVEL }
        for (k in Kind.entries) tabs.addView(TextView(this).apply {
            text = k.label; gravity = android.view.Gravity.CENTER_VERTICAL
            val dp = resources.displayMetrics.density
            setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
            background = null
            setOnClickListener { if (kind != k) { kind = k; prefs.shelf = k.ordinal; selected = null; refresh(); this@ShelfActivity.findViewById<GridView>(R.id.grid).setSelection(0) } }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        findViewById<View>(R.id.search).setOnClickListener { startActivity(SearchActivity.intent(this, kind)) }
        findViewById<View>(R.id.empty_search).setOnClickListener { startActivity(SearchActivity.intent(this, kind)) }
        findViewById<View>(R.id.resume).setOnClickListener { recent?.let { if (it.kind == Kind.AUDIO) startActivity(AudioActivity.intent(this, it.id, true)) else open(it) } }
        findViewById<View>(R.id.empty_add).setOnClickListener { if (kind == Kind.AUDIO) chooseSource() else pickFiles() }
        findViewById<View>(R.id.empty_folder).setOnClickListener { chooseFolder() }
        findViewById<GridView>(R.id.grid).apply {
            emptyView = this@ShelfActivity.findViewById(R.id.empty)
            adapter = this@ShelfActivity.adapter
            setOnItemClickListener { _, _, i, _ -> if (selected != null) toggle(books[i].id) else open(books[i]) }
            setOnItemLongClickListener { _, _, i, _ -> if (selected != null) toggle(books[i].id) else bookMenu(books[i]); true }
        }
        findViewById<View>(R.id.manage).setOnClickListener { select(if (selected == null) emptySet() else null) }
        findViewById<View>(R.id.shelf_all).setOnClickListener { select(if (selected?.size == books.size) emptySet() else books.mapTo(HashSet()) { it.id }) }
        findViewById<View>(R.id.delete_selected).setOnClickListener { books.filter { it.id in selected.orEmpty() }.let { if (it.isNotEmpty()) confirmDelete(it) } }
        findViewById<View>(R.id.player_open).setOnClickListener { Listening.bookId?.let { id -> startActivity(bookIntent(this, id, if (Listening.audio) Kind.AUDIO else Kind.NOVEL)) } }
        findViewById<View>(R.id.player_toggle).setOnClickListener { Listening.toggle() }
        findViewById<View>(R.id.player_exit).setOnClickListener { Listening.stop() }
        if (state == null) handleIntent(intent)
    }

    private val tabs get() = findViewById<LinearLayout>(R.id.tabs)
    private fun open(b: BookMeta) = startActivity(bookIntent(this, b.id, b.kind))

    override fun onStart() { super.onStart(); Listening.add(this); onListeningChanged() }
    override fun onStop() { Listening.remove(this); super.onStop() }

    /** 多选管理时选中的书；null 表示不在多选状态 */
    private var selected: Set<String>? = null

    private fun toggle(id: String) = selected.orEmpty().let { select(if (id in it) it - id else it + id) }

    private fun select(ids: Set<String>?) { selected = ids; showSelection(); adapter.notifyDataSetChanged() }

    private fun showSelection() {
        val s = selected
        fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        findViewById<TextView>(R.id.shelf_title).text = if (s == null) "" else "已选 ${s.size} 本"
        show(R.id.shelf_title, s != null); show(R.id.tabs, s == null)
        Kind.entries.forEachIndexed { i, k -> (tabs.getChildAt(i) as TextView).apply {
            isSelected = k == kind
            textSize = if (isSelected) 23f else 16f; setTextColor(getColor(if (isSelected) R.color.ink else R.color.dim))
            typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        } }
        findViewById<TextView>(R.id.manage).text = if (s == null) "管理" else "完成"
        findViewById<TextView>(R.id.shelf_all).text = if (s != null && s.size == books.size) "全不选" else "全选"
        showRecent()
        show(R.id.manage, books.isNotEmpty()); show(R.id.add, s == null && kind != Kind.COMIC); show(R.id.search, s == null); show(R.id.shelf_all, s != null); show(R.id.delete_selected, s != null)
        findViewById<TextView>(R.id.delete_selected).apply {
            isEnabled = !s.isNullOrEmpty(); alpha = if (isEnabled) 1f else 0.4f
            text = if (isEnabled) "删除 ${s!!.size} 本" else "删除"
        }
        onListeningChanged()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() { if (selected != null) select(null) else super.onBackPressed() }

    private var bottomInset = 0
    private var listeningBook: String? = null
    private var playerState: List<Any?>? = null

    /** 底部悬浮播放条 */
    override fun onListeningChanged() {
        // 朗读时每个词都会回调一次，没有变化就不重复刷新
        val state = listOf(Listening.bookId, Listening.playing, Listening.chapterTitle, bottomInset, selected != null)
        if (state == playerState) return
        playerState = state
        val dp = resources.displayMetrics.density
        val on = Listening.active || selected != null
        findViewById<View>(R.id.player).visibility = if (Listening.active && selected == null) View.VISIBLE else View.GONE
        for (id in intArrayOf(R.id.player, R.id.delete_selected)) findViewById<View>(id).apply {
            val m = bottomInset + (14 * dp).toInt()
            (layoutParams as FrameLayout.LayoutParams).let { if (it.bottomMargin != m) { it.bottomMargin = m; requestLayout() } }
        }
        findViewById<View>(R.id.grid).let {
            val pad = bottomInset + ((if (on) 96 else 24) * dp).toInt()
            if (it.paddingBottom != pad) it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, pad)
        }
        findViewById<TextView>(R.id.player_title).text = Listening.bookTitle
        findViewById<TextView>(R.id.player_chapter).text = Listening.chapterTitle
        findViewById<ImageButton>(R.id.player_toggle).apply {
            setImageResource(if (Listening.playing) R.drawable.ic_pause else R.drawable.ic_play)
            contentDescription = if (Listening.playing) "暂停" else "继续"
        }
        if (listeningBook != Listening.bookId) { listeningBook = Listening.bookId; refresh() }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }

    /** 从文件管理器用本应用打开 TXT */
    private fun handleIntent(i: Intent) { if (i.action == Intent.ACTION_VIEW) i.data?.let { import(listOf(it), openAfter = true) } }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        books = store.list().filter { it.kind == kind }
        selected = selected?.let { s -> if (books.isEmpty()) null else books.mapNotNullTo(HashSet()) { b -> b.id.takeIf { it in s } } }
        showSelection()
        showEmpty()
        adapter.notifyDataSetChanged()
    }

    /** 上次看的那本，放在最上面一点就能接着看 */
    private var recent: BookMeta? = null
    private fun showRecent() {
        val at = books.firstNotNullOfOrNull { b -> store.progress(b.id)?.let { b to it } }?.takeIf { selected == null }
        recent = at?.first
        findViewById<View>(R.id.resume).visibility = if (at == null) View.GONE else View.VISIBLE
        val (b, p) = at ?: return
        findViewById<CoverView>(R.id.resume_cover).show(b.title, "", store.cover(b.id))
        findViewById<TextView>(R.id.resume_title).text = b.title
        findViewById<TextView>(R.id.resume_go).text = "接着${b.kind.verb}"
        findViewById<TextView>(R.id.resume_info).text = "${b.kind.verb}到第 ${p.chapter + 1} / ${b.chapters} ${b.kind.unit} · %.1f%%".format(p.percent * 100)
        findViewById<ProgressBar>(R.id.resume_bar).progress = (p.percent * 1000).toInt()
    }

    /** 每个书架空着的时候说的话不一样 */
    private fun showEmpty() {
        findViewById<View>(R.id.add).contentDescription = if (kind == Kind.AUDIO) "添加音频文件夹" else "导入 TXT"
        findViewById<TextView>(R.id.empty_title).text = if (kind == Kind.AUDIO) "书架还空着" else "还没有${kind.label}"
        findViewById<TextView>(R.id.empty_text).text = when (kind) {
            Kind.NOVEL -> "从手机里选 TXT 小说，会自动分好章节"
            Kind.COMIC -> "先在“书源”里导入漫画的书源，再搜漫画名。\n应用不自带书源。"
            Kind.AUDIO -> "选手机里放音频的文件夹，一个文件夹是一本书。\n也可以导入有声书的书源，再搜书名。应用不自带书源。"
        }
        findViewById<TextView>(R.id.empty_add).apply { text = if (kind == Kind.AUDIO) "选择音频文件夹" else "选择 TXT 文件"; visibility = if (kind == Kind.COMIC) View.GONE else View.VISIBLE }
        findViewById<View>(R.id.empty_folder).visibility = if (kind == Kind.NOVEL) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.empty_search).text = when (kind) { Kind.NOVEL -> "网上搜书"; Kind.COMIC -> "搜漫画"; Kind.AUDIO -> "搜有声书" }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = books.size
        override fun getItem(i: Int) = books[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: layoutInflater.inflate(R.layout.item_book, parent, false)
            val b = books[i]
            view.findViewById<CoverView>(R.id.cover).show(b.title, b.author, store.cover(b.id))
            view.findViewById<TextView>(R.id.title).text = b.title
            view.findViewById<CheckBox>(R.id.check).apply { visibility = if (selected != null) View.VISIBLE else View.GONE; isChecked = b.id in selected.orEmpty() }
            val p = store.progress(b.id)
            view.findViewById<TextView>(R.id.info).text = when {
                Listening.bookId == b.id -> "正在听"
                p == null -> "未${if (b.kind == Kind.AUDIO) "听" else "读"} · ${b.chapters}${b.kind.unit}"
                b.kind != Kind.NOVEL -> "${b.kind.verb}到 ${p.chapter + 1}/${b.chapters} ${b.kind.unit}"
                else -> "已读 %.1f%%".format(p.percent * 100)
            }
            return view
        }
    }

    private fun bookMenu(b: BookMeta) {
        val web = if (b.web) arrayOf("更新目录", "缓存后面 ${if (b.kind == Kind.NOVEL) 100 else MEDIA} ${b.kind.unit}") else emptyArray()
        AlertDialog.Builder(this).setTitle(b.title).setItems(arrayOf("重命名", "删除", "多选") + web) { _, w ->
            if (w == 3) { updateToc(b); return@setItems }
            if (w == 4) { cache(b); return@setItems }
            if (w == 2) select(setOf(b.id)) else if (w == 0) {
                val edit = EditText(this).apply { setText(b.title); setSelection(b.title.length); isSingleLine = true }
                val pad = (20 * resources.displayMetrics.density).toInt()
                val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(edit) }
                AlertDialog.Builder(this).setTitle("重命名").setView(box).setNegativeButton("取消", null)
                    .setPositiveButton("确定") { _, _ -> edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let { store.rename(b.id, it); refresh() } }.show()
            } else {
                confirmDelete(listOf(b))
            }
        }.show()
    }

    private fun updateToc(b: BookMeta) {
        // 正在听的时候换目录会错位
        if (Listening.bookId == b.id) Listening.stop()
        val busy = busy("正在更新目录…")
        io.execute {
            val r = runCatching { store.updateWeb(b.id) }
            main.post {
                if (isDestroyed) return@post
                busy.dismiss(); refresh()
                toast(r.fold({ if (it > 0) "新增 $it ${b.kind.unit}" else "目录没有更新" }, { "更新失败，网站没有响应或规则已失效" }))
            }
        }
    }

    /** 睡前先下载好，听的时候就不需要网络 */
    private fun cache(b: BookMeta) {
        var stop = false
        val busy = AlertDialog.Builder(this).setTitle("正在缓存").setMessage("0").setCancelable(false).setNegativeButton("停止") { _, _ -> stop = true }.show()
        net.execute {
            val book = store.open(b.id)
            val from = store.progress(b.id)?.chapter ?: 0
            val range = if (book == null) IntRange.EMPTY else from until minOf(from + if (b.kind == Kind.NOVEL) 100 else MEDIA, book.chapters.size)
            var ok = 0; var bad = 0; var row = 0; var why = ""
            for (i in range) {
                if (stop || isDestroyed || row >= 5) break // 连续失败说明网站不通，不再继续
                if (runCatching { when (b.kind) {
                        Kind.COMIC -> keep(book as WebBook, i) { stop || isDestroyed }
                        Kind.AUDIO -> (book as WebBook).download(i, true) { stop || isDestroyed }
                        Kind.NOVEL -> book!!.load(i)
                    } }.onFailure { e -> (e as? RuleException)?.message?.let { why = it } }.isSuccess) { ok++; row = 0 } else if (!stop) { bad++; row++ }
                main.post { if (!isDestroyed) busy.setMessage("${i - from + 1}/${range.count()}") }
            }
            main.post { if (!isDestroyed) { busy.dismiss(); if (ok == 0 && why.isNotEmpty()) alert("没有缓存", "$why。") else toast("已缓存 $ok ${b.kind.unit}" + if (bad > 0) "，$bad ${b.kind.unit}失败" else "") } }
        }
    }

    /** 漫画要把每张图片都存下来。网址过期的重新取一次 */
    private fun keep(b: WebBook, i: Int, stop: () -> Boolean) {
        fun all(l: List<String>) = l.forEach { if (stop()) throw InterruptedException(); b.picture(it, true) }
        try { all(b.pictures(i)) } catch (e: HttpException) { b.forget(i); all(b.pictures(i)) }
    }

    private fun confirmDelete(list: List<BookMeta>) {
        val one = list.singleOrNull()
        val local = list.filter { !it.web && it.kind == Kind.NOVEL }
        val unknown = local.count { store.source(it.id) == null }
        val also = CheckBox(this).apply { text = "同时删除手机里的原 TXT 文件（无法恢复）"; textSize = 15f }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); if (unknown < local.size) addView(also) }
        val note = when {
            unknown == 0 -> (if (list.any { it.web }) "\n\n从网上加入的，已缓存的内容会一起删除。" else "") + if (list.any { !it.web && it.kind == Kind.AUDIO }) "\n\n手机里的音频文件不会删除。" else ""
            one != null -> "\n\n这本书没有记录原文件的位置，原 TXT 会留在手机里。想连原文件一起删，请先重新导入一次。"
            else -> "\n\n其中 $unknown 本没有记录原文件的位置，它们的原 TXT 会留在手机里。想连原文件一起删，请先重新导入一次。"
        }
        AlertDialog.Builder(this).setTitle(if (one != null) "删除《${one.title}》？" else "删除选中的 ${list.size} 本书？")
            .setMessage("会从书架移除，阅读进度也一起删除。$note")
            .setView(box).setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> delete(list, also.isChecked) }.show()
    }

    private fun delete(list: List<BookMeta>, withSource: Boolean) {
        if (list.any { it.id == Listening.bookId }) Listening.stop()
        val busy = busy("正在删除…")
        io.execute {
            var files = 0
            val kept = ArrayList<String>()
            for (b in list) {
                val r = if (withSource && store.source(b.id) != null && !b.web) store.deleteSource(contentResolver, b.id) else null
                // 原文件没删掉时保留这本书，用户可以重试或改为只从书架删除
                when (r) {
                    BookStore.SourceDeletion.CHANGED -> kept.add("《${b.title}》：原位置的文件内容已经变了，为安全起见没有删除")
                    BookStore.SourceDeletion.DENIED -> kept.add("《${b.title}》：系统不允许删除原文件，可以重新导入一次再试")
                    else -> { if (r == BookStore.SourceDeletion.DELETED) files++; store.delete(b.id) }
                }
            }
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                if (kept.isEmpty()) selected = null
                refresh()
                val n = list.size - kept.size
                if (kept.isNotEmpty()) alert(if (n == 0) "没有删除" else "删除了 $n 本，${kept.size} 本没有删除", kept.joinToString("\n") + "\n\n不勾选“同时删除原文件”，就可以只从书架删除。")
                else toast(if (withSource) "已删除 $n 本，原文件删除了 $files 个" else "已从书架删除 $n 本")
            }
        }
    }

    private fun alert(title: String, message: String) { AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("知道了", null).show() }

    // ---- 导入 ----

    /** Android 11 起，“下载”要单独列出来；更早的系统可以在选文件夹时直接选它 */
    private val folders: List<Pair<String, () -> Unit>> get() =
        if (Build.VERSION.SDK_INT >= 30) listOf("扫描Download（下载）文件夹" to { scanDownloads() }, "扫描其他文件夹" to { pickFolder() }) else listOf("扫描整个文件夹" to { pickFolder() })

    private fun menu(items: List<Pair<String, () -> Unit>>) { AlertDialog.Builder(this).setTitle("导入 TXT").setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }.show() }
    /** 每个文件夹一本有声书，只记住位置，不复制文件 */
    private fun scanAudio(tree: Uri) {
        val busy = busy("正在找音频…")
        io.execute {
            val found = runCatching { AudioFolder.scan(contentResolver, tree) }.getOrDefault(emptyList())
            val done = found.mapNotNull { runCatching { store.addAudio(it) }.getOrNull() }
            main.post {
                if (isDestroyed) return@post
                busy.dismiss(); refresh()
                if (done.isEmpty()) alert("没有找到音频", "这个文件夹里没有 MP3、M4A 等音频文件。")
                else toast(if (done.size == 1) "已加入《${done[0].title}》，共 ${done[0].chapters} 集" else "已加入 ${done.size} 本有声书")
            }
        }
    }

    private fun chooseSource() = if (kind == Kind.AUDIO) launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), AUDIO_FOLDER) else menu(listOf<Pair<String, () -> Unit>>("选择文件（可多选）" to { pickFiles() }) + folders)
    private fun chooseFolder() { if (folders.size > 1) menu(folders) else pickFolder() }

    /** Android 11 起，选文件夹的界面不让选“下载”，只能由用户开启“所有文件访问权限”后直接读 */
    @android.annotation.TargetApi(30)
    private fun scanDownloads() {
        if (Environment.isExternalStorageManager()) { scan(Uri.fromFile(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))); return }
        AlertDialog.Builder(this).setTitle("需要你开启一个权限")
            .setMessage("Android 不让应用在选文件夹时选“下载”，要在系统设置里允许“所有文件访问权限”才能扫描。\n\n应用只用它找“下载”里的 TXT，以及在你要求时删除原文件。扫描完可以随时关掉。\n\n不想开的话，点“选择文件”，在里面打开“下载”，也可以一次选多个。")
            .setNegativeButton("取消", null).setNeutralButton("选择文件") { _, _ -> pickFiles() }
            .setPositiveButton("去开启") { _, _ ->
                @Suppress("DEPRECATION")
                try { startActivityForResult(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null)), ALL_FILES) }
                catch (e: ActivityNotFoundException) { launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), ALL_FILES) }
            }.show()
    }

    private fun pickFiles() = launch(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            // 有些手机把 .txt 识别成 octet-stream，只写 text/plain 会选不中
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), FILES
    )

    private fun pickFolder() = launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), FOLDER)

    @Suppress("DEPRECATION")
    private fun launch(i: Intent, code: Int) = try { startActivityForResult(i, code) } catch (e: ActivityNotFoundException) { toast("系统没有文件选择器") }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        // 系统设置页不返回结果，直接看有没有开启
        if (code == ALL_FILES) { if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) scanDownloads() else toast("没有开启权限，可以改用“选择文件”"); return }
        if (result != RESULT_OK || data == null) return
        if (code == AUDIO_FOLDER) { data.data?.let { keepAccess(it, data.flags); scanAudio(it) }; return }
        if (code == FILES) {
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            uris.forEach { keepAccess(it, data.flags) }
            import(uris)
        } else if (code == FOLDER) data.data?.let { keepAccess(it, data.flags); scan(it) }
    }

    /** 记住访问权限，以后才能按用户要求删除原文件 */
    private fun keepAccess(uri: Uri, flags: Int) {
        val f = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { contentResolver.takePersistableUriPermission(uri, f) }
    }

    private fun scan(tree: Uri) {
        val busy = busy("正在扫描…")
        io.execute {
            val scan = runCatching { findTxt(tree) { t -> main.post { if (!isDestroyed) busy.setMessage(t) } } }.getOrDefault(Scan(emptyList(), 0))
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                if (scan.files.isEmpty()) toast("这个文件夹里没有 TXT 文件") else choose(scan.files, scan.duplicates)
            }
        }
    }

    private class Found(val name: String, val uri: Uri, val size: Long, @Volatile var log: Boolean) {
        @Volatile var id: String? = null
        var imported = false
    }
    private class Scan(val files: List<Found>, val duplicates: Int)

    private fun choose(all: List<Found>, duplicates: Int) {
        val view = layoutInflater.inflate(R.layout.dialog_import, null)
        val list = view.findViewById<ListView>(R.id.list)
        val selectAll = view.findViewById<CheckBox>(R.id.select_all)
        val logs = view.findViewById<TextView>(R.id.logs)
        val logCount = all.count { it.log }
        var showLogs = logCount == all.size
        var shown = emptyList<Found>()
        val picked = HashSet<Uri>()
        view.findViewById<TextView>(R.id.duplicates).apply { visibility = if (duplicates > 0) View.VISIBLE else View.GONE; text = "已合并 $duplicates 个内容重复的文件" }
        val dialog = AlertDialog.Builder(this).setTitle("导入 TXT").setView(view).setNegativeButton("取消", null)
            .setPositiveButton("导入") { _, _ -> import(all.filter { it.uri in picked }.map { it.uri }) }.show()

        fun update() {
            val n = picked.size
            selectAll.isChecked = shown.isNotEmpty() && shown.all { it.uri in picked }
            selectAll.text = "全选（已选 $n / ${shown.size}）"
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply { isEnabled = n > 0; text = if (n > 0) "导入 $n 本" else "导入" }
            shown.forEachIndexed { i, f -> list.setItemChecked(i, f.uri in picked) }
        }
        fun rebuild() {
            shown = all.filter { showLogs || !it.log }
            // 隐藏起来的日志不能还处于选中状态
            picked.retainAll(shown.mapTo(HashSet()) { it.uri })
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, shown.map { it.name + if (it.imported) "（已导入）" else "" })
            logs.visibility = if (logCount == 0) View.GONE else View.VISIBLE
            logs.text = if (showLogs) "列表里有 $logCount 个疑似日志 · 点这里隐藏" else "已排除 $logCount 个日志文件 · 点这里查看"
            update()
        }
        list.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        list.setOnItemClickListener { _, _, i, _ -> shown[i].uri.let { if (!picked.remove(it)) picked.add(it) }; update() }
        selectAll.setOnClickListener { if (selectAll.isChecked) picked.addAll(shown.map { it.uri }) else picked.clear(); update() }
        logs.setOnClickListener { showLogs = !showLogs; rebuild() }
        all.filter { !it.log && !it.imported }.let { if (it.size <= 20) picked.addAll(it.map { f -> f.uri }) }
        rebuild()
    }

    /** 直接读文件夹，用于“下载” */
    private fun listFiles(top: File): List<Found> {
        val all = ArrayList<Found>()
        val queue = ArrayDeque(listOf(Triple(top, 0, false)))
        while (queue.isNotEmpty() && all.size < 2000) {
            val (dir, depth, log) = queue.removeFirst()
            for (f in dir.listFiles().orEmpty()) {
                if (f.isDirectory) { if (depth < 6) queue.add(Triple(f, depth + 1, log || LogFilter.isLogFolder(f.name))) }
                else if (f.name.endsWith(".txt", true)) all.add(Found(f.name, Uri.fromFile(f), f.length(), log || LogFilter.isLogName(f.name)))
            }
        }
        return all
    }

    private fun listTree(tree: Uri): List<Found> {
        class Dir(val id: String, val depth: Int, val log: Boolean)
        val all = ArrayList<Found>()
        val queue = ArrayDeque(listOf(Dir(DocumentsContract.getTreeDocumentId(tree), 0, false)))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
        while (queue.isNotEmpty() && all.size < 2000) {
            val dir = queue.removeFirst()
            runCatching {
                contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir.id), cols, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (dir.depth < 6) queue.add(Dir(c.getString(0), dir.depth + 1, dir.log || LogFilter.isLogFolder(name)))
                        } else if (name.endsWith(".txt", true)) {
                            all.add(Found(name, DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), if (c.isNull(3)) -1 else c.getLong(3), dir.log || LogFilter.isLogName(name)))
                        }
                    }
                }
            } // 个别子目录读不了就跳过
        }
        return all
    }

    private fun findTxt(from: Uri, status: (String) -> Unit): Scan {
        val all = if (from.scheme == "file") listFiles(File(from.path!!)) else listTree(from)
        // 只有大小相同的文件才可能内容相同，所以不必把每个文件都读一遍
        val shelf = store.list()
        val ids = shelf.mapTo(HashSet()) { it.id }
        val sizes = shelf.mapTo(HashSet()) { it.bytes }
        val oldTitles = shelf.filter { it.bytes == 0L }.mapTo(HashSet()) { it.title }
        val sources = store.importedSources()
        val sameSize = all.groupingBy { it.size }.eachCount()
        // 文件极多时到点就停，剩下的只按名字判断；重复的在导入时还会再挡一次
        val deadline = SystemClock.elapsedRealtime() + 45_000
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(4)
        for (f in all) pool.execute {
            if (SystemClock.elapsedRealtime() < deadline) {
                if (!f.log) f.log = LogFilter.isLogContent(head(f.uri))
                if (f.size < 0 || sameSize[f.size]!! > 1 || f.size in sizes || f.name.dropLast(4).trim() in oldTitles) f.id = store.contentId(contentResolver, f.uri)
            }
            count.incrementAndGet().let { if (it % 10 == 0) status("正在检查 $it/${all.size}…") }
        }
        pool.shutdown()
        pool.awaitTermination(5, TimeUnit.MINUTES)
        all.forEach { it.imported = it.uri.toString() in sources || it.id in ids }
        // 同样的内容只留一份：优先留已导入的那个文件，其次不像日志的、名字短的
        val files = all.sortedWith(compareBy({ it.uri.toString() !in sources }, { it.log }, { it.name.length }, { it.name })).distinctBy { it.id ?: it.uri.toString() }.sortedBy { it.name }
        return Scan(files, all.count { !it.log } - files.count { !it.log })
    }

    /** 文件开头 4 KB。判断日志只看数字和符号，截断或编码不准都没关系 */
    private fun head(uri: Uri): String = runCatching {
        contentResolver.openInputStream(uri)!!.use { s -> val b = ByteArray(4096); val n = s.read(b); if (n > 0) TextDecoder.decode(b.copyOf(n)) else "" }
    }.getOrDefault("")

    private fun import(uris: List<Uri>, openAfter: Boolean = false) {
        val busy = busy("正在导入…")
        io.execute {
            val before = store.list().mapTo(HashSet()) { it.id }
            val done = ArrayList<BookMeta>()
            val failed = ArrayList<String>()
            uris.forEachIndexed { i, u ->
                if (uris.size > 1) main.post { if (!isDestroyed) busy.setMessage("正在导入 ${i + 1}/${uris.size}…") }
                try { done.add(store.import(contentResolver, u)) }
                catch (e: Exception) { failed.add("${BookStore.displayName(contentResolver, u)}：${(e as? ImportException)?.message ?: "读取失败"}") }
                catch (e: OutOfMemoryError) { failed.add("${BookStore.displayName(contentResolver, u)}：文件太大，内存不足") }
            }
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                if (done.isNotEmpty()) { kind = Kind.NOVEL; prefs.shelf = kind.ordinal }
                refresh()
                if (failed.isNotEmpty()) AlertDialog.Builder(this).setTitle("${failed.size} 个文件没有导入").setMessage(failed.joinToString("\n")).setPositiveButton("知道了", null).show()
                else if (openAfter && done.size == 1) open(done[0])
                else {
                    val fresh = done.distinctBy { it.id }.filter { it.id !in before }
                    val again = done.size - fresh.size
                    toast(when {
                        fresh.isEmpty() -> "书架上已经有了，没有重复导入"
                        done.size == 1 -> "已导入，共 ${done[0].chapters} 章"
                        else -> "已导入 ${fresh.size} 本" + if (again > 0) "，跳过 $again 个重复" else ""
                    })
                }
            }
        }
    }

    private fun busy(s: String): AlertDialog = AlertDialog.Builder(this).setMessage(s).setCancelable(false).show()

    private companion object {
        const val FILES = 1
        const val FOLDER = 2
        const val ALL_FILES = 3
        const val AUDIO_FOLDER = 4
        /** 漫画和有声书一次缓存多少；文件大，不能像小说那样一下一百章 */
        const val MEDIA = 20
        val io = Executors.newSingleThreadExecutor()!!
        val net = Executors.newSingleThreadExecutor()!!
    }
}
