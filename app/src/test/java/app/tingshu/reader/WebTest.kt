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
    @Volatile var slow = false
    @Volatile var verifyHome = false
    @Volatile var chapters = 12
    private val gbk = Charset.forName("GBK")

    init { thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.getOrNull()?.let { s -> thread(isDaemon = true) { runCatching { s.use { serve(it) } } } } } }
    fun close() = server.close()

    private fun serve(s: Socket) {
        val i = s.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val c = i.read(); if (c < 0) return; head.append(c.toChar()) }
        if (down) return
        if (slow) Thread.sleep(1000)
        val n = Regex("content-length: (\\d+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = String(ByteArray(n) { i.read().toByte() }, Charsets.ISO_8859_1)
        val (method, path) = head.lines()[0].split(" ")
        log.add("$method $path $body".trim())
        val (status, type, bytes) = reply(path, body, head.toString())
        s.getOutputStream().apply {
            write("HTTP/1.1 $status X\r\n${if (status == 302) "Location: ${String(bytes)}\r\n" else ""}Content-Type: $type\r\nSet-Cookie: sid=abc; Path=/\r\n${if (path == "/login" && "psw=right" in body && "code=7k2p" in body) "Set-Cookie: token=secret; Path=/; HttpOnly\r\n" else ""}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes); flush()
        }
    }

    private fun html(s: String) = Triple(200, "text/html; charset=utf-8", "<html><body>$s</body></html>".toByteArray())
    private fun item(id: Int, name: String) = "<div class='item hot'><h3><a href='/book/$id'>$name</a></h3><span class='au'>作者：张三</span><p class='intro'>简介第一行<br>第二行</p><i>最新：第${chapters}章</i></div>"

    private fun reply(path: String, body: String, head: String): Triple<Int, String, ByteArray> {
        val q = java.net.URLDecoder.decode(path.substringAfter("q=", ""), "UTF-8")
        return when {
            path.startsWith("/slow") -> { Thread.sleep(4_000); html("") }
            path.startsWith("/none") -> html("<p>没有结果</p>")
            path.startsWith("/error") -> Triple(500, "text/html", ByteArray(0))
            path.startsWith("/jump") -> Triple(302, "text/html", "/book/1".toByteArray())
            path.startsWith("/s?") -> html(if (q.isEmpty()) "" else item(1, "${q.removeSuffix("来信")}来信") + item(2, "旧书店"))
            // 只有按 GBK 编码的表单才认
            path == "/post" -> Triple(200, "text/html", "<html><head><meta charset=gb2312></head><body>${if (body == "key=" + java.net.URLEncoder.encode("山中", "GBK") + "&page=1") item(1, "山中來信镕") else ""}</body></html>".toByteArray(gbk))
            path.startsWith("/api") -> Triple(200, "application/json", """{"data":{"list":[{"id":1,"title":"山中来信","author":{"name":"张三"},"tags":["玄幻","连载"]},{"id":2,"title":"旧书店","author":{"name":"李四"},"tags":[]}]}}""".toByteArray())
            path == "/book/1" -> html("<h1>山中来信</h1><div id='info'><p>作者：张三</p></div><div id='intro'>很长的简介</div><a class='all' href='/toc/1'>全部章节</a>")
            path.startsWith("/toc/1") -> { // 倒序，分两页
                val p2 = "p=2" in path
                val half = chapters / 2
                html("<ul class='list'>" + (if (p2) half downTo 1 else chapters downTo half + 1).joinToString("") { "<li><a href='/c/$it.html'>第${it}章 标题$it</a></li>" } + "</ul>" + if (p2) "" else "<a class='next' href='/toc/1?p=2'>下一页</a>")
            }
            path == "/c/1.html" -> html("<div id='content'><script>x()</script>第1章 标题1<br><br>　　本章第一页。<br>请记住本站网址<br>${para(1)}</div><a id='nx' href='/c/1_2.html'>下一页</a>")
            path == "/c/1_2.html" -> html("<div id='content'>　　本章第二页。</div><a id='nx' href='/c/2.html'>下一章</a>")
            path.startsWith("/c/") -> path.filter { it.isDigit() }.toInt().let { html("<div id='content'><p>${para(it)}</p></div><a id='nx' href='/c/${it + 1}.html'>下一章</a>") }
            path == "/code.png" -> Triple(200, "image/png", java.io.ByteArrayOutputStream().also { o -> Bitmap.createBitmap(160, 60, Bitmap.Config.ARGB_8888).also { b -> Canvas(b).run { drawColor(-1); drawText("7k2p", 20f, 45f, android.graphics.Paint().apply { textSize = 44f }) } }.compress(Bitmap.CompressFormat.PNG, 100, o) }.toByteArray())
            path == "/login" -> html(if ("psw=right" in body && "code=7k2p" in body) "ok" else "密码错误")
            path.startsWith("/member") -> html(if ("token=secret" in head || "x-token: t1" in head.lowercase()) item(1, "会员的书") else "<p>请先登录</p>")
            path.startsWith("/away") -> Triple(302, "text/html", "http://localhost:${server.localPort}/echo".toByteArray())
            path == "/echo" -> html(head.replace("\r\n", "|"))
            path == "/lib.js" -> Triple(200, "text/javascript", "function shared(s) { return '<' + s + '>' }".toByteArray())
            path == "/verify" || path == "/" && verifyHome -> if ("pass=1" in head) html(item(3, "山中验证")) else Triple(403, "text/html", "<title>Just a moment...</title><script>window._cf_chl_opt={}</script>".toByteArray())
            path == "/cookie" && "token=secret" in head -> html("secret")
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
        Browser.init(app)
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
    }
    @After fun tearDown() { service?.destroy(); ShadowTextToSpeech.reset(); site.close(); Browser.engine = null }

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
            "importPackage(java.io)", "new Packages.java.io.File('${secret.path}')", "new Packages.java.net.URL('file://${secret.path}').openStream()", "Packages.java.lang.Class.forName('java.lang.Runtime')", "Packages.java.lang.String.class.getClassLoader()", "Packages.java.util.ArrayList.getClass()", "Packages.javax.crypto.Cipher.getInstance('AES').getProvider().getService('a','b')", "new (new JavaImporter(Packages.java.io)).FileInputStream('${secret.path}')", "Packages.java.lang.Thread.currentThread()", "Packages.java.lang.System.getProperty('user.home')", "getClass()", "java.ajax('file://${secret.path}')", "java.connect('content://x')")) {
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
        assertEquals("张三", r[0].author); assertEquals(site.base + "/book/1", r[0].bookUrl); assertEquals("简介第一行 第二行", r[0].intro); assertEquals("第12章", r[0].latest)
        val i = c.info(r[0])
        assertEquals((1..12).map { "第${it}章 标题$it" }, i.chapters.map { it.title })
        val t = c.content(emptyMap(), i.vars, i.chapters[0], i.chapters[1].url)
        assertTrue(t, t.contains("本章第一页") && t.contains("本章第二页")); assertFalse(t.contains("请记住本站")); assertFalse(t.contains("x()")); assertFalse("不能把下一章接进来", t.contains("第2章"))
    }

    @Test fun postGbkJsonAndScriptSearch() {
        assertEquals("山中來信镕", client(site.source("乙", "/post,{\"method\":\"POST\",\"charset\":\"gbk\",\"body\":\"key={{key}}&page={{page}}\"}")).search("山中").single().name)
        val json = site.source("丙", "/api?q={{key}}") { put("ruleSearch", JSONObject().put("bookList", "$.data.list[*]").put("name", "$.title").put("author", "$.author.name").put("bookUrl", "/book/{{$.id}}").put("kind", "$.tags[*]")) }
        client(json).search("山").let { assertEquals(listOf("张三", "李四"), it.map { b -> b.author }); assertEquals(site.base + "/book/2", it[1].bookUrl); assertEquals("玄幻 · 连载", it[0].kind) }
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
            site.source("文件", id = "/m").put("bookSourceType", 3), site.source("没有搜索", id = "/n").put("searchUrl", "")))
        assertEquals(2, first.added); assertEquals(0, first.updated); assertEquals(2, first.duplicates); assertEquals(mapOf("不是小说、漫画或有声书" to 1, "不支持搜索" to 1), first.skipped)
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
        assertEquals("小说书源 5", a.findViewById<TextView>(R.id.title).text)
        a.findViewById<View>(R.id.check).performClick()
        settle { message().contains("正常") }
        assertTrue(message(), message().startsWith("正常 2 个，搜不到书 1 个，打不开/太慢 2 个"))
        assertEquals(mapOf("好的" to SourceState.OK, "没结果" to SourceState.EMPTY, "报错" to SourceState.DEAD, "关站" to SourceState.DEAD, "说明不是关键词" to SourceState.OK), sources.list().associate { it.name to it.state })
        press()
        val list = a.findViewById<ListView>(R.id.list)
        assertEquals("只列出打不开的", 2, list.adapter.count); assertEquals("删除 2 个", a.findViewById<TextView>(R.id.delete).text.toString())
        main.idleFor(500, TimeUnit.MILLISECONDS); shot(a, "20-sources-dead")
        a.findViewById<View>(R.id.delete).performClick(); main.idle()
        assertEquals("确认之前不删", 5, sources.list().size)
        press(); settle()
        assertEquals(setOf("好的", "没结果", "说明不是关键词"), sources.list().map { it.name }.toSet())
        assertEquals("小说书源 3", a.findViewById<TextView>(R.id.title).text); assertEquals(3, list.adapter.count)
        shot(a, "21-sources")
    }

    @Test fun slowSourcesAreDroppedAfterOnePass() {
        sources.import(parse(site.source("好的"), site.source("慢的", "/slow", "/s"), site.source("网页慢", "/search?q={{key}},{'webView':true}", "/w"), site.source("网页好", "/good?q={{key}},{'webView':true}", "/g"),
            site.source("网页关站", "/search?q={{key}},{'webView':true}", "").put("bookSourceUrl", "http://127.0.0.1:1")))
        val opened = Collections.synchronizedList(ArrayList<String>())
        Browser.engine = { q, _, _, _, _ -> opened.add(q.url); if ("/good" !in q.url) Thread.sleep(20_000); Browser.Page(q.url, "<div class=item><h3><a href='/book/1'>书</a></h3></div>") }
        val began = System.nanoTime(); var last = 0 to 0
        try { assertTrue(sources.check(sources.list().map { it.key }, { false }, 1_500) { n, t -> synchronized(site) { if (n > last.first) last = n to t } }) } finally { Browser.engine = null }
        assertTrue("不再等慢的，也不复测", (System.nanoTime() - began) / 1e9 < 5)
        assertEquals(5 to 5, last)
        assertEquals(mapOf("好的" to SourceState.OK, "慢的" to SourceState.DEAD, "网页慢" to SourceState.DEAD, "网页好" to SourceState.OK, "网页关站" to SourceState.DEAD), sources.list().associate { it.name to it.state })
        assertTrue(sources.list().first { it.name == "慢的" }.note.startsWith("太慢")); assertEquals("慢的只试一次", 1, site.log.count { "/slow" in it })
        assertEquals("网站已关的不开网页", 2, opened.size)
    }

    @Test fun offlinePhoneDoesNotMarkSourcesDead() {
        sources.import(parse(site.source("甲"), site.source("乙", id = "/b")))
        site.down = true
        assertFalse(sources.check(sources.list().map { it.key }, { false }) { _, _ -> })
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
        SourcesActivity::class.java.getDeclaredMethod("pick").apply { isAccessible = true }.invoke(a)
        assertEquals("只列出 JSON", listOf("application/json", "text/json", "application/x-json"), shadowOf(a).nextStartedActivityForResult.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)!!.toList())
        assertEquals("新增 2 个小说书源", once()); assertEquals("新增 0 个小说书源\n跳过 2 个重复的", once())
        f.writeText("不是书源"); assertEquals("内容不是书源 JSON", once())
        f.writeText("""{"version":2,"entry_package":"p","download_url":"http://x/y.jar"}"""); assertEquals("程序包的下载地址不是 https，不安全，没有导入", once())
        f.writeText("""{"version":2,"entry_package":"p","download_url":"https://x/y.jar","update_msg":"修好了"}"""); once().let { m -> assertTrue(m, "别人写的程序" in m && "https://x/y.jar" in m && "修好了" in m) }
    }

    // ---- 整理结果 ----

    @Test fun tidiesNames() {
        for ((raw, want) in listOf("《诡秘之主》最新章节" to "诡秘之主", "诡秘之主最新章节列表" to "诡秘之主", "书名：诡秘之主 [连载中]" to "诡秘之主", "  \n 诡秘之主\n 爱潜水的乌贼 著\n简介很长很长" to "诡秘之主",
            "[玄幻]《诡秘之主》全文阅读" to "诡秘之主", "诡秘之主txt下载" to "诡秘之主", "1. 诡秘之主" to "诡秘之主", "推荐" to "推荐", "1984" to "1984", "三体（番外）" to "三体（番外）", "重读《红楼梦》" to "重读《红楼梦》", "全文阅读" to "全文阅读", "第九特区" to "第九特区", "3号军官" to "3号军官"))
            assertEquals(raw, want, Tidy.name(raw))
        for ((raw, want) in listOf("作者：乌贼" to "乌贼", "作 者:乌贼 / 玄幻" to "乌贼", "作者：\n乌贼" to "乌贼", "乌贼 著" to "乌贼", "作者：乌贼 状态：连载" to "乌贼", "2024-01-02" to "", "类别：玄幻 作者：乌贼 字数：12" to "乌贼", "J.K.罗琳" to "J.K.罗琳", "加西亚·马尔克斯" to "加西亚·马尔克斯", "作者：列夫·托尔斯泰 · 文学" to "列夫·托尔斯泰", "我会更新的" to "我会更新的", "乌贼 更新：今天" to "乌贼", "乌贼 更新时间 2024" to "乌贼"))
            assertEquals(raw, want, Tidy.author(raw))
        assertEquals("玄幻 · 连载 · 123万字", Tidy.kind("分类：玄幻\n连载,123万字\n2024-01-01"))
        assertEquals("一个故事", Tidy.intro("内容简介：\n 一个故事", "书")); assertEquals("第5章", Tidy.latest("最新章节：第5章\n x"))
    }

    @Test fun matchesWords() {
        val s = BookSource(site.source("x")); fun b(n: String, a: String) = WebResult(n, a, "u", "", "", "", s, emptyMap())
        assertTrue(Tidy.relevant(b("诡秘之主", "乌贼"), "诡秘之主 乌贼")); assertTrue(Tidy.relevant(b("诡秘之主", "乌贼"), "诡秘")); assertTrue(Tidy.relevant(b("诡秘 之主", ""), "诡秘之主"))
        assertFalse(Tidy.relevant(b("诡秘之主", "别人"), "诡秘之主 乌贼")); assertFalse(Tidy.relevant(b("旧书店", "乌贼"), "诡秘"))
    }

    /** 快的书源先搜，老是连不上的排最后；手机没网时不记 */
    @Test fun ordersSourcesBySpeed() {
        sources.import(parse(site.source("坏", id = "/1"), site.source("慢", id = "/2"), site.source("快", id = "/3"), site.source("没试过", id = "/4")))
        val k = sources.list().associate { it.name to it.key }
        sources.record(mapOf(k["坏"]!! to -1L, k["慢"]!! to 8000L, k["快"]!! to 200L)); sources.record(mapOf(k["坏"]!! to -1L, k["快"]!! to 200L))
        assertEquals(listOf("快", "没试过", "慢", "坏"), sources.searchable().map { x -> k.entries.first { it.value == x }.key })
        assertEquals(setOf(k["坏"]), sources.flaky())
        repeat(3) { sources.record(mapOf(k["快"]!! to -1L)) }
        assertEquals("没网时不怪书源", setOf(k["坏"]), sources.flaky())
        sources.record(mapOf(k["坏"]!! to 100L)); assertTrue(sources.flaky().isEmpty())
    }

    /** 1.5 的书源库升级后，书源都还在 */
    @Test fun upgradesSourceDatabase() {
        SourceStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        sources.close(); app.deleteDatabase("sources.db")
        app.openOrCreateDatabase("sources.db", 0, null).use { db ->
            db.execSQL("CREATE TABLE source (key TEXT PRIMARY KEY, print TEXT, name TEXT, grp TEXT, url TEXT, updated INTEGER, state INTEGER DEFAULT 0, note TEXT DEFAULT '', json TEXT)")
            db.execSQL("INSERT INTO source (key, print, name, grp, url, updated, json) VALUES ('k', 'p', '旧书源', '', 'u', 1, ?)", arrayOf(site.source("旧书源").toString())); db.version = 1
        }
        val s = SourceStore.get(app)
        assertEquals("旧书源", s.list().single().name); assertEquals(listOf("k"), s.searchable()); s.record(mapOf("k" to 5L)); assertTrue(s.flaky().isEmpty())
    }

    @Test fun alignsChaptersBetweenSources() {
        val old = listOf("第一章 雨夜", "第二章 旧书店", "第三章 渡口", "第四章 远行")
        assertEquals("章号写法不同", 2, Tidy.align(old, 2, listOf("第1章 雨夜", "第2章 旧书店", "第3章 渡口（求票）", "第4章 远行")))
        assertEquals("前面多了几章", 4, Tidy.align(old, 2, listOf("上架感言", "请假条", "1.雨夜", "2、旧书店", "3 渡口", "4 远行")))
        assertEquals("章名改了看章号", 3, Tidy.align(old, 3, listOf("第1章 a", "第2章 b", "第3章 c", "第4章 d")))
        assertEquals("都对不上按位置", 1, Tidy.align(old, 3, listOf("甲", "乙")))
        assertEquals("同名章节取章号一致的", 5, Tidy.align(List(6) { "第${it + 1}章 战斗" }, 5, List(6) { "第${it + 1}章 战斗" }))
    }

    // ---- 浏览器、解密 ----

    @Test fun decryptsLikeSourcesExpect() {
        val r = rules()
        val enc = "java.createSymmetricCrypto('AES/CBC/PKCS5Padding','0123456789abcdef','fedcba9876543210')"
        assertEquals("山中来信", r.string("@js:var c = $enc; c.decryptStr(c.encryptBase64('山中来信'))"))
        assertEquals("山中来信", r.string("@js:var c = $enc; c.decryptStr(c.encryptHex('山中来信'))"))
        assertEquals("山中来信", r.string("@js:java.aesBase64DecodeToString($enc.encryptBase64('山中来信'),'0123456789abcdef','AES/CBC/PKCS5Padding','fedcba9876543210')"))
        assertEquals("山中来信", r.string("@js:var c = java.createSymmetricCrypto('AES/ECB/PKCS7Padding','0123456789abcdef'); String(c.decryptStr(c.encryptBase64('山中来信')))"))
        assertEquals("山中来信", r.string("@js:var c = java.createSymmetricCrypto('DESede/CBC/ZeroPadding','0123456789abcdef01234567','01234567'); c.decryptStr(c.encryptBase64('山中来信'))"))
        assertEquals("内容解密失败，书源的规则可能过期了", runCatching { r.string("@js:$enc.decryptStr('AAAA')") }.exceptionOrNull()?.message)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", r.string("@js:java.digestHex('abc','MD5')"))
        assertEquals("80070713463e7749b90c2dc24911e275", r.string("@js:java.HMacHex('The quick brown fox jumps over the lazy dog','HmacMD5','key')"))
        // 有些书源直接用 Java 的加密类
        assertEquals("山中来信", r.string("""@js:var j = new JavaImporter(); j.importPackage(Packages.java.lang, Packages.javax.crypto, Packages.javax.crypto.spec, Packages.java.util);
            with (j) { var k = new SecretKeySpec(java.strToBytes('0123456789abcdef'), 'AES'); var iv = new IvParameterSpec(java.strToBytes('fedcba9876543210'));
              var a = Cipher.getInstance('AES/CBC/PKCS5Padding'); a.init(Cipher.ENCRYPT_MODE, k, iv); var e = Base64.getEncoder().encodeToString(a.doFinal(java.strToBytes('山中来信')));
              var b = Cipher.getInstance('AES/CBC/PKCS5Padding'); b.init(2, k, iv); String(new String(b.doFinal(Base64.getDecoder().decode(e)), 'UTF-8')) }"""))
        assertEquals("c", r.string("@js:var m = Packages.java.security.MessageDigest.getInstance('MD5'); m.update(java.strToBytes('1')); ('' + java.md5Encode('1')).charAt(0)"))
        assertEquals("https://a.com|/b/c|2", r.string("@js:var u = java.toURL('https://a.com/b/c?x=1&y=2'); u.origin + '|' + u.pathname + '|' + u.searchParams.y"))
        assertEquals("山中来信", r.string("""@js:var j = JavaImporter(Packages.javax.crypto, Packages.javax.crypto.spec);
            with (j) { var k = SecretKeyFactory.getInstance('DES').generateSecret(new DESKeySpec(java.strToBytes('01234567')));
              var a = Cipher.getInstance('DES/ECB/PKCS5Padding'); a.init(1, k); var e = a.doFinal(java.strToBytes('山中来信'));
              var b = Cipher.getInstance('DES/ECB/PKCS5Padding'); b.init(2, k); java.bytesToStr(b.doFinal(e)) }"""))
        assertEquals("b", r.string("@js:'xaby'.match(/a(b)/)?.[1]"))
    }

    @Test fun opensPagesInBrowser() {
        val asked = ArrayList<String>()
        Browser.engine = { q, html, js, src, _ -> asked.add("${q.method} ${q.url} ${js ?: ""}${src ?: ""}".trim())
            when { html != null -> Browser.Page(q.url, "脚本:$html"); src != null -> Browser.Page(q.url, "http://m/1.txt"); "/s?" in q.url -> Browser.Page(q.url, "<div class=item><h3><a href='/book/1'>山中来信</a></h3></div>"); js != null -> Browser.Page(q.url, "<div id=content>网页脚本生成的正文</div>"); else -> Browser.Page(q.url, "<p>页面</p>") } }
        val s = site.source("浏览器", "/s?q={{key}},{\"webView\": true}") { getJSONObject("ruleContent").put("webJs", "go()") }
        assertTrue(BookSource(s).browserSearch); assertFalse(BookSource(site.source("x", "/s?q=1,{\"webView\": false}")).browserSearch); assertFalse(BookSource(site.source("x")).browserSearch)
        val c = client(s)
        assertEquals("山中来信", c.search("山").single().name)
        assertEquals("网页脚本生成的正文", c.content(emptyMap(), emptyMap(), WebChapter("一", site.base + "/c/3.html", false), null))
        val r = rules()
        assertEquals("<p>页面</p>", r.string("@js:java.webView(null, 'http://h.com/p', null)"))
        assertEquals("脚本:<i>", r.string("@js:java.webView('<i>', null, 'x')"))
        assertEquals(listOf("GET ${site.base}/s?q=%E5%B1%B1", "GET ${site.base}/c/3.html go()", "GET http://h.com/p", "GET http://h.com/d/ x"), asked)
    }

    @Test fun givesScriptsWhatTheyExpect() {
        val s = site.source("公共库") { put("jsLib", "{\"lib\": \"${site.base}/lib.js\"}"); getJSONObject("ruleContent").put("replaceRegex", "@js:shared(chapter.title + book.name + result.length)") }
        assertTrue(client(s).content(mapOf("name" to "书"), emptyMap(), WebChapter("第一章", site.base + "/c/3.html", false), null).matches(Regex("<第一章书\\d+>")))
        val r = rules()
        assertEquals("空", r.string("@js:source.getLoginInfoMap().get('账号') || '空'"))
        assertEquals("山中", r.string("@js:java.tripleDESDecodeStr(java.tripleDESEncodeBase64Str('山中','0123456789abcdef01234567','CBC','PKCS5Padding','01234567'),'0123456789abcdef01234567','CBC','PKCS5Padding','01234567')"))
        assertTrue(r.string("@js:java.get('${site.base}/lib.js', {}).headers()['content-type']").startsWith("text/javascript"))
    }

    @Test fun asksUserToVerify() {
        val s = site.source("要验证", "/verify")
        val e = runCatching { client(s).search("山") }.exceptionOrNull()
        assertTrue("$e", e is VerifyException)
        assertTrue(runCatching { rules().string("@js:java.startBrowserAwait('/login', '登录')") }.exceptionOrNull().let { it is VerifyException && it.url == "http://h.com/login" })
        // 检测时算“还在”，不会被一键删除
        site.verifyHome = true
        sources.import(parse(site.source("只有首页要验证", "/404")))
        sources.check(sources.list().map { it.key }, { false }) { _, _ -> }
        assertEquals(SourceState.EMPTY, sources.list().single().state)
        // 用户在应用内浏览器里完成之后，带上 cookie 就能取到
        Http.setCookies(site.base, "pass=1")
        assertEquals("山中验证", client(s).search("山").single().name)
        Http.clearCookies(site.base)
        // 网站只认浏览器时，验证过的网站自动改用浏览器打开
        Browser.engine = { q, _, _, _, _ -> Browser.Page(q.url, "<div class=item><h3><a href='/book/1'>浏览器里的书</a></h3></div>") }
        assertTrue(runCatching { client(s).search("山") }.isFailure)
        Browser.remember(site.base + "/verify", BookSource(s).key); assertEquals("浏览器里的书", client(s).search("山").single().name)
        sources.import(parse(s)); Browser.engine = null
        val a = Robolectric.buildActivity(BrowserActivity::class.java, BrowserActivity.intent(app, site.base + "/verify,{\"a\":1}", BookSource(site.source("要验证") { put("header", "{\"User-Agent\":\"UA1\"}") }))).setup().get(); settle()
        assertEquals("UA1", a.findViewById<android.view.ViewGroup>(R.id.web).getChildAt(0).let { (it as android.webkit.WebView).settings.userAgentString })
        a.findViewById<View>(R.id.done).performClick(); assertTrue(a.isFinishing)
        assertTrue(Robolectric.buildActivity(BrowserActivity::class.java, BrowserActivity.intent(app, "file:///data", BookSource(s))).setup().get().isFinishing)
    }
}

