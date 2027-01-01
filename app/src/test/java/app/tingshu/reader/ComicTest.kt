package app.tingshu.reader

import android.app.Activity
import android.app.Application
import android.graphics.*
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.*
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.ui.*
import app.tingshu.reader.web.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 测试环境里的分块解码只给空白图，让它失败，走整张解码 */
@Implements(BitmapRegionDecoder::class)
class NoRegions { companion object { @JvmStatic @Implementation fun newInstance(path: String, share: Boolean): BitmapRegionDecoder = throw java.io.IOException(path) } }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi", shadows = [NoRegions::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComicTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    init { for (c in listOf(BookStore::class.java, Prefs::class.java, SourceStore::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null) }
    private val books = BookStore.get(app)
    private val sources = SourceStore.get(app)
    private val main = shadowOf(Looper.getMainLooper())
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    /** 图片网址里的签名；换了以后旧网址就是 403 */
    @Volatile private var token = "t1"
    @Volatile private var down = false

    @Before fun setUp() { thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.getOrNull()?.let { s -> thread(isDaemon = true) { runCatching { s.use { serve(it) } } } } } }
    @After fun tearDown() { server.close() }

    private fun png(w: Int, h: Int, color: Int, mark: String) = java.io.ByteArrayOutputStream().also { o ->
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b -> Canvas(b).run {
            drawColor(color); val p = Paint().apply { textSize = 60f; this.color = Color.WHITE }
            for (y in 80 until h step 300) drawText("$mark · $y", 40f, y.toFloat(), p)
        } }.compress(Bitmap.CompressFormat.PNG, 100, o)
    }.toByteArray()

    private fun serve(s: java.net.Socket) {
        val i = s.getInputStream(); val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val c = i.read(); if (c < 0) return; head.append(c.toChar()) }
        val path = head.lines()[0].split(" ")[1]
        log.add(path + if ("referer: $base" in head.toString().lowercase()) " +ref" else "")
        if (down) return
        fun html(t: String) = Triple(200, "text/html; charset=utf-8", "<html><body>$t</body></html>".toByteArray())
        val (code, type, body) = when {
            path.startsWith("/s?") -> html("<div class='item'><img data-original='/cover.png' src='x.gif'><a href='/comic'>长条漫画</a><i>某画师</i><p>一个很长的故事，讲的是雨夜。</p></div><div class='item'><a href='/comic2'>别的</a><i>乙</i></div>")
            path == "/cover.png" -> Triple(200, "image/png", png(300, 400, 0xFF336699.toInt(), "封面"))
            path == "/comic" -> html("<ul>" + (1..5).joinToString("") { "<li><a href='/c/$it'>第${it}话</a></li>" } + "</ul>")
            path.startsWith("/c/") -> path.substringAfterLast('/').let { n -> html("<div id='pics'>" + (1..4).joinToString("") { "<img class='lazy' src='/loading.gif' data-original='/p/$n-$it.png?k=$token'>" } + "</div>") }
            path.startsWith("/p/") -> {
                val (c, n) = path.substringAfter("/p/").substringBefore(".").split("-").map { it.toInt() }
                if ("k=$token" !in path) Triple(403, "text/plain", ByteArray(0))
                // 第一张是很长的条漫
                else Triple(200, "image/png", png(800, if (n == 1) 6000 else 1100, Color.HSVToColor(floatArrayOf(c * 60f % 360, 0.5f, 0.3f + n * 0.1f)), "第${c}话第${n}张"))
            }
            else -> Triple(404, "text/plain", ByteArray(0))
        }
        s.getOutputStream().run { write("HTTP/1.1 $code X\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
    }

    private fun source(name: String, id: String = "", change: JSONObject.() -> Unit = {}) = JSONObject()
        .put("bookSourceUrl", base + id).put("bookSourceName", name).put("bookSourceType", 2).put("searchUrl", "/s?q={{key}}")
        .put("ruleSearch", JSONObject().put("bookList", ".item").put("name", "a@text").put("author", "i@text").put("bookUrl", "a@href").put("coverUrl", "img@data-original").put("intro", "p@text"))
        .put("ruleToc", JSONObject().put("chapterList", "li").put("chapterName", "a@text").put("chapterUrl", "a@href"))
        .put("ruleContent", JSONObject().put("content", "#pics@html")).apply(change)

    private fun parse(vararg j: JSONObject) = BookSource.parse(JSONArray(j.toList()).toString()) { "" }
    private fun settle(cond: () -> Boolean = { true }) { val end = System.currentTimeMillis() + 20_000; do { main.idle(); Thread.sleep(20); main.idle() } while (!cond() && System.currentTimeMillis() < end); assertTrue("等不到", cond()) }
    private fun shot(a: Activity, name: String) = shot(a.window.decorView, name)
    private fun shot(v: View, name: String) {
        val dir = System.getProperty("shots").orEmpty().ifEmpty { return }
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b))
        File(dir).mkdirs(); File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun findsPicturesInWhateverTheSourceReturns() {
        fun f(s: String) = Pictures.find(s, "http://h.com/a/b.html")
        assertEquals(listOf("http://h.com/1.jpg", "https://x.com/2.jpg?a=1&b=2"), f("<p><img src='/1.jpg'></p><IMG alt=\"a > b\" src=\"https://x.com/2.jpg?a=1&amp;b=2\"/>"))
        assertEquals("带请求头的，里面的引号不算结束", listOf("https://x.com/1.jpg,{\"headers\":{\"Referer\":\"http://h.com/\"}}"), f("<img src=\"https://x.com/1.jpg,{\"headers\":{\"Referer\":\"http://h.com/\"}}\">"))
        assertEquals("懒加载的取真网址", listOf("http://h.com/a/r.jpg"), f("<img class='lazy' src='/loading.gif' data-original='r.jpg'>"))
        assertEquals(listOf("http://h.com/a/s.jpg"), f("<img src='s.jpg' data-id='7' data-src=''>"))
        assertEquals("一行一个网址", listOf("https://x.com/1.jpg", "http://y.com/2.webp", "http://h.com/3.png"), f("https://x.com/1.jpg\n//y.com/2.webp\n/3.png\n说明文字\n"))
        assertEquals(listOf("https://x.com/1.jpg"), f("&lt;img src=\"https://x.com/1.jpg\"&gt;")); assertEquals(listOf("https://x.com/1.jpg"), f("<img src=https://x.com/1.jpg>"))
        assertEquals(emptyList<String>(), f("<img src='data:image/gif;base64,AAA'>")); assertEquals(emptyList<String>(), f("没有图片")); assertEquals(1, f("<img src=\"https://x.com/1.jpg,{\"headers\":{").size)
    }

    private fun open(vararg s: JSONObject): Pair<ComicActivity, String> {
        sources.import(parse(*s))
        val r = SourceClient(parse(s[0])[0]).search("长条")[0]
        val id = books.addWeb(r, SourceClient(r.source).info(r)).id
        return comic(id) to id
    }
    private fun comic(id: String) = Robolectric.buildActivity(ComicActivity::class.java, ComicActivity.intent(app, id)).setup().get()
    private val Activity.comic get() = findViewById<ComicView>(R.id.comic)
    private fun Activity.now() = comic.current?.let { it.chapter to it.index }
    /** 等到画面上真的有图：中间一点不是底色 */
    private fun drawn(a: Activity) = settle { val v = a.comic; v.invalidate(); val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b)); b.getPixel(v.width / 2 + 90, v.height / 2).let { maxOf(Color.red(it), Color.green(it), Color.blue(it)) - minOf(Color.red(it), Color.green(it), Color.blue(it)) > 30 } }
    private fun key(a: Activity, down: Boolean) { a.onKeyDown(if (down) KeyEvent.KEYCODE_VOLUME_DOWN else KeyEvent.KEYCODE_VOLUME_UP, KeyEvent(KeyEvent.ACTION_DOWN, 0)); frames(a) }
    /** 测试环境不会自己一帧一帧画 */
    private fun frames(a: Activity) = repeat(25) { main.idleFor(16, TimeUnit.MILLISECONDS); a.comic.computeScroll() }
    /** 手指拖动 */
    private fun drag(v: View, dx: Float, dy: Float) {
        var t = android.os.SystemClock.uptimeMillis(); val x = v.width / 2f; val y = v.height / 2f
        fun e(a: Int, k: Float) { t += 40; MotionEvent.obtain(t - 40, t, a, x + dx * k, y + dy * k, 0).let { v.dispatchTouchEvent(it); it.recycle() } }
        e(MotionEvent.ACTION_DOWN, 0f); for (i in 1..10) e(MotionEvent.ACTION_MOVE, i / 10f); repeat(4) { e(MotionEvent.ACTION_MOVE, 1f) }; e(MotionEvent.ACTION_UP, 1f)
        main.idleFor(400, TimeUnit.MILLISECONDS)
    }

    @Test fun scrollsThroughChaptersAndRemembersThePlace() {
        val (a, id) = open(source("甲"))
        settle { a.now() == 0 to 0 && a.comic.current!!.ready }
        assertTrue("图片带上来源网址，防盗链的网站才给", log.any { it.startsWith("/p/1-1") && it.endsWith("+ref") })
        drawn(a); shot(a, "30-comic")
        // 一路往下滚到第三话
        var n = 0
        while (a.now()!!.first < 2 && n++ < 400) { key(a, true); Thread.sleep(8); main.idle() }
        assertEquals(2, a.now()!!.first); drawn(a)
        key(a, true); settle { a.comic.current!!.ready }
        val (p, f) = a.comic.place!!
        a.finish(); shadowOf(a).let { Robolectric.flushForegroundThreadScheduler() }
        ComicActivity::class.java.getDeclaredMethod("onPause").apply { isAccessible = true }.invoke(a)
        assertEquals(p.chapter, books.progress(id)!!.chapter); assertEquals(p.index, books.progress(id)!!.offset / 10_000)
        // 重新打开，回到同一张图的同一处
        val b = comic(id); settle { b.comic.current?.ready == true && b.comic.place!!.first.ready }; main.idle()
        assertEquals(p.chapter to p.index, b.comic.place!!.first.let { it.chapter to it.index }); assertEquals(f, b.comic.place!!.second, 0.02f)
        // 往回滚，前一话接上来，画面不跳
        n = 0; while (b.now()!!.first > 1 && n++ < 200) { key(b, false); Thread.sleep(8); main.idle() }
        assertEquals(1, b.now()!!.first)
    }

    @Test fun turnsPagesBothWays() {
        val (a, _) = open(source("甲"))
        settle { a.comic.current?.ready == true }
        a.findViewById<View>(R.id.btn_mode).performClick(); assertEquals(ComicView.Mode.LEFT, a.comic.mode)
        drag(a.comic, 0f, -600f); assertEquals("长条图占满宽度，上下拖是看下面", 0 to 0, a.now())
        main.idle(); drawn(a); shot(a, "31b-strip"); var n = 0; while (a.now() == 0 to 0 && n++ < 20) key(a, true)
        assertEquals("音量键先往下看，到底了再翻页", 0 to 1, a.now()); assertTrue("$n", n in 2..9); key(a, false); assertEquals(0 to 0, a.now())
        drag(a.comic, -300f, 0f); assertEquals(0 to 1, a.now()); drag(a.comic, 300f, 0f); assertEquals(0 to 0, a.now())
        drag(a.comic, -40f, 0f); assertEquals("拖一点点不翻", 0 to 0, a.now())
        drawn(a); shot(a, "31-comic-page")
        a.findViewById<View>(R.id.btn_mode).performClick(); assertEquals(ComicView.Mode.RIGHT, a.comic.mode)
        drag(a.comic, 300f, 0f); assertEquals("从右往左看的，向右拖是下一页", 0 to 1, a.now())
        settle { a.comic.last!! >= 1 }; repeat(3) { key(a, true) }; assertEquals("翻到下一话", 1 to 0, a.now()); key(a, false); assertEquals(0 to 3, a.now())
        assertEquals(2, Prefs.get(app).comicMode)
        a.onMenu(); drawn(a); shot(a, "32-comic-menu"); assertEquals("第1话 · 4/4", a.findViewById<TextView>(R.id.chapter_label).text.toString())
        a.findViewById<View>(R.id.btn_dim).performClick(); assertEquals(View.VISIBLE, a.findViewById<View>(R.id.dim).visibility)
        a.findViewById<View>(R.id.btn_toc).performClick(); main.idle(); val l = a.findViewById<ListView>(R.id.toc_list); assertEquals(5, l.adapter.count); shot(a, "33-comic-toc")
        shadowOf(l).performItemClick(4); settle { a.now() == 4 to 0 && a.comic.current!!.ready }
        a.findViewById<View>(R.id.next_chapter).performClick(); assertEquals(4 to 0, a.now()); assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("最后一章"))
        settle { a.comic.first!! <= 3 || true }; key(a, false); settle { a.comic.first == 3 }; key(a, false); assertEquals(3 to 3, a.now())
    }

    @Test fun expiredPicturesAreFetchedAgainAndErrorsCanBeRetried() {
        val (a, id) = open(source("甲")); settle { a.comic.current?.ready == true }; a.finish()
        token = "t2"; books.open(id).let { it as WebBook }.let { b -> File(app.cacheDir, "comic").deleteRecursively(); assertTrue(b.pictures(0)[0].endsWith("t1")) }
        val b = comic(id); settle { b.comic.current?.ready == true }; assertTrue("网址过期，自动换成新的", b.comic.current!!.url.endsWith("t2")); b.finish()
        File(app.cacheDir, "comic").deleteRecursively(); down = true; books.saveProgress(id, 4, 0, 0.9f)
        val c = comic(id); settle { c.findViewById<View>(R.id.retry).visibility == View.VISIBLE }; shot(c, "34-comic-failed")
        down = false; c.findViewById<View>(R.id.retry).performClick(); settle { c.comic.current?.ready == true }
        assertEquals(4, c.now()!!.first); assertEquals(View.GONE, c.findViewById<View>(R.id.message).visibility)
    }

    @Test fun shelvesAndSearchKeepKindsApart() {
        val site = MockSite()
        try {
            sources.import(parse(source("漫画源"), site.source("小说源")))
            assertEquals(1, sources.searchable(Kind.COMIC).size); assertEquals(1, sources.searchable(Kind.NOVEL).size)
            val s = Robolectric.buildActivity(SearchActivity::class.java, SearchActivity.intent(app, Kind.COMIC)).setup().get(); main.idle()
            fun t(id: Int) = s.findViewById<TextView>(id)
            assertEquals("可用书源 1 个", t(R.id.status).text); assertEquals(View.GONE, t(R.id.library).visibility)
            s.findViewById<EditText>(R.id.query).setText("长条"); t(R.id.go).performClick(); settle { t(R.id.status).text.startsWith("找到") }
            val l = s.findViewById<ListView>(R.id.results); settle { log.any { it.startsWith("/cover") } }; settle(); Thread.sleep(100); settle(); shot(s, "35-search-comic")
            shadowOf(l).performItemClick(0); main.idle(); val d = ShadowAlertDialog.getLatestAlertDialog()
            assertEquals("长条漫画", d.findViewById<TextView>(R.id.name).text.toString()); assertTrue(d.findViewById<TextView>(R.id.intro).text.contains("雨夜"))
            shot(d.window!!.decorView, "37-details")
            d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle { shadowOf(s).peekNextStartedActivity() != null }
            assertEquals(ComicActivity::class.java.name, shadowOf(s).nextStartedActivity.component!!.className)
            val m = books.list().single(); assertEquals(Kind.COMIC, m.kind); assertTrue(books.cover(m.id).exists()); assertEquals("某画师", m.author)
            books.saveProgress(m.id, 2, 10_000, 0.5f)
            File(app.cacheDir, "n.txt").let { it.writeText("第1章 开始\n正文正文。"); books.import(app.contentResolver, android.net.Uri.fromFile(it)) }

            val a = Robolectric.buildActivity(ShelfActivity::class.java).setup().get(); main.idle()
            val g = a.findViewById<GridView>(R.id.grid); val tabs = a.findViewById<LinearLayout>(R.id.tabs)
            assertEquals((0 until g.adapter.count).map { (g.adapter.getItem(it) as app.tingshu.reader.data.BookMeta).title }.toString(), 1, g.adapter.count); assertEquals("n", (g.adapter.getItem(0) as app.tingshu.reader.data.BookMeta).title)
            tabs.getChildAt(1).performClick(); main.idle(); settle(); assertEquals(m.id, (g.adapter.getItem(0) as app.tingshu.reader.data.BookMeta).id); shot(a, "36-shelf-comic")
            RuntimeEnvironment.setQualifiers("+night"); Robolectric.buildActivity(ShelfActivity::class.java).setup().get().let { main.idle(); settle(); Thread.sleep(150); settle(); shot(it, "38-shelf-night") }; RuntimeEnvironment.setQualifiers("+notnight")
            assertEquals(View.GONE, a.findViewById<View>(R.id.add).visibility); assertEquals("看到第 3 / 5 话 · 50.0%", a.findViewById<TextView>(R.id.resume_info).text.toString())
            a.findViewById<View>(R.id.resume).performClick(); assertEquals(ComicActivity::class.java.name, shadowOf(a).nextStartedActivity.component!!.className)
            // 下载后面的话，断网也能看；删书时一起删掉
            g.onItemLongClickListener!!.onItemLongClick(g, g.getChildAt(0), 0, 0); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(4); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1); ShadowAlertDialog.getLatestAlertDialog().let { assertEquals("现在用的是手机流量", shadowOf(it).title); it.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle() }
            DownloadService.PAUSE = longArrayOf(0, 0, 0); Robolectric.buildService(DownloadService::class.java).create().startCommand(0, 1); settle { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == "已下载 3 话" }; assertEquals(setOf(2, 3, 4), (books.open(m.id) as WebBook).kept())
            down = true; val w = books.open(m.id) as WebBook; for (i in 2..4) w.pictures(i).forEach { assertTrue(w.picture(it).exists()) }
            WebBook.trim(app, 0); assertTrue("用户下载的不清理", w.picture(w.pictures(4)[0]).exists())
            books.delete(m.id); assertFalse(File(app.filesDir, "books/${m.id}").exists()); assertTrue(runCatching { w.picture(w.pictures(4)[0]) }.isFailure); assertFalse(File(app.filesDir, "books/${m.id}").exists())
            // 每一类书源有自己的管理页，互相看不见，也删不到别人的；混在一份文件里导入会自动分开
            val manage = Robolectric.buildActivity(SourcesActivity::class.java, SourcesActivity.intent(app, Kind.COMIC)).setup().get(); main.idle()
            assertEquals("漫画书源 1", manage.findViewById<TextView>(R.id.title).text.toString()); assertEquals(1, manage.findViewById<ListView>(R.id.list).adapter.count)
            SourcesActivity::class.java.getDeclaredMethod("import", kotlin.jvm.functions.Function0::class.java).apply { isAccessible = true }.invoke(manage, { org.json.JSONArray(listOf(source("漫画二").put("bookSourceUrl", "http://x/2"), site.source("小说二", id = "/two"), source("有声").put("bookSourceUrl", "http://x/3").put("bookSourceType", 1))).toString() })
            settle { ShadowAlertDialog.getLatestAlertDialog()?.let { shadowOf(it).title } == "导入完成" }
            assertEquals("新增 1 个漫画书源\n另有 1 个小说书源、1 个有声书源，已放到各自的管理页", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString().lines().let { l -> l[0] + "\n" + l[1].replace("1 个有声书源、1 个小说书源", "1 个小说书源、1 个有声书源") })
            assertEquals("漫画书源 2", manage.findViewById<TextView>(R.id.title).text.toString()); shot(manage, "42-sources-comic")
            manage.findViewById<View>(R.id.all).performClick(); manage.findViewById<View>(R.id.delete).performClick(); ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle()
            assertEquals(mapOf(Kind.NOVEL to 2, Kind.AUDIO to 1), sources.list().groupingBy { it.kind }.eachCount()); sources.import(parse(source("漫画源")))
            s.findViewById<View>(R.id.sources).performClick(); assertEquals(Kind.COMIC.ordinal, shadowOf(s).nextStartedActivity.getIntExtra("kind", -1))
            // 换源只找漫画书源
            assertEquals(listOf("漫画源"), sources.searchable(Kind.COMIC).map { sources.get(it)!!.name })
        } finally { site.close() }
    }

    @Test fun switchesToAnotherComicSource() {
        val (a, id) = open(source("甲")); settle { a.comic.current?.ready == true }
        sources.import(parse(source("乙", "/b"), source("没图", "/c") { getJSONObject("ruleContent").put("content", ".none@html") }, source("小说的", "/d") { put("bookSourceType", 0) }))
        a.findViewById<View>(R.id.source).performClick(); val d = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        val l = d.findViewById<ListView>(R.id.choices); fun names() = (0 until l.adapter.count).map { l.adapter.getView(it, null, l).findViewById<TextView>(R.id.name).text.toString() }
        settle { d.findViewById<TextView>(R.id.status).text.startsWith("找到") }; assertEquals("小说书源不出现", setOf("甲", "乙", "没图"), names().toSet())
        shadowOf(l).performItemClick(names().indexOf("没图")); settle { ShadowAlertDialog.getLatestAlertDialog() !== d }; assertEquals("甲", (books.open(id) as WebBook).sourceName)
        (ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog).let { shadowOf(it).let { s -> assertTrue("${s.message}", "没有取到图片" in s.message) }; it.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick() }; main.idle()
        shadowOf(l).performItemClick(names().indexOf("乙")); settle { (books.open(id) as WebBook).sourceName == "乙" && a.comic.current?.ready == true }
        assertEquals(1, books.list().size); assertEquals(Kind.COMIC, books.list()[0].kind)
    }

    /** 漫客栈、SF 这类书源的写法：编号存在不显示的字段里，网址是 @json: 加文字 */
    @Test fun keepsIdsStoredInFieldsWeDoNotShow() {
        val s = parse(JSONObject().put("bookSourceUrl", "http://h.com").put("bookSourceName", "接口").put("bookSourceType", 2).put("searchUrl", "/s?q={{key}}")
            .put("ruleSearch", JSONObject().put("bookList", "\$.list[*]").put("name", "\$.t").put("bookUrl", "@json:/b/{\$.f}").put("wordCount", "@put:{w:\$.w}"))
            .put("ruleBookInfo", JSONObject().put("init", "\$.data").put("name", "\$.t").put("wordCount", "@put:{p:\$.id}"))
            .put("ruleToc", JSONObject().put("chapterList", "\$.data.c[*]").put("chapterName", "\$.t").put("chapterUrl", "/c?id={{\$.i}}&comic=@get:{p}&w=@get:{w}"))
            .put("ruleContent", JSONObject().put("content", "\$.data..image\n<js>result.split('\\n').map(x => '<img src=\"' + x + ',{\"headers\":{\"Referer\":\"r\"}}\">').join('\\n')</js>")))[0]
        var page = "{}"
        val c = SourceClient(s) { r, _, _ -> Response(r.url, 200, emptyMap(), when { "/s?" in r.url -> "{\"list\":[{\"t\":\"书\",\"f\":\"ABC\",\"w\":7}]}"; "/b/" in r.url -> "{\"data\":{\"t\":\"书\",\"id\":42,\"c\":[{\"t\":\"一\",\"i\":1}]}}"; else -> page }) }
        val b = c.search("书")[0]; assertEquals("http://h.com/b/ABC", b.bookUrl)
        val i = c.info(b); assertEquals("http://h.com/c?id=1&comic=42&w=7", i.chapters[0].url)
        assertEquals("一张图都没有时要报错，不能把网页当成图", "这一章没有取到图片", runCatching { c.pictures(emptyMap(), i.vars, i.chapters[0], null) }.exceptionOrNull()?.message)
        page = "{\"data\":{\"page\":[{\"image\":\"http://i/1.jpg\"},{\"image\":\"http://i/2.jpg\"}]}}"
        assertEquals(listOf("http://i/1.jpg", "http://i/2.jpg"), c.pictures(emptyMap(), i.vars, i.chapters[0], null).map { it.substringBefore(",") })
    }

    @Test fun decodesPicturesWithTheSourcesOwnScript() {
        val j = source("加密") { getJSONObject("ruleContent").put("imageDecode", "var b = result; for (var i = 0; i < b.length; i++) b[i] = b[i] ^ 0; b") }
        val c = SourceClient(parse(j)[0]); val u = c.pictures(emptyMap(), emptyMap(), WebChapter("一", "$base/c/1", false), null)
        assertEquals(4, u.size); assertEquals(800 to 1100, Pictures.size(c.picture(u[1])))
        assertEquals("漫画书源缺规则的不能导入", "不支持搜索", parse(source("坏") { remove("searchUrl") })[0].unsupported); assertEquals("不是小说、漫画或有声书", parse(source("别的") { put("bookSourceType", 3) })[0].unsupported)
    }
}
