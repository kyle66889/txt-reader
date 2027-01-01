package app.tingshu.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.content.ComponentName
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.view.View
import android.widget.*
import app.tingshu.reader.web.Kind
import app.tingshu.reader.data.*
import app.tingshu.reader.data.BookStore.SourceDeletion
import app.tingshu.reader.ui.ShelfActivity
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

/** 以真实目录为后端的文件提供者，代替手机的存储 */
class DiskProvider : DocumentsProvider() {
    companion object { lateinit var root: File; const val AUTHORITY = "test.docs" }
    private val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE)
    private fun at(id: String) = if (id == "ROOT") root else File(root, id)
    private fun MatrixCursor.put(f: File) = addRow(arrayOf(f.relativeTo(root).path, f.name, if (f.isDirectory) Document.MIME_TYPE_DIR else "text/plain", Document.FLAG_SUPPORTS_DELETE, f.length()))
    override fun onCreate() = true
    override fun queryRoots(p: Array<out String>?): Cursor = MatrixCursor(arrayOf())
    override fun queryDocument(id: String, p: Array<out String>?): Cursor = MatrixCursor(cols).apply { File(root, id).let { if (it.exists()) put(it) } }
    override fun queryChildDocuments(id: String, p: Array<out String>?, o: String?): Cursor = MatrixCursor(cols).apply { at(id).listFiles()!!.sorted().forEach { put(it) } }
    override fun openDocument(id: String, mode: String, s: CancellationSignal?): ParcelFileDescriptor = ParcelFileDescriptor.open(File(root, id), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun isChildDocument(parent: String, id: String) = true
    override fun deleteDocument(id: String) { check(File(root, id).delete()) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImportTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = BookStore.get(app)
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var dir: File
    private val tree get() = DocumentsContract.buildTreeDocumentUri(DiskProvider.AUTHORITY, "ROOT")

    @Before fun setUp() {
        for (c in listOf(BookStore::class.java, Prefs::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        dir = File(app.cacheDir, "disk").apply { mkdirs() }
        DiskProvider.root = dir
        val info = ProviderInfo().apply {
            authority = DiskProvider.AUTHORITY; name = DiskProvider::class.java.name; packageName = app.packageName; applicationInfo = app.applicationInfo
            exported = true; grantUriPermissions = true; readPermission = android.Manifest.permission.MANAGE_DOCUMENTS; writePermission = readPermission
        }
        Robolectric.buildContentProvider(DiskProvider::class.java).create(info)
        shadowOf(app.packageManager).apply {
            addOrUpdateProvider(info)
            addIntentFilterForProvider(ComponentName(info.packageName, info.name), IntentFilter(DocumentsContract.PROVIDER_INTERFACE))
        }
        for (i in 1..23) File(dir, "小说%02d.txt".format(i)).writeText("第一章 甲\n正文$i。\n第二章 乙\n正文。")
        File(dir, "deep/er").mkdirs(); File(dir, "deep/er/santi.TXT").writeText("第一章 科学边界\n正文。")
        File(dir, "2026-12-30.txt").writeText("第一章 看起来像小说\n正文。")
        File(dir, "20261231_app.txt").writeText("x")
        File(dir, "运行记录.txt").writeText((10..40).joinToString("\n") { "2026-12-31 10:00:$it INFO start" })
        File(dir, "logs").mkdirs(); File(dir, "logs/abc.txt").writeText("yy")
        File(dir, "图片.jpg").writeText("x")
    }

    private fun settle(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond() && System.currentTimeMillis() < end) { main.idle(); Thread.sleep(20) }
        main.idle(); assertTrue(cond())
    }

    private fun shelf() = Robolectric.buildActivity(ShelfActivity::class.java).setup().get()
    private val dialog get() = ShadowAlertDialog.getLatestAlertDialog()

    private fun scan(a: Activity): AlertDialog {
        a.findViewById<View>(R.id.empty_folder).performClick(); shadowOf(dialog).clickOnItem(1)
        val started = shadowOf(a).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, started.action)
        shadowOf(a).receiveResult(started, Activity.RESULT_OK, Intent().setData(tree).addFlags(3))
        settle { dialog?.findViewById<View>(R.id.select_all) != null && dialog.isShowing }
        return dialog
    }

    private fun AlertDialog.names() = findViewById<ListView>(R.id.list).adapter.let { x -> (0 until x.count).map { x.getItem(it).toString() } }
    private val AlertDialog.ok get() = getButton(AlertDialog.BUTTON_POSITIVE)
    private val AlertDialog.all get() = findViewById<CheckBox>(R.id.select_all)

    @Test fun scanExcludesLogsAndSelectsAll() {
        val a = shelf()
        val d = scan(a)
        assertEquals(24, d.names().size); assertTrue("santi.TXT" in d.names())
        assertEquals("已排除 4 个日志文件 · 点这里查看", d.findViewById<TextView>(R.id.logs).text)
        // 超过 20 本默认不选；点一下全选
        assertFalse(d.ok.isEnabled); assertFalse(d.all.isChecked)
        d.all.performClick(); assertEquals("导入 24 本", d.ok.text); assertTrue(d.all.isChecked)
        val l = d.findViewById<ListView>(R.id.list)
        l.performItemClick(l, 0, 0); assertEquals("导入 23 本", d.ok.text); assertFalse(d.all.isChecked)
        d.all.performClick(); assertEquals("导入 24 本", d.ok.text)
        // 查看日志，全选后再隐藏：隐藏的日志不能被偷偷导入
        d.findViewById<View>(R.id.logs).performClick(); assertEquals(28, d.names().size); assertFalse(d.all.isChecked)
        d.all.performClick(); assertEquals("导入 28 本", d.ok.text)
        d.findViewById<View>(R.id.logs).performClick(); assertEquals("导入 24 本", d.ok.text)
        d.all.performClick(); assertFalse(d.ok.isEnabled); d.all.performClick()
        System.getProperty("shots").orEmpty().ifEmpty { null }?.let { p ->
            val v = d.window!!.decorView
            val b = android.graphics.Bitmap.createBitmap(v.width, v.height, android.graphics.Bitmap.Config.ARGB_8888); v.draw(android.graphics.Canvas(b))
            File(p, "12-import.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        d.ok.performClick(); settle { store.list().size == 24 }
        // 再扫一次：已导入的有标注，默认不选
        val again = scan(a)
        assertTrue(again.names().all { it.endsWith("（已导入）") }); assertFalse(again.ok.isEnabled)
    }

    private fun importOne(name: String): BookMeta = store.import(app.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, name))

    private fun confirmDelete(a: Activity, tick: Boolean?) {
        val g = a.findViewById<GridView>(R.id.grid)
        g.onItemLongClickListener!!.onItemLongClick(g, null, 0, 0)
        shadowOf(dialog).clickOnItem(1); main.idle()
        val box = dialog.window!!.decorView.let { v -> ArrayList<View>().also { v.findViewsWithText(it, "同时删除", View.FIND_VIEWS_WITH_TEXT) } }.firstOrNull() as CheckBox?
        if (tick == null) assertNull(box) else { assertFalse("默认不删原文件", box!!.isChecked); box.isChecked = tick }
        dialog.ok.performClick()
    }

    @Test fun deletesShelfOnlyByDefault() {
        importOne("小说01.txt"); val a = shelf()
        confirmDelete(a, false); settle { store.list().isEmpty() }
        assertTrue(File(dir, "小说01.txt").exists())
    }

    @Test fun deletesOriginalWhenTicked() {
        importOne("小说01.txt"); val a = shelf()
        confirmDelete(a, true); settle { store.list().isEmpty() }
        assertFalse(File(dir, "小说01.txt").exists()); assertTrue(File(dir, "小说02.txt").exists())
    }

    @Test fun neverDeletesAnotherFile() {
        val m = importOne("小说01.txt"); File(dir, "小说01.txt").writeText("用户后来换了内容")
        assertEquals(SourceDeletion.CHANGED, store.deleteSource(app.contentResolver, m.id))
        assertTrue(File(dir, "小说01.txt").exists())
        val a = shelf(); confirmDelete(a, true); settle { shadowOf(dialog).title == "没有删除" }
        assertEquals("书也保留", 1, store.list().size)
        File(dir, "小说01.txt").delete()
        assertEquals(SourceDeletion.MISSING, store.deleteSource(app.contentResolver, m.id))
    }

    @Test fun booksWithoutKnownSource() {
        store.import(app.contentResolver, Uri.fromFile(File(dir, "小说03.txt"))); val a = shelf()
        confirmDelete(a, null); settle { store.list().isEmpty() }
        assertTrue(File(dir, "小说03.txt").exists())
    }

    private fun shot(v: View, name: String) {
        if (v.width == 0) return
        val p = System.getProperty("shots").orEmpty().ifEmpty { return }
        val b = android.graphics.Bitmap.createBitmap(v.width, v.height, android.graphics.Bitmap.Config.ARGB_8888); v.draw(android.graphics.Canvas(b))
        File(p, name).outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun mergesDuplicates() {
        File(dir, "小说01.txt").copyTo(File(dir, "deep/小说01 (1).txt")); File(dir, "小说02.txt").copyTo(File(dir, "另一个名字.txt"))
        val a = shelf(); val d = scan(a)
        assertEquals(24, d.names().size); assertEquals("已合并 2 个内容重复的文件", d.findViewById<TextView>(R.id.duplicates).text)
        assertTrue("小说01.txt" in d.names() && "小说02.txt" in d.names())
        shot(d.window!!.decorView, "13-duplicates.png")
        d.all.performClick(); d.ok.performClick(); settle { store.list().size == 24 }
        // 书架上已有的内容，换了文件名也认得出来
        File(dir, "小说05.txt").renameTo(File(dir, "改过名.txt"))
        assertTrue("改过名.txt（已导入）" in scan(a).names())
    }

    @Test fun scansDownloadsWithPermission() {
        val down = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).apply { deleteRecursively(); mkdirs() }
        File(dir, "小说01.txt").copyTo(File(down, "下载的书.txt")); File(dir, "小说02.txt").copyTo(File(down, "QQ/里面的.txt")); File(down, "2026-12-30.txt").writeText("x")
        org.robolectric.shadows.ShadowEnvironment.addExternalDir("disk0")
        fun allow(mode: Int) = shadowOf(app.getSystemService(android.app.AppOpsManager::class.java)).setMode("android:manage_external_storage", android.os.Process.myUid(), app.packageName, mode)
        allow(android.app.AppOpsManager.MODE_IGNORED)
        val a = shelf()
        // 没有权限：先说明原因，再去系统设置；回来仍没开就不扫描
        a.findViewById<View>(R.id.empty_folder).performClick(); shadowOf(dialog).clickOnItem(0)
        assertEquals("需要你开启一个权限", shadowOf(dialog).title); dialog.ok.performClick(); main.idle()
        val asked = shadowOf(a).nextStartedActivityForResult.intent
        assertEquals(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, asked.action)
        shadowOf(a).receiveResult(asked, Activity.RESULT_CANCELED, null)
        assertNull(dialog.findViewById<View>(R.id.select_all))

        allow(android.app.AppOpsManager.MODE_ALLOWED)
        run {
            a.findViewById<View>(R.id.empty_folder).performClick(); shadowOf(dialog).clickOnItem(0)
            settle { dialog.findViewById<View>(R.id.select_all) != null }
            assertEquals(listOf("下载的书.txt", "里面的.txt"), dialog.names().sorted())
            dialog.ok.performClick(); settle { store.list().size == 2 }
            val m = store.list().first { it.title == "下载的书" }
            assertEquals(SourceDeletion.DELETED, store.deleteSource(app.contentResolver, m.id))
            assertFalse(File(down, "下载的书.txt").exists()); assertTrue(File(down, "QQ/里面的.txt").exists())
        }
    }

    @Test fun recognisesBooksFromVersion10() {
        val id = importOne("小说05.txt").id
        val f = File(app.filesDir, "books/$id/meta.json"); f.writeText(org.json.JSONObject(f.readText()).apply { remove("bytes") }.toString())
        app.getSharedPreferences("sources", 0).edit().clear().commit()
        val d = scanFromMenu(shelf())
        assertTrue("小说05.txt（已导入）" in d.names()); assertEquals(1, d.names().count { "已导入" in it })
        importOne("小说05.txt"); assertTrue(store.list()[0].bytes > 0); assertEquals(1, store.list().size)
    }

    /** 有声书架：空书架的按钮和右上角的加号都是选音频文件夹；删除时不动手机里的音频 */
    @Test fun importsAnAudioFolder() {
        for (n in listOf("第10集.mp3", "第2集.m4a", "第1集.mp3")) File(dir, n).writeText("x")
        Prefs.get(app).shelf = Kind.AUDIO.ordinal
        val a = shelf()
        for (button in listOf(R.id.empty_add, R.id.add)) {
            a.findViewById<View>(button).performClick()
            val started = shadowOf(a).nextStartedActivityForResult.intent
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, started.action)
            shadowOf(a).receiveResult(started, Activity.RESULT_OK, Intent().setData(tree).addFlags(3)); settle { store.list().isNotEmpty() && a.findViewById<GridView>(R.id.grid).count == 1 }
        }
        val b = store.list().single(); assertEquals(3, b.chapters); assertEquals(listOf("第1集", "第2集", "第10集"), store.open(b.id)!!.chapters.map { it.title })
        assertTrue((store.open(b.id) as AudioBook).track(2).uri.toString().contains("%E7%AC%AC10%E9%9B%86.mp3"))
        val g = a.findViewById<GridView>(R.id.grid); g.onItemLongClickListener!!.onItemLongClick(g, g.getChildAt(0), 0, 0); shadowOf(dialog).clickOnItem(1)
        assertTrue(shadowOf(dialog).message.toString().contains("音频文件不会删除") || dialog.findViewById<TextView>(R.id.message)?.text?.contains("音频文件不会删除") == true)
        dialog.ok.performClick(); settle { store.list().isEmpty() }; assertTrue(File(dir, "第10集.mp3").exists())
    }

    private fun scanFromMenu(a: Activity): AlertDialog {
        a.findViewById<View>(R.id.add).performClick(); shadowOf(dialog).clickOnItem(2)
        val started = shadowOf(a).nextStartedActivityForResult.intent
        shadowOf(a).receiveResult(started, Activity.RESULT_OK, Intent().setData(tree).addFlags(3))
        settle { dialog?.findViewById<View>(R.id.select_all) != null }
        return dialog
    }

    private fun box() = ArrayList<View>().also { dialog.window!!.decorView.findViewsWithText(it, "同时删除", View.FIND_VIEWS_WITH_TEXT) }.firstOrNull() as CheckBox?

    @Test fun selectAllAndDelete() {
        for (i in 1..5) importOne("小说0$i.txt")
        val a = shelf()
        fun v(id: Int) = a.findViewById<TextView>(id)
        assertEquals(View.GONE, v(R.id.delete_selected).visibility)
        v(R.id.manage).performClick(); assertFalse(v(R.id.delete_selected).isEnabled)
        v(R.id.shelf_all).performClick(); assertEquals("删除 5 本", v(R.id.delete_selected).text); assertEquals("全不选", v(R.id.shelf_all).text)
        val g = a.findViewById<GridView>(R.id.grid)
        g.performItemClick(g, 0, 0); assertEquals("已选 4 本", v(R.id.shelf_title).text); assertNull(shadowOf(a).nextStartedActivity)
        main.idle(); shot(a.window.decorView, "14-select.png")
        v(R.id.delete_selected).performClick(); assertFalse(box()!!.isChecked); box()!!.isChecked = true
        main.idle(); shot(dialog.window!!.decorView, "15-delete.png")
        dialog.ok.performClick(); settle { store.list().size == 1 && v(R.id.shelf_title).visibility == View.GONE }
        assertEquals("只剩没选的那本的原文件", 1, (1..5).count { File(dir, "小说0$it.txt").exists() })
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.tabs).visibility); assertEquals(View.GONE, v(R.id.delete_selected).visibility)
        // 返回键退出多选，不退出应用
        v(R.id.manage).performClick(); @Suppress("DEPRECATION") a.onBackPressed(); assertFalse(a.isFinishing); assertEquals(View.VISIBLE, a.findViewById<View>(R.id.tabs).visibility)
    }

    @Test fun batchKeepsBooksWhoseFileChanged() {
        importOne("小说01.txt"); importOne("小说02.txt"); File(dir, "小说02.txt").writeText("换了")
        val a = shelf(); a.findViewById<View>(R.id.manage).performClick(); a.findViewById<View>(R.id.shelf_all).performClick()
        a.findViewById<View>(R.id.delete_selected).performClick(); box()!!.isChecked = true; dialog.ok.performClick()
        settle { shadowOf(dialog).title == "删除了 1 本，1 本没有删除" }
        assertEquals("小说02", store.list().single().title); assertTrue(File(dir, "小说02.txt").exists())
    }
}
