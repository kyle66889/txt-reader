package app.tingshu.reader

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.MotionEvent
import android.view.View
import android.widget.*
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.tts.*
import app.tingshu.reader.ui.*
import app.tingshu.reader.web.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 本机上的假小说站 */
class MockSite {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val base = "http://127.0.0.1:${server.localPort}"
    val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var down = false
    @Volatile var chapters = 12
    private val gbk = Charset.forName("GBK")

    init { thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.getOrNull()?.let { s -> thread(isDaemon = true) { runCatching { s.use { serve(it) } } } } } }
    fun close() = server.close()

    private fun serve(s: Socket) {
        val i = s.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val c = i.read(); if (c < 0) return; head.append(c.toChar()) }
        if (down) return
        val n = Regex("content-length: (\\d+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = String(ByteArray(n) { i.read().toByte() }, Charsets.ISO_8859_1)
        val (method, path) = head.lines()[0].split(" ")
        log.add("$method $path $body".trim())
        val (status, type, bytes) = reply(path, body, head.toString())
        s.getOutputStream().apply {
            write("HTTP/1.1 $status X\r\n${if (status == 302) "Location: ${String(bytes)}\r\n" else ""}Content-Type: $type\r\nSet-Cookie: sid=abc; Path=/\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes); flush()
        }
    }

    private fun html(s: String) = Triple(200, "text/html; charset=utf-8", "<html><body>$s</body></html>".toByteArray())
    private fun item(id: Int, name: String) = "<div class='item hot'><h3><a href='/book/$id'>$name</a></h3><span class='au'>作者：张三</span><p class='intro'>简介第一行<br>第二行</p><i>最新：第${chapters}章</i></div>"

    private fun reply(path: String, body: String, head: String): Triple<Int, String, ByteArray> {
        val q = java.net.URLDecoder.decode(path.substringAfter("q=", ""), "UTF-8")
        return when {
            path.startsWith("/none") -> html("<p>没有结果</p>")
            path.startsWith("/error") -> Triple(500, "text/html", ByteArray(0))
            path.startsWith("/jump") -> Triple(302, "text/html", "/book/1".toByteArray())
            path.startsWith("/s?") -> html(if (q.isEmpty()) "" else item(1, "${q}来信") + item(2, "旧书店"))
            // 只有按 GBK 编码的表单才认
            path == "/post" -> Triple(200, "text/html", "<html><head><meta charset=gb2312></head><body>${if (body == "key=" + java.net.URLEncoder.encode("山中", "GBK") + "&page=1") item(1, "山中來信镕") else ""}</body></html>".toByteArray(gbk))
            path.startsWith("/api") -> Triple(200, "application/json", """{"data":{"list":[{"id":1,"title":"山中来信","author":{"name":"张三"},"tags":["a","b"]},{"id":2,"title":"旧书店","author":{"name":"李四"},"tags":[]}]}}""".toByteArray())
            path == "/book/1" -> html("<h1>山中来信</h1><div id='info'><p>作者：张三</p></div><div id='intro'>很长的简介</div><a class='all' href='/toc/1'>全部章节</a>")
            path.startsWith("/toc/1") -> { // 倒序，分两页
                val p2 = "p=2" in path
                val half = chapters / 2
                html("<ul class='list'>" + (if (p2) half downTo 1 else chapters downTo half + 1).joinToString("") { "<li><a href='/c/$it.html'>第${it}章 标题$it</a></li>" } + "</ul>" + if (p2) "" else "<a class='next' href='/toc/1?p=2'>下一页</a>")
            }
            path == "/c/1.html" -> html("<div id='content'><script>x()</script>第1章 标题1<br><br>　　本章第一页。<br>请记住本站网址<br>${para(1)}</div><a id='nx' href='/c/1_2.html'>下一页</a>")
            path == "/c/1_2.html" -> html("<div id='content'>　　本章第二页。</div><a id='nx' href='/c/2.html'>下一章</a>")
            path.startsWith("/c/") -> path.filter { it.isDigit() }.toInt().let { html("<div id='content'><p>${para(it)}</p></div><a id='nx' href='/c/${it + 1}.html'>下一章</a>") }
            path == "/cookie" -> html(if ("sid=abc" in head) "有cookie" else "无")
            else -> Triple(404, "text/plain", ByteArray(0))
        }
    }
    private fun para(n: Int) = (1..30).joinToString("<br>") { "　　第${n}章的第${it}段，雨下了一整夜，街上的灯一盏一盏灭了。" }

    fun source(name: String, path: String = "/s?q={{key}}", id: String = "", change: JSONObject.() -> Unit = {}): JSONObject = JSONObject()
        .put("bookSourceUrl", base + id).put("bookSourceName", name).put("bookSourceType", 0).put("searchUrl", path).put("lastUpdateTime", 100L)
        .put("ruleSearch", JSONObject().put("bookList", "class.item").put("name", "tag.h3@tag.a@text").put("author", "class.au@text").put("bookUrl", "tag.a.0@href").put("intro", ".intro@html").put("lastChapter", "tag.i@text##最新："))
        .put("ruleBookInfo", JSONObject().put("name", "h1@text").put("tocUrl", "text.全部章节@href"))
        .put("ruleToc", JSONObject().put("chapterList", "-.list li").put("chapterName", "a@text").put("chapterUrl", "a@href").put("nextTocUrl", ".next@href"))
        .put("ruleContent", JSONObject().put("content", "id.content@html").put("nextContentUrl", "text.下一页@href").put("replaceRegex", "##请记住本站.*"))
        .apply(change)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WebTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val site = MockSite()
    private val sources get() = SourceStore.get(app)
    private val books get() = BookStore.get(app)
    private var service: ServiceController<TtsService>? = null

    @Before fun setUp() {
        for (c in listOf(BookStore::class.java, Prefs::class.java, SourceStore::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
    }
    @After fun tearDown() { service?.destroy(); ShadowTextToSpeech.reset(); site.close() }

    private fun client(j: JSONObject) = SourceClient(BookSource(j), 5_000)
    private fun settle(cond: () -> Boolean = { true }) {
        val end = System.currentTimeMillis() + 30_000
        do { main.idle(); Thread.sleep(20); main.idle() } while (!cond() && System.currentTimeMillis() < end)
        assertTrue("等待超时", cond())
    }
    private fun shot(a: Activity, name: String) {
        val dir = System.getProperty("shots").orEmpty().ifEmpty { return }
        val v = a.window.decorView
        fun jump(x: View) { x.jumpDrawablesToCurrentState(); if (x is android.view.ViewGroup) for (i in 0 until x.childCount) jump(x.getChildAt(i)) }
        jump(v)
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b)); File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun message() = ShadowAlertDialog.getLatestAlertDialog()?.findViewById<TextView>(android.R.id.message)?.text.toString()
    private fun press(which: Int = android.app.AlertDialog.BUTTON_POSITIVE) { (ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog).getButton(which).performClick(); main.idle() }

    // ---- 规则 ----

    private val page = """<div class="a b"><p>一</p><p>二<b>粗</b></p><p>三</p></div><div class="a"><p>四</p><a href="/x">链接</a></div><table><tr><td>格1</td><td>格2</td></tr></table>"""
    private fun rules(c: Any = page, vars: MutableMap<String, String> = HashMap(), bind: Map<String, Any?> = emptyMap()) = SourceClient(BookSource(site.source("x"))).let { Rules(c, "http://h.com/d/", it.scope(vars, bind)) }

    @Test fun defaultRules() {
        val r = rules()
        assertEquals("一\n二粗\n三", r.string("class.a b@p@text"))
        assertEquals("四", r.string("class.a.1@tag.p@text"))
        assertEquals("四", r.string("class.a.-1@p@text"))
        assertEquals("一\n三", r.string("class.a.0@tag.p!1@text"))
        assertEquals("二粗\n三", r.string(".a.0@p[1:2]@text"))
        assertEquals("三\n二粗\n一", r.string(".a.0@p[-1:0]@text"))
        assertEquals("二", r.string(".a.0@p.1@ownText"))
        assertEquals("http://h.com/x", r.url("text.链接@href"))
        assertEquals("格1\n链接", r.string("td.0@text&&a@text"))
        assertEquals("链接", r.string(".none@text||a@text"))
        assertEquals("一\n格1\n二粗\n格2\n三", r.string(".a.0@p@text%%td@text"))
        assertEquals("规则后面没有符号也不能出错", "链接", r.string("a@text"))
        assertEquals(4, r.list("p").size)
    }

    @Test fun otherRules() {
        val r = rules()
        assertEquals("四", r.string("@css:div.a:nth-of-type(2) > p@text"))
        assertEquals("/x", r.string("@XPath://a/@href")); assertEquals("链接", r.string("//a/text()"))
        assertEquals("第四章！", r.string(".a.1@p@text##(.)##第$1章！"))
        assertEquals("章x", r.string("a@text##.*(链).*##章x###"))
        val j = rules("""{"a":{"b":[{"n":"甲","v":1},{"n":"乙","v":2}]},"t":"题"}""")
        assertEquals("甲\n乙", j.string("$.a.b[*].n")); assertEquals("乙", j.string("a.b[-1].n")); assertEquals("乙", j.string("$.a.b[?(@.v>1)].n"))
        assertEquals(2, j.list("$.a.b").size); assertEquals("《题》乙", j.string("《{{$.t}}》{{$.a.b[1].n}}")); assertEquals("/b/题", j.string("/b/{$.t}"))
        val g = rules("id=1,n=甲;id=2,n=乙;").let { x -> x.list(":id=(\\d),n=(.);").map { x.on(it).string("/b/$1?$2") } }
        assertEquals(listOf("/b/1?甲", "/b/2?乙"), g)
        assertEquals("甲", rules("{\"n\":\"甲\"}").string("{{@json:$.n}}"))
        assertEquals("状态：四，链接", r.string("状态：{{@.a.1@p@text}}，{{@a@text}}"))
        val v = HashMap<String, String>()
        rules(vars = v).string("@put:{k:\"a@text\",m:\"a@text@js:result+'!'\"}p.0@text")
        assertEquals("链接", v["k"]); assertEquals("链接!-", rules(vars = v).string("@get:{m}-"))
    }

    @Test fun scripts() {
        val r = rules(bind = mapOf("key" to "山", "page" to 3))
        assertEquals("链接!", r.string("a@text@js:result + '!'"))
        assertEquals("脚本里的 result 是文字", "4", r.string("p@text<js>result.split('\\n').length</js>"))
        assertEquals("二", r.string(".a.0@p.1@text<js>result.replace('粗','')</js>##x##y"))
        assertEquals("5章", r.string("@js:'第5章'##第##"))
        assertEquals("20", r.template("{{(page - 1) * 10}}"))
        assertEquals("8", rules("{\"id\":7}").string("@js:var p = { id: {{$.id}} }; p.id + 1"))
        assertEquals("一", r.string("<js>if (key == '山') return '一'; return '二'</js>"))
        assertEquals("四|a", r.string("@js:var d = org.jsoup.Jsoup.parse(result); d.select('.a').get(1).select('p').text() + '|' + d.select('.a').last().attr('class')"))
        assertEquals("一,二粗,三,四", r.string("@js:java.getElements('p').toArray().map(e => e.text()).join(',')"))
        assertEquals("4", r.string("@js:java.getStringList('p@text').size()"))
        assertEquals("v1", r.string("@js:java.put('a','v1'); book.putVariable('b', java.get('a')); java.get('b')"))
        assertEquals("c4ca4238a0b923820dcc509a6f75849b", r.string("@js:java.md5Encode('1')")); assertEquals("山", r.string("@js:java.base64Decode(java.base64Encode('山'))"))
        assertEquals("第123章 x|第20章|第10005回", r.string("@js:[java.toNumChapter('第一百二十三章 x'), java.toNumChapter('第二十章'), java.toNumChapter('第一万零五回')].join('|')"))
        assertEquals("汉语", r.string("@js:java.t2s('漢語')"))
        assertEquals("http://127", r.string("@js:source.getKey().substring(0,10)"))
        assertEquals("ok", r.string("@js:source.setVariable('ok'); source.getVariable()"))
        val x = site.base + "/cookie"
        assertTrue(r.string("@js:cookie.removeCookie('$x'); java.ajax('$x')").contains("无"))
        assertTrue(r.string("@js:java.ajax('$x')").contains("有cookie"))
        assertEquals("abc", r.string("@js:cookie.getKey('$x', 'sid')"))
        assertEquals("200", r.string("@js:java.get('$x', {}).statusCode()"))
    }

    /** 脚本来自网上，不能碰到手机里的东西 */
    @Test fun scriptsAreConfined() {
        val r = rules()
        val secret = File(app.filesDir, "secret").apply { writeText("秘密") }
        for (s in listOf("new java.io.File('${secret.path}').exists()", "Packages.java.lang.Runtime.getRuntime()", "java.lang.System.exit(1)", "java.getClass().forName('java.lang.Runtime')",
            "result.getClass().getClassLoader()", "org.jsoup.Jsoup.parse('').getClass().getClassLoader().toString()", "source.getClass().getDeclaredFields()", "new Packages.java.lang.Object()",
            "importPackage(java.io)", "getClass()", "java.ajax('file://${secret.path}')", "java.connect('content://x')")) {
            val got = runCatching { r.string("@js:$s") }
            assertTrue("$s → ${got.getOrNull()}", got.isFailure)
        }
        // 死循环会被停下来，不会一直占着
        val field = Js.Companion::class.java.declaredFields.firstOrNull { it.name == "limit" } ?: Js::class.java.getDeclaredField("limit")
        field.isAccessible = true; field.set(null, 500L)
        try { assertEquals("书源脚本运行太久", runCatching { r.string("@js:while(true){}") }.exceptionOrNull()?.message) } finally { field.set(null, 40_000L) }
        assertEquals("深层递归", true, runCatching { r.string("@js:(function f(){ return f() + 1 })()") }.isFailure)
    }

    // ---- 搜索、目录、正文 ----

    @Test fun searchesAndReads() {
        val c = client(site.source("甲"))
        val r = c.search("山中")
        assertEquals(listOf("山中来信", "旧书店"), r.map { it.name })
        assertEquals("张三", r[0].author); assertEquals(site.base + "/book/1", r[0].bookUrl); assertEquals("简介第一行\n第二行", r[0].intro); assertEquals("第12章", r[0].latest)
        val i = c.info(r[0])
        assertEquals((1..12).map { "第${it}章 标题$it" }, i.chapters.map { it.title })
        val t = c.content(emptyMap(), i.vars, i.chapters[0], i.chapters[1].url)
        assertTrue(t, t.contains("本章第一页") && t.contains("本章第二页")); assertFalse(t.contains("请记住本站")); assertFalse(t.contains("x()")); assertFalse("不能把下一章接进来", t.contains("第2章"))
    }

    @Test fun postGbkJsonAndScriptSearch() {
        assertEquals("山中來信镕", client(site.source("乙", "/post,{\"method\":\"POST\",\"charset\":\"gbk\",\"body\":\"key={{key}}&page={{page}}\"}")).search("山中").single().name)
        val json = site.source("丙", "/api?q={{key}}") { put("ruleSearch", JSONObject().put("bookList", "$.data.list[*]").put("name", "$.title").put("author", "$.author.name").put("bookUrl", "/book/{{$.id}}").put("kind", "$.tags[*]")) }
        client(json).search("山").let { assertEquals(listOf("张三", "李四"), it.map { b -> b.author }); assertEquals(site.base + "/book/2", it[1].bookUrl); assertEquals("a b", it[0].kind) }
        val js = site.source("丁", "@js:var u = '/s?q=' + java.encodeURI(key); u") { getJSONObject("ruleSearch").put("bookList", "@js:org.jsoup.Jsoup.parse(result).select('.item')") }
        assertEquals("山来信", client(js).search("山")[0].name)
        assertTrue(client(site.source("空", "/none")).search("山").isEmpty())
        val jump = site.source("跳", "/jump") { put("bookUrlPattern", "http://.*/book/\\d+") }
        assertEquals("山中来信", client(jump).search("山").single().name)
    }

    // ---- 书源管理 ----

    private fun parse(vararg j: JSONObject) = BookSource.parse(JSONArray(j.toList()).toString()) { "" }

    @Test fun importsWithoutDuplicates() {
        val a = site.source("甲"); val b = site.source("乙", id = "/b")
        val first = sources.import(parse(a, b, JSONObject(a.toString()).put("bookSourceUrl", site.base + "/"), JSONObject(a.toString()).put("bookSourceUrl", site.base + "#别人改过名").put("bookSourceName", "x"),
            site.source("听书", id = "/m").put("bookSourceType", 1), site.source("没有搜索", id = "/n").put("searchUrl", "")))
        assertEquals(2, first.added); assertEquals(0, first.updated); assertEquals(2, first.duplicates); assertEquals(mapOf("不是文字小说" to 1, "不支持搜索" to 1), first.skipped)
        sources.import(parse(a, b)).let { assertEquals(0, it.added); assertEquals(2, it.duplicates) }
        // 更新时间更晚的换成新规则，数量不变；更早的不理会
        sources.import(parse(site.source("甲新", "/post").put("lastUpdateTime", 200L), site.source("乙旧", id = "/b").put("lastUpdateTime", 1L))).let { assertEquals(1, it.updated); assertEquals(1, it.duplicates); assertEquals(0, it.added) }
        assertEquals(listOf("甲新", "乙"), sources.list().map { it.name }.sortedByDescending { it })
        // 一份文件里同一个书源的新旧两版：只算新增一个，留下新的
        val r = sources.import(parse(site.source("丙", id = "/c"), site.source("丙新", id = "/c").put("lastUpdateTime", 300L)))
        assertEquals(1, r.added); assertEquals(0, r.updated); assertEquals(1, r.duplicates); assertTrue(sources.list().any { it.name == "丙新" })
        assertThrows(java.io.IOException::class.java) { BookSource.parse("<html>") { "" } }
        assertThrows(java.io.IOException::class.java) { BookSource.parse("[{\"a\":1}]") { "" } }
        assertEquals("https://x.com/a.json", BookSource.link("legado://import/bookSource?src=https%3A%2F%2Fx.com%2Fa.json"))
    }

    private fun mixed() = sources.import(parse(site.source("好的"), site.source("没结果", "/none", "/n"), site.source("报错", "/error", "/error"),
        site.source("关站", id = "").put("bookSourceUrl", "http://127.0.0.1:1"), site.source("说明不是关键词", id = "/k") { getJSONObject("ruleSearch").put("checkKeyWord", "--https://x.com") }))

    @Test fun checksAndDeletesDeadSources() {
        mixed()
        val a = Robolectric.buildActivity(SourcesActivity::class.java).setup().get(); settle()
        assertEquals("书源 5", a.findViewById<TextView>(R.id.title).text)
        a.findViewById<View>(R.id.check).performClick()
        settle { message().contains("正常") }
        assertTrue(message(), message().startsWith("正常 2 个，搜不到书 1 个，打不开 2 个"))
        assertEquals(mapOf("好的" to SourceState.OK, "没结果" to SourceState.EMPTY, "报错" to SourceState.DEAD, "关站" to SourceState.DEAD, "说明不是关键词" to SourceState.OK), sources.list().associate { it.name to it.state })
        press()
        val list = a.findViewById<ListView>(R.id.list)
        assertEquals("只列出打不开的", 2, list.adapter.count); assertEquals("删除 2 个", a.findViewById<TextView>(R.id.delete).text.toString())
        main.idleFor(500, TimeUnit.MILLISECONDS); shot(a, "20-sources-dead")
        a.findViewById<View>(R.id.delete).performClick(); main.idle()
        assertEquals("确认之前不删", 5, sources.list().size)
        press(); settle()
        assertEquals(setOf("好的", "没结果", "说明不是关键词"), sources.list().map { it.name }.toSet())
        assertEquals("书源 3", a.findViewById<TextView>(R.id.title).text); assertEquals(3, list.adapter.count)
        shot(a, "21-sources")
    }

    @Test fun offlinePhoneDoesNotMarkSourcesDead() {
        sources.import(parse(site.source("甲"), site.source("乙", id = "/b")))
        site.down = true
        assertFalse(sources.check(sources.list().map { it.key }, { false }) { _, _, _ -> })
        assertTrue(sources.list().all { it.state == SourceState.UNKNOWN })
    }

    @Test fun importsFileThroughScreen() {
        val f = File(app.cacheDir, "s.json").apply { writeText("\uFEFF" + JSONArray(listOf(site.source("甲"), site.source("乙", id = "/b")))) }
        val a = Robolectric.buildActivity(SourcesActivity::class.java).setup().get(); settle()
        fun once(): String {
            SourcesActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.java, Int::class.java, Intent::class.java).apply { isAccessible = true }.invoke(a, 1, Activity.RESULT_OK, Intent().setData(Uri.fromFile(f)))
            settle { !message().startsWith("正在") }
            return message()
        }
        assertEquals("新增 2 个", once()); assertEquals("新增 0 个\n跳过 2 个重复的", once())
        f.writeText("不是书源"); assertEquals("内容不是书源 JSON", once())
    }

    // ---- 界面 ----

    private fun openBook(): Pair<ReaderActivity, String> {
        sources.import(parse(site.source("甲书源"), site.source("乙书源", id = "/b"), site.source("坏的", "/error", "/e")))
        val s = Robolectric.buildActivity(SearchActivity::class.java).setup().get(); settle()
        assertEquals("可用书源 3 个", s.findViewById<TextView>(R.id.status).text)
        s.findViewById<EditText>(R.id.query).setText("山中"); s.findViewById<View>(R.id.go).performClick()
        settle { s.findViewById<TextView>(R.id.status).text.startsWith("找到") }
        assertEquals("找到 2 本 · 1 个书源没有响应", s.findViewById<TextView>(R.id.status).text)
        val list = s.findViewById<ListView>(R.id.results)
        assertEquals("同一本书合并成一条", 2, list.adapter.count)
        shot(s, "22-search")
        shadowOf(list).performItemClick(0); main.idle()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0)
        settle { books.list().isNotEmpty() }
        val id = books.list().single().id
        settle { shadowOf(s).peekNextStartedActivity() != null }
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get()
        settle { books.open(id)!!.ready(0) != null }; settle(); main.idleFor(500, TimeUnit.MILLISECONDS)
        return a to id
    }

    private fun Activity.touch(fx: Float) {
        val v = findViewById<View>(R.id.reader); val t = android.os.SystemClock.uptimeMillis()
        for (m in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) v.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, m, v.width * fx, v.height / 2f, 0))
        main.idleFor(500, TimeUnit.MILLISECONDS)
    }

    @Test fun searchesOpensAndReadsOffline() {
        val (a, id) = openBook()
        val b = books.open(id)!!
        assertEquals("山中来信", b.meta.title); assertEquals("张三", b.meta.author); assertEquals(12, b.chapters.size); assertTrue(b.meta.web)
        assertEquals("章名不重复", 1, Regex("第1章 标题1").findAll(b.ready(0)!!.text).count())
        shot(a, "23-web-reader")
        val shelf = Robolectric.buildActivity(ShelfActivity::class.java).setup().get(); settle(); shot(shelf, "24-shelf-web")
        // 断网：缓存过的能读，没缓存的显示提示，恢复后点一下重新下载
        b.load(1); site.down = true
        assertNotNull(books.open(id)!!.ready(1)); assertNull(books.open(id)!!.ready(9)); assertTrue(runCatching { books.open(id)!!.load(9) }.isFailure)
        books.saveProgress(id, 9, 0, 0.7f)
        val c = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get(); repeat(20) { settle() }
        shot(c, "25-web-offline")
        site.down = false
        c.touch(0.5f); settle { books.open(id)!!.ready(9) != null }; settle()
        assertNotEquals("重试时不弹出菜单", View.VISIBLE, c.findViewById<View>(R.id.menu).visibility)
        shot(c, "26-web-retried")
        // 删除书源不影响已加入的书
        sources.delete(sources.list().map { it.key }); assertNotNull(books.open(id)!!.load(7))
        books.delete(id); assertNull(books.open(id))
    }

    @Test fun updatesTocAndKeepsPlace() {
        val (_, id) = openBook()
        books.saveProgress(id, 5, 10, 0.4f)
        site.chapters = 14
        assertEquals(2, books.updateWeb(id))
        val b = books.open(id)!!
        assertEquals(14, b.chapters.size); assertEquals("第14章 标题14", b.chapters.last().title); assertEquals(5, books.progress(id)!!.chapter); assertEquals(10, books.progress(id)!!.offset)
        assertNotNull("旧章节的缓存还在", b.ready(0))
    }

    @Test fun listensToWebBook() {
        site.chapters = 60
        val (_, id) = openBook()
        Listening.play(app, id, 0, 0)
        service = Robolectric.buildService(TtsService::class.java, shadowOf(app).nextStartedService).create()
        service!!.withIntent(Intent(app, TtsService::class.java).setAction(TtsService.PLAY).putExtra("book", id).putExtra("chapter", 0).putExtra("offset", 0).putExtra("limit", Int.MAX_VALUE)).startCommand(0, 1)
        settle { ShadowTextToSpeech.getLastTextToSpeechInstance() != null && Listening.active }
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        settle { Listening.playing && Listening.end > 0 }
        settle { (1..5).all { books.open(id)!!.ready(it) != null } } // 后面几章提前下好
        // 听到一半断网：已经下好的照样读完，然后等网络，不会马上退出
        site.down = true
        val b = books.open(id)!!
        settle { b.ready(Listening.chapter + 1) == null }
        repeat(20) { settle() }
        val stuck = Listening.chapter
        assertTrue("读到第 $stuck 章", stuck in 4 until 59); assertTrue(Listening.playing)
        // 网络恢复后自己接着读
        site.down = false
        val until = System.currentTimeMillis() + 20_000
        while (Listening.active && Listening.chapter <= stuck + 1 && System.currentTimeMillis() < until) { main.idleFor(1, TimeUnit.SECONDS); Thread.sleep(50) }
        assertTrue(Listening.chapter > stuck + 1)
        // 一直没有网络：停下来并说明原因
        var error: Listening.Error? = null
        val l = object : Listening.Listener { override fun onListeningChanged() = Unit; override fun onListeningError(e: Listening.Error) { error = e } }
        Listening.add(l); site.down = true
        val end = System.currentTimeMillis() + 30_000
        while (Listening.active && System.currentTimeMillis() < end) { main.idleFor(1, TimeUnit.SECONDS); Thread.sleep(20) }
        Listening.remove(l)
        assertFalse(Listening.active); assertEquals(Listening.Error.NETWORK, error)
    }
}
