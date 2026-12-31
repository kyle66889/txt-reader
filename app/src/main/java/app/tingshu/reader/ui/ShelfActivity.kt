package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.core.LogFilter
import app.tingshu.reader.core.TextDecoder
import app.tingshu.reader.data.*
import app.tingshu.reader.tts.Listening
import java.util.concurrent.Executors

/** 书架 */
class ShelfActivity : Activity(), Listening.Listener {
    private val store by lazy { BookStore.get(this) }
    private val main = Handler(Looper.getMainLooper())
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
        findViewById<View>(R.id.empty_add).setOnClickListener { pickFiles() }
        findViewById<View>(R.id.empty_folder).setOnClickListener { pickFolder() }
        findViewById<GridView>(R.id.grid).apply {
            emptyView = this@ShelfActivity.findViewById(R.id.empty)
            adapter = this@ShelfActivity.adapter
            setOnItemClickListener { _, _, i, _ -> startActivity(ReaderActivity.intent(this@ShelfActivity, books[i].id)) }
            setOnItemLongClickListener { _, _, i, _ -> bookMenu(books[i]); true }
        }
        findViewById<View>(R.id.player_open).setOnClickListener { Listening.bookId?.let { startActivity(ReaderActivity.intent(this, it)) } }
        findViewById<View>(R.id.player_toggle).setOnClickListener { Listening.toggle() }
        findViewById<View>(R.id.player_exit).setOnClickListener { Listening.stop() }
        if (state == null) handleIntent(intent)
    }

    override fun onStart() { super.onStart(); Listening.add(this); onListeningChanged() }
    override fun onStop() { Listening.remove(this); super.onStop() }

    private var bottomInset = 0
    private var listeningBook: String? = null
    private var playerState: List<Any?>? = null

    /** 底部悬浮播放条 */
    override fun onListeningChanged() {
        // 朗读时每个词都会回调一次，没有变化就不重复刷新
        val state = listOf(Listening.bookId, Listening.playing, Listening.chapterTitle, bottomInset)
        if (state == playerState) return
        playerState = state
        val dp = resources.displayMetrics.density
        val on = Listening.active
        findViewById<View>(R.id.player).apply {
            visibility = if (on) View.VISIBLE else View.GONE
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
            contentDescription = if (Listening.playing) "暂停" else "继续朗读"
        }
        if (listeningBook != Listening.bookId) { listeningBook = Listening.bookId; refresh() }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }

    /** 从文件管理器用本应用打开 TXT */
    private fun handleIntent(i: Intent) { if (i.action == Intent.ACTION_VIEW) i.data?.let { import(listOf(it), openAfter = true) } }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() { books = store.list(); adapter.notifyDataSetChanged() }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = books.size
        override fun getItem(i: Int) = books[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup): View {
            val view = v ?: layoutInflater.inflate(R.layout.item_book, parent, false)
            val b = books[i]
            view.findViewById<CoverView>(R.id.cover).title = b.title
            view.findViewById<TextView>(R.id.title).text = b.title
            val p = store.progress(b.id)
            view.findViewById<TextView>(R.id.info).text = when {
                Listening.bookId == b.id -> "正在听"
                p == null -> "未读 · ${b.chapters}章"
                else -> "已读 %.1f%%".format(p.percent * 100)
            }
            return view
        }
    }

    private fun bookMenu(b: BookMeta) {
        AlertDialog.Builder(this).setTitle(b.title).setItems(arrayOf("重命名", "从书架删除")) { _, w ->
            if (w == 0) {
                val edit = EditText(this).apply { setText(b.title); setSelection(b.title.length); isSingleLine = true }
                val pad = (20 * resources.displayMetrics.density).toInt()
                val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(edit) }
                AlertDialog.Builder(this).setTitle("重命名").setView(box).setNegativeButton("取消", null)
                    .setPositiveButton("确定") { _, _ -> edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let { store.rename(b.id, it); refresh() } }.show()
            } else {
                confirmDelete(b)
            }
        }.show()
    }

    private fun confirmDelete(b: BookMeta) {
        val known = store.source(b.id) != null
        val also = CheckBox(this).apply { text = "同时删除手机里的原 TXT 文件（无法恢复）"; textSize = 15f }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); if (known) addView(also) }
        AlertDialog.Builder(this).setTitle("删除《${b.title}》？")
            .setMessage(if (known) "会从书架移除，阅读进度也一起删除。" else "会从书架移除，阅读进度也一起删除。\n\n这本书没有记录原文件的位置，原 TXT 会留在手机里。想连原文件一起删，请先重新导入一次。")
            .setView(box).setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                if (Listening.bookId == b.id) Listening.stop()
                if (also.isChecked) deleteWithSource(b) else { store.delete(b.id); refresh(); toast("已从书架删除") }
            }.show()
    }

    private fun deleteWithSource(b: BookMeta) = io.execute {
        val r = store.deleteSource(contentResolver, b.id)
        // 原文件没删掉时保留这本书，用户可以重试或改为只从书架删除
        val gone = r == BookStore.SourceDeletion.DELETED || r == BookStore.SourceDeletion.MISSING
        if (gone) store.delete(b.id)
        main.post {
            if (isDestroyed) return@post
            refresh()
            when (r) {
                BookStore.SourceDeletion.DELETED -> toast("书和原文件都已删除")
                BookStore.SourceDeletion.MISSING -> toast("已从书架删除；原文件早已不在手机里")
                BookStore.SourceDeletion.CHANGED -> alert("没有删除", "原位置的文件内容已经变了，和这本书不是同一个文件，为安全起见没有删除。可以只从书架删除。")
                BookStore.SourceDeletion.DENIED -> alert("没有删除", "系统不允许删除这个原文件。可以重新导入一次再试，或在文件管理器里删除。")
            }
        }
    }

    private fun alert(title: String, message: String) { AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("知道了", null).show() }

    // ---- 导入 ----

    private fun chooseSource() = AlertDialog.Builder(this).setTitle("导入 TXT").setItems(arrayOf("选择文件（可多选）", "扫描整个文件夹")) { _, w -> if (w == 0) pickFiles() else pickFolder() }.show()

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
        if (result != RESULT_OK || data == null) return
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
            val found = runCatching { findTxt(tree) }.getOrDefault(emptyList())
            val imported = store.importedSources()
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                if (found.isEmpty()) toast("这个文件夹里没有 TXT 文件") else choose(found, imported)
            }
        }
    }

    private class Found(val name: String, val uri: Uri, val log: Boolean)

    private fun choose(all: List<Found>, imported: Set<String>) {
        val view = layoutInflater.inflate(R.layout.dialog_import, null)
        val list = view.findViewById<ListView>(R.id.list)
        val selectAll = view.findViewById<CheckBox>(R.id.select_all)
        val logs = view.findViewById<TextView>(R.id.logs)
        val logCount = all.count { it.log }
        var showLogs = logCount == all.size
        var shown = emptyList<Found>()
        val picked = HashSet<Uri>()
        fun isNew(f: Found) = f.uri.toString() !in imported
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
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, shown.map { it.name + if (isNew(it)) "" else "（已导入）" })
            logs.visibility = if (logCount == 0) View.GONE else View.VISIBLE
            logs.text = if (showLogs) "列表里有 $logCount 个疑似日志 · 点这里隐藏" else "已排除 $logCount 个日志文件 · 点这里查看"
            update()
        }
        list.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        list.setOnItemClickListener { _, _, i, _ -> shown[i].uri.let { if (!picked.remove(it)) picked.add(it) }; update() }
        selectAll.setOnClickListener { if (selectAll.isChecked) picked.addAll(shown.map { it.uri }) else picked.clear(); update() }
        logs.setOnClickListener { showLogs = !showLogs; rebuild() }
        all.filter { !it.log && isNew(it) }.let { if (it.size <= 20) picked.addAll(it.map { f -> f.uri }) }
        rebuild()
    }

    private fun findTxt(tree: Uri): List<Found> {
        class Dir(val id: String, val depth: Int, val log: Boolean)
        val out = ArrayList<Found>()
        val queue = ArrayDeque(listOf(Dir(DocumentsContract.getTreeDocumentId(tree), 0, false)))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        // 文件极多时不再逐个看内容，只按名字判断，免得等太久
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (queue.isNotEmpty() && out.size < 2000) {
            val dir = queue.removeFirst()
            runCatching {
                contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir.id), cols, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (dir.depth < 6) queue.add(Dir(c.getString(0), dir.depth + 1, dir.log || LogFilter.isLogFolder(name)))
                        } else if (name.endsWith(".txt", true)) {
                            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                            val log = dir.log || LogFilter.isLogName(name) || (SystemClock.elapsedRealtime() < deadline && LogFilter.isLogContent(head(uri)))
                            out.add(Found(name, uri, log))
                        }
                    }
                }
            } // 个别子目录读不了就跳过
        }
        return out.sortedBy { it.name }
    }

    /** 文件开头 4 KB。判断日志只看数字和符号，截断或编码不准都没关系 */
    private fun head(uri: Uri): String = runCatching {
        contentResolver.openInputStream(uri)!!.use { s -> val b = ByteArray(4096); val n = s.read(b); if (n > 0) TextDecoder.decode(b.copyOf(n)) else "" }
    }.getOrDefault("")

    private fun import(uris: List<Uri>, openAfter: Boolean = false) {
        val busy = busy("正在导入…")
        io.execute {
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
                refresh()
                if (failed.isNotEmpty()) AlertDialog.Builder(this).setTitle("${failed.size} 个文件没有导入").setMessage(failed.joinToString("\n")).setPositiveButton("知道了", null).show()
                else if (openAfter && done.size == 1) startActivity(ReaderActivity.intent(this, done[0].id))
                else toast(if (done.size == 1) "已导入，共 ${done[0].chapters} 章" else "已导入 ${done.size} 本")
            }
        }
    }

    private fun busy(s: String): AlertDialog = AlertDialog.Builder(this).setMessage(s).setCancelable(false).show()

    private companion object {
        const val FILES = 1
        const val FOLDER = 2
        val io = Executors.newSingleThreadExecutor()!!
    }
}
