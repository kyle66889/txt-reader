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
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.*
import app.tingshu.reader.tts.Listening
import java.util.concurrent.Executors

/** 书架 */
class ShelfActivity : Activity() {
    private val store by lazy { BookStore.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private var books: List<BookMeta> = emptyList()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_shelf)
        edgeToEdge { b ->
            findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0)
            findViewById<View>(R.id.grid).let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, b.bottom + (24 * resources.displayMetrics.density).toInt()) }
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
        if (state == null) handleIntent(intent)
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
                AlertDialog.Builder(this).setTitle("删除《${b.title}》？").setMessage("阅读进度也会一起删除。手机里的原 TXT 文件不受影响。").setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ -> if (Listening.bookId == b.id) Listening.stop(); store.delete(b.id); refresh() }.show()
            }
        }.show()
    }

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
            import(if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data))
        } else if (code == FOLDER) data.data?.let { scan(it) }
    }

    private fun scan(tree: Uri) {
        val busy = busy("正在扫描…")
        io.execute {
            val found = runCatching { findTxt(tree) }.getOrDefault(emptyList())
            main.post {
                if (isDestroyed) return@post
                busy.dismiss()
                if (found.isEmpty()) { toast("这个文件夹里没有 TXT 文件"); return@post }
                val on = BooleanArray(found.size) { found.size <= 20 }
                AlertDialog.Builder(this).setTitle("找到 ${found.size} 个 TXT")
                    .setMultiChoiceItems(found.map { it.first }.toTypedArray(), on) { _, i, c -> on[i] = c }
                    .setNegativeButton("取消", null)
                    .setPositiveButton("导入") { _, _ -> found.filterIndexed { i, _ -> on[i] }.map { it.second }.let { if (it.isNotEmpty()) import(it) } }.show()
            }
        }
    }

    private fun findTxt(tree: Uri): List<Pair<String, Uri>> {
        val out = ArrayList<Pair<String, Uri>>()
        val queue = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree) to 0))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        while (queue.isNotEmpty() && out.size < 2000) {
            val (id, depth) = queue.removeFirst()
            contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) { if (depth < 6) queue.add(c.getString(0) to depth + 1) }
                    else if (name.endsWith(".txt", true)) out.add(name to DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)))
                }
            }
        }
        return out.sortedBy { it.first }
    }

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