/** 搜书、阅读、换源、听书的界面流程 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WebScreenTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val site = MockSite()
    private val sources get() = SourceStore.get(app)
    private val books get() = BookStore.get(app)
    private var service: ServiceController<TtsService>? = null

    @Before fun setUp() {
        for (c in listOf(BookStore::class.java, Prefs::class.java, SourceStore::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        Browser.init(app)
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
    }
    @After fun tearDown() { service?.destroy(); ShadowTextToSpeech.reset(); site.close(); Browser.engine = null }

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

    private fun parse(vararg j: JSONObject) = BookSource.parse(JSONArray(j.toList()).toString()) { "" }

    /** 用户为甲书源登录后，乙书源的脚本不能读到、也不能借用登录状态 */
    @Test fun keepsLoginToItsSource() {
        val a = site.source("甲", id = "/a"); val b = site.source("乙", id = "/b")
        val url = site.base + "/cookie"
        Http.setCookies(url, "token=secret")
        Browser.remember(url, BookSource(a).key)
        val steal = listOf("cookie.getCookie('$url')", "cookie.getKey('$url', 'token')", "java.getCookie('$url')", "java.ajax('$url')", "java.get('$url', {}).body()", "java.connect('$url').cookie('token')", "java.webView('<p>', '$url', 'document.cookie')", "java.webView(null, '$url', null)", "java.ajax('$url,{\"webView\":true}')")
        Browser.engine = { q, _, _, _, _ -> Browser.Page(q.url, "secret") }
        fun run(s: org.json.JSONObject, js: String) = runCatching { SourceClient(BookSource(s)).let { Rules("", site.base, it.scope()) }.string("@js:$js") }
        for (js in steal) { assertTrue("甲可以用 $js", "secret" in run(a, js).getOrThrow()); assertFalse("乙不能用 $js", "secret" in run(b, js).getOrDefault("")) }
        run(b, "cookie.removeCookie('$url')"); run(b, "cookie.setCookie('$url', 'token=x')")
        assertEquals("乙也不能改", "secret", Http.cookie(url, "token"))
        assertTrue(runCatching { Browser.load(Request("file:///data/data/x")) }.isFailure)
        assertTrue(Browser.visited("http://a.b.com/", "k").not().also { Browser.remember("https://www.b.com/login", "k") } && Browser.visited("http://a.b.com/", "k") && Browser.locked("http://b.com", "z") && !Browser.locked("http://c.com", "z"))
        Http.clearCookies(url)
    }

    // ---- 界面 ----

    private fun openBook(): Pair<ReaderActivity, String> {
        sources.import(parse(site.source("甲书源"), site.source("乙书源", id = "/b"), site.source("坏的", "/error", "/e")))
        val s = Robolectric.buildActivity(SearchActivity::class.java).setup().get(); settle()
        assertEquals("可用书源 3 个", s.findViewById<TextView>(R.id.status).text)
        s.findViewById<EditText>(R.id.query).setText("山中"); s.findViewById<View>(R.id.go).performClick()
        settle { s.findViewById<TextView>(R.id.status).text.startsWith("找到") }
        assertEquals("找到 1 本 · 1 个没响应", s.findViewById<TextView>(R.id.status).text)
        val list = s.findViewById<ListView>(R.id.results)
        assertEquals("同一本书合并成一条，不相关的收起来", 2, list.adapter.count)
        assertEquals("另有 1 本书名里没有“山中”，点这里显示", list.getChildAt(1).findViewById<TextView>(R.id.more).text.toString())
        shot(s, "22-search")
        shadowOf(list).performItemClick(1); main.idle(); settle(); shot(s, "22b-search-all")
        assertEquals("旧书店", list.getChildAt(1).findViewById<TextView>(R.id.name).text.toString())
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
        assertEquals("同时弹出菜单，可以换源", View.VISIBLE, c.findViewById<View>(R.id.source).visibility)
        shot(c, "26-web-retried")
        // 删除书源不影响已加入的书
        sources.delete(sources.list().map { it.key }); assertNotNull(books.open(id)!!.load(7))
        books.delete(id); assertNull(books.open(id))
    }

    /** 一次来很多结果也不能卡住界面 */
    @Test fun staysSmoothWithManyResults() {
        sources.import(parse(site.source("甲书源")))
        val s = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        s.findViewById<EditText>(R.id.query).setText("山中"); s.findViewById<View>(R.id.go).performClick()
        val go = s.findViewById<TextView>(R.id.go); assertEquals("停止", go.text)
        settle { go.text == "搜索" }
        val src = BookSource(site.source("大书源")); val add = SearchActivity::class.java.getDeclaredMethod("add", List::class.java).apply { isAccessible = true }
        val t = System.currentTimeMillis()
        for (i in 0 until 1000) { add.invoke(s, List(30) { j -> WebResult("山中第${i * 30 + j}号", "作者$j", "u$i-$j", "", "", "", src, emptyMap()) }); if (i % 20 == 0) main.idleFor(300, TimeUnit.MILLISECONDS) }
        main.idleFor(1, TimeUnit.SECONDS)
        val ms = System.currentTimeMillis() - t
        assertEquals(30_001, s.findViewById<ListView>(R.id.results).adapter.count - 1)
        assertTrue("$ms ms", ms < 15_000); println("30000 条结果 $ms ms")
    }

    @Test fun stopsSearch() {
        site.slow = true
        sources.import(parse(*Array(40) { site.source("书源$it", id = "/$it") }))
        val s = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        s.findViewById<EditText>(R.id.query).setText("山中"); val go = s.findViewById<TextView>(R.id.go); go.performClick()
        settle(); go.performClick(); main.idle()
        assertEquals("搜索", go.text); assertEquals("已停止 · 没有找到", s.findViewById<TextView>(R.id.status).text.toString())
        Thread.sleep(300); main.idle(); assertTrue("停止不算书源的错", sources.flaky().isEmpty())
        site.slow = false; go.performClick(); settle { go.text == "搜索" }
        assertTrue(s.findViewById<TextView>(R.id.status).text.startsWith("找到 1 本"))
    }

    /** 没点“完成”就返回，登录状态也不能给别的书源用；可以一次退出全部登录 */
    @Test fun locksLoginEvenWithoutDone() {
        val a = BookSource(site.source("甲", id = "/a")); val b = BookSource(site.source("乙", id = "/b"))
        val c = Robolectric.buildActivity(BrowserActivity::class.java, BrowserActivity.intent(app, site.base + "/", a)).setup()
        val w = c.get().findViewById<android.view.ViewGroup>(R.id.web).getChildAt(0) as android.webkit.WebView
        shadowOf(w).webViewClient.onPageFinished(w, "https://login.other.com/oauth")
        c.get().onBackPressed()
        assertTrue(Browser.locked(site.base, b.key)); assertFalse(Browser.locked(site.base, a.key))
        assertTrue("第三方登录页谁都不能用", Browser.locked("https://www.other.com", a.key) && Browser.locked("https://www.other.com", b.key))
        Http.setCookies(site.base, "token=1"); Browser.clearLogins()
        assertFalse(Browser.hasLogins); assertFalse(Browser.locked(site.base, b.key)); assertNull(Http.cookie(site.base, "token"))
    }

    @Test fun leadsToVerification() {
        sources.import(parse(site.source("甲书源"), site.source("要验证", "/verify", id = "/v"), site.source("坏书源", "/500", id = "/z")))
        val s = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        s.findViewById<EditText>(R.id.query).setText("山中"); s.findViewById<View>(R.id.go).performClick()
        val status = s.findViewById<TextView>(R.id.status)
        settle { status.text.startsWith("找到") }
        assertEquals("找到 1 本 · 1 个没响应 · 1 个要验证，点这里", status.text.toString())
        status.performClick(); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0); main.idle()
        val i = shadowOf(s).nextStartedActivityForResult.intent
        assertEquals(site.base + "/verify", i.getStringExtra("url"))
        Http.setCookies(site.base, "pass=1"); shadowOf(s).receiveResult(i, android.app.Activity.RESULT_OK, null)
        settle { status.text.toString() == "找到 2 本 · 1 个没响应" }
        Http.clearCookies(site.base)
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
}

/** 换源和听网上的书 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WebListenTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val site = MockSite()
    private val sources get() = SourceStore.get(app)
    private val books get() = BookStore.get(app)
    private var service: ServiceController<TtsService>? = null

    @Before fun setUp() {
        for (c in listOf(BookStore::class.java, Prefs::class.java, SourceStore::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        Browser.init(app)
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
    }
    @After fun tearDown() { service?.destroy(); ShadowTextToSpeech.reset(); site.close(); Browser.engine = null }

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

    private fun parse(vararg j: JSONObject) = BookSource.parse(JSONArray(j.toList()).toString()) { "" }

    /** 用户为甲书源登录后，乙书源的脚本不能读到、也不能借用登录状态 */
    @Test fun keepsLoginToItsSource() {
        val a = site.source("甲", id = "/a"); val b = site.source("乙", id = "/b")
        val url = site.base + "/cookie"
        Http.setCookies(url, "token=secret")
        Browser.remember(url, BookSource(a).key)
        val steal = listOf("cookie.getCookie('$url')", "cookie.getKey('$url', 'token')", "java.getCookie('$url')", "java.ajax('$url')", "java.get('$url', {}).body()", "java.connect('$url').cookie('token')", "java.webView('<p>', '$url', 'document.cookie')", "java.webView(null, '$url', null)", "java.ajax('$url,{\"webView\":true}')")
        Browser.engine = { q, _, _, _, _ -> Browser.Page(q.url, "secret") }
        fun run(s: org.json.JSONObject, js: String) = runCatching { SourceClient(BookSource(s)).let { Rules("", site.base, it.scope()) }.string("@js:$js") }
        for (js in steal) { assertTrue("甲可以用 $js", "secret" in run(a, js).getOrThrow()); assertFalse("乙不能用 $js", "secret" in run(b, js).getOrDefault("")) }
        run(b, "cookie.removeCookie('$url')"); run(b, "cookie.setCookie('$url', 'token=x')")
        assertEquals("乙也不能改", "secret", Http.cookie(url, "token"))
        assertTrue(runCatching { Browser.load(Request("file:///data/data/x")) }.isFailure)
        assertTrue(Browser.visited("http://a.b.com/", "k").not().also { Browser.remember("https://www.b.com/login", "k") } && Browser.visited("http://a.b.com/", "k") && Browser.locked("http://b.com", "z") && !Browser.locked("http://c.com", "z"))
        Http.clearCookies(url)
    }

    private fun Activity.touch(fx: Float) {
        val v = findViewById<View>(R.id.reader); val t = android.os.SystemClock.uptimeMillis()
        for (m in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) v.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, m, v.width * fx, v.height / 2f, 0))
        main.idleFor(500, TimeUnit.MILLISECONDS)
    }

    private fun openBook(): Pair<ReaderActivity, String> {
        sources.import(parse(site.source("甲书源"), site.source("乙书源", id = "/b"), site.source("坏的", "/error", "/e")))
        val s = Robolectric.buildActivity(SearchActivity::class.java).setup().get(); settle()
        assertEquals("可用书源 3 个", s.findViewById<TextView>(R.id.status).text)
        s.findViewById<EditText>(R.id.query).setText("山中"); s.findViewById<View>(R.id.go).performClick()
        settle { s.findViewById<TextView>(R.id.status).text.startsWith("找到") }
        assertEquals("找到 1 本 · 1 个没响应", s.findViewById<TextView>(R.id.status).text)
        val list = s.findViewById<ListView>(R.id.results)
        assertEquals("同一本书合并成一条，不相关的收起来", 2, list.adapter.count)
        assertEquals("另有 1 本书名里没有“山中”，点这里显示", list.getChildAt(1).findViewById<TextView>(R.id.more).text.toString())
        shot(s, "22-search")
        shadowOf(list).performItemClick(1); main.idle(); settle(); shot(s, "22b-search-all")
        assertEquals("旧书店", list.getChildAt(1).findViewById<TextView>(R.id.name).text.toString())
        shadowOf(list).performItemClick(0); main.idle()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0)
        settle { books.list().isNotEmpty() }
        val id = books.list().single().id
        settle { shadowOf(s).peekNextStartedActivity() != null }
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get()
        settle { books.open(id)!!.ready(0) != null }; settle(); main.idleFor(500, TimeUnit.MILLISECONDS)
        return a to id
    }

    @Test fun switchesSourceInReader() {
        val (first, id) = openBook()
        books.saveProgress(id, 4, 20, 0.4f)
        site.chapters = 20
        sources.import(parse(site.source("新书源", id = "/new"), site.source("没有正文", id = "/x") { getJSONObject("ruleContent").put("content", "id.none@html") }))
        first.finish()
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get()
        settle { books.open(id)!!.ready(4) != null }; settle()
        a.touch(0.5f); assertEquals(View.VISIBLE, a.findViewById<View>(R.id.source).visibility); shot(a, "27-menu-source")
        fun open(): Pair<android.app.AlertDialog, ListView> {
            a.findViewById<View>(R.id.source).performClick()
            val d = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
            settle { d.findViewById<TextView>(R.id.status).text.startsWith("上次找到 1 个") } // 搜书时就知道还有乙书源
            d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
            settle { d.findViewById<TextView>(R.id.status).text.startsWith("找到") }
            return d to d.findViewById(R.id.choices)
        }
        fun pick(l: ListView, name: String) { val i = (0 until l.adapter.count).first { l.adapter.getView(it, null, l).findViewById<TextView>(R.id.name).text.toString() == name }; shadowOf(l).performItemClick(i); main.idle() }
        val (d, l) = open()
        assertEquals("正在用的 1 个，加上另外 3 个", 4, l.adapter.count)
        settle(); d.window!!.decorView.let { v -> System.getProperty("shots").orEmpty().ifEmpty { null }?.let { dir -> val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b)); File(dir, "28-switch.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
        // 取不到正文的不换，原来的不受影响
        pick(l, "没有正文"); settle { ShadowAlertDialog.getLatestAlertDialog().let { it !== d && message().startsWith("没有取到正文") } }; press()
        assertEquals(12, books.open(id)!!.chapters.size)
        pick(l, "新书源"); settle { books.open(id)!!.chapters.size == 20 }; settle()
        val b = books.open(id) as WebBook
        assertEquals("新书源", b.sourceName); assertEquals("山中来信", b.meta.title); assertEquals(4, books.progress(id)!!.chapter); assertEquals(20, books.progress(id)!!.offset)
        assertEquals(1, books.list().size); assertFalse(d.isShowing)
        // 换源后更新目录：更新的是这一本，不会多出一本
        site.chapters = 22
        assertEquals(2, books.updateWeb(id)); assertEquals(1, books.list().size); assertEquals(22, books.open(id)!!.chapters.size); assertEquals(4, books.progress(id)!!.chapter)
        // 再开换源：不用重新搜，原来的书源也在，可以换回去
        main.idle(); site.log.clear()
        val a2 = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get(); settle()
        a2.findViewById<View>(R.id.source).performClick()
        val d2 = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        settle { d2.findViewById<TextView>(R.id.status).text.startsWith("上次找到 3 个") }
        assertTrue("没有重新搜索 ${site.log}", site.log.none { "/s?" in it })
        pick(d2.findViewById(R.id.choices), "甲书源"); settle { (books.open(id) as WebBook).sourceName == "甲书源" }; settle()
        assertEquals(4, books.progress(id)!!.chapter)
        // 换走以后再从搜索里加入原书源的同一本：另放一本，不覆盖换过源的
        val back = (books.open(id) as WebBook).asResult()
        assertEquals(id, books.findWeb(back))
        val other = books.others(id).first { it.source.name == "新书源" }
        val info = SourceClient(other.source).info(other)
        books.switchWeb(id, other, info, 4, 0)
        assertNull(books.findWeb(back)); val m = books.addWeb(back, SourceClient(back.source).info(back))
        assertNotEquals(id, m.id); assertEquals(2, books.list().size); assertEquals("新书源", (books.open(id) as WebBook).sourceName); assertEquals(m.id, books.findWeb(back))
        // 本地 TXT 没有换源
        val f = File(app.cacheDir, "本地.txt").apply { writeText("第一章 a\n" + "正文。".repeat(200)) }
        val local = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, books.import(app.contentResolver, Uri.fromFile(f)).id)).setup().get()
        assertEquals(View.GONE, local.findViewById<View>(R.id.source).visibility)
    }

    @Test fun keepsListeningAfterSwitch() {
        site.chapters = 60
        val (first, id) = openBook(); first.finish()
        sources.import(parse(site.source("新书源", id = "/new")))
        Listening.play(app, id, 2, 0)
        service = Robolectric.buildService(TtsService::class.java, shadowOf(app).nextStartedService).create()
        service!!.withIntent(Intent(app, TtsService::class.java).setAction(ListenService.PLAY).putExtra("book", id).putExtra("chapter", 2).putExtra("offset", 0).putExtra("limit", Int.MAX_VALUE)).startCommand(0, 1)
        settle { ShadowTextToSpeech.getLastTextToSpeechInstance() != null && Listening.active }
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        settle { Listening.playing && Listening.end > 0 }
        val at = Listening.chapter
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get(); settle()
        a.findViewById<View>(R.id.source).performClick()
        val d = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        settle { d.findViewById<TextView>(R.id.status).text.startsWith("上次找到") }
        d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        settle { d.findViewById<TextView>(R.id.status).text.startsWith("找到") }
        val l = d.findViewById<ListView>(R.id.choices)
        site.log.clear()
        shadowOf(l).performItemClick((0 until l.adapter.count).first { l.adapter.getView(it, null, l).findViewById<TextView>(R.id.name).text.toString() == "新书源" })
        settle { (books.open(id) as WebBook).sourceName == "新书源" }; settle()
        shadowOf(app).nextStartedService?.let { service!!.withIntent(it).startCommand(0, 2) }
        settle { Listening.playing && Listening.end > 0 }
        assertTrue("$at → ${Listening.chapter}", Listening.chapter >= at)
        val held = TtsService::class.java.getDeclaredField("book").apply { isAccessible = true }.get(service!!.get()) as WebBook
        assertEquals("听的是新书源", "新书源", held.sourceName)
    }

    @Test fun listensToWebBook() {
        site.chapters = 60
        val (_, id) = openBook()
        Listening.play(app, id, 0, 0)
        service = Robolectric.buildService(TtsService::class.java, shadowOf(app).nextStartedService).create()
        service!!.withIntent(Intent(app, TtsService::class.java).setAction(ListenService.PLAY).putExtra("book", id).putExtra("chapter", 0).putExtra("offset", 0).putExtra("limit", Int.MAX_VALUE)).startCommand(0, 1)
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
