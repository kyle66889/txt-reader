package app.tingshu.reader

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.*
import app.tingshu.reader.data.*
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
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AudioTest {
    init { for (c in listOf(BookStore::class.java, Prefs::class.java, SourceStore::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null) }
    private val app: Application = RuntimeEnvironment.getApplication()
    private val books = BookStore.get(app)
    private val sources = SourceStore.get(app)
    private val main = shadowOf(Looper.getMainLooper())
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val services = ArrayList<ServiceController<out ListenService>>()
    @Volatile private var down = false
    /** 网址里的签名，每次打开一集都不同 */
    private val signs = java.util.concurrent.atomic.AtomicInteger()
    private var length = 600_000
    /** 播放器准备好要多久；-1 表示一直没有响应 */
    @Volatile private var ready = 200
    /** 音频服务器要看来自哪里：null 谁都给，否则只给来源是它的 */
    @Volatile private var only: String? = null

    @Before fun setUp() {
        Browser.init(app)
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(length, ready) }
        thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.getOrNull()?.let { s -> thread(isDaemon = true) { runCatching { s.use { serve(it) } } } } }
    }
    @After fun tearDown() { Browser.engine = null; services.forEach { runCatching { it.destroy() } }; server.close(); ShadowTextToSpeech.reset() }

    private fun serve(s: java.net.Socket) {
        val i = s.getInputStream(); val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val c = i.read(); if (c < 0) return; head.append(c.toChar()) }
        val path = head.lines()[0].split(" ")[1]; log.add(path)
        if (down) return
        fun html(t: String) = Triple(200, "text/html; charset=utf-8", "<html><body>$t</body></html>".toByteArray())
        val (code, type, body) = when {
            path.startsWith("/s?") -> html("<div class='item'><a href='/book'>三体</a><i>主播甲</i><p>有声剧</p></div>")
            path == "/book" -> html("<ul>" + (1..30).joinToString("") { "<li><a href='/play/$it'>第${it}集</a></li>" } + "</ul>")
            path.startsWith("/play/") -> html("<audio id='a' src='/file/${path.substringAfterLast('/')}.mp3?sign=${signs.incrementAndGet()}'></audio>")
            path.startsWith("/file/") && only != null && head.lines().none { it.equals("Referer: $only", true) } -> Triple(403, "text/plain", ByteArray(0))
            path.startsWith("/file/") -> Triple(200, "audio/mpeg", ByteArray(5_000) { 1 })
            path == "/login.mp3" -> html("请先登录")
            else -> Triple(404, "text/plain", ByteArray(0))
        }
        s.getOutputStream().run { write("HTTP/1.1 $code X\r\nContent-Type: $type\r\nSet-Cookie: sid=abc; Path=/\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
    }

    private fun source(name: String, id: String = "", change: JSONObject.() -> Unit = {}) = JSONObject()
        .put("bookSourceUrl", base + id).put("bookSourceName", name).put("bookSourceType", 1).put("searchUrl", "/s?q={{key}}").put("header", "{\"Referer\":\"http://ref/\"}")
        .put("ruleSearch", JSONObject().put("bookList", ".item").put("name", "a@text").put("author", "i@text").put("bookUrl", "a@href").put("intro", "p@text"))
        .put("ruleToc", JSONObject().put("chapterList", "li").put("chapterName", "a@text").put("chapterUrl", "a@href"))
        .put("ruleContent", JSONObject().put("content", "#a@src")).apply(change)

    private fun parse(vararg j: JSONObject) = BookSource.parse(JSONArray(j.toList()).toString()) { "" }
    private fun settle(cond: () -> Boolean = { true }) { val end = System.currentTimeMillis() + 15_000; do { main.idleFor(20, TimeUnit.MILLISECONDS); Thread.sleep(10); main.idle() } while (!cond() && System.currentTimeMillis() < end); assertTrue("等不到", cond()) }
    private fun pass(s: Long) { repeat(s.toInt()) { main.idleFor(1, TimeUnit.SECONDS) } }
    private fun shot(a: Activity, name: String) {
        val dir = System.getProperty("shots").orEmpty().ifEmpty { return }
        val v = a.window.decorView; val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b))
        File(dir).mkdirs(); File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun startService(): ListenService {
        val i = shadowOf(app).nextStartedService ?: error("没有启动服务")
        @Suppress("UNCHECKED_CAST") val c = Class.forName(i.component!!.className) as Class<ListenService>
        val s = services.lastOrNull()?.takeIf { it.get().javaClass == c && ListenService.current === it.get() && Listening.active } ?: Robolectric.buildService(c, i).create().also { services.add(it) }
        s.withIntent(i).startCommand(0, 1)
        return s.get()
    }
    private fun ListenService.player() = AudioService::class.java.getDeclaredField("player").apply { isAccessible = true }.get(this) as MediaPlayer?
    private fun url(s: ListenService) = shadowOf(s.player()).sourceUri.toString()
    private fun add(vararg s: JSONObject): String { sources.import(parse(*s)); return SourceClient(parse(s[0])[0]).let { c -> c.search("三体")[0].let { r -> books.addWeb(r, c.info(r)).id } } }
    private fun playing(s: ListenService, chapter: Int) = s.player()?.isPlaying == true && Listening.chapter == chapter && !Listening.waiting

    @Test fun findsTheAudioAddress() {
        fun f(s: String) = Media.find(s, "http://h.com/a/b")
        assertEquals("http://h.com/x.mp3", f("/x.mp3")); assertEquals("https://x.com/a b.mp3".replace(" ", "%20"), f("https://x.com/a%20b.mp3"))
        assertEquals("https://x.com/1.m4a,{\"headers\":{\"Referer\":\"r\"}}", f("https://x.com/1.m4a,{\"headers\":{\"Referer\":\"r\"}}"))
        assertEquals("http://h.com/a/1.mp3?a=1&b=2", f("<div><audio controls src=\"1.mp3?a=1&amp;b=2\"></audio></div>"))
        assertEquals("https://x.com/1.m3u8?k=1", f("{\"code\":0,\"data\":{\"url\":\"https:\\/\\/x.com\\/1.m3u8?k=1\"}}"))
        assertNull(f("没有")); assertNull(f("")); assertTrue(Media.isList("http://x/1.m3u8?a=.mp3")); assertFalse(Media.isList("http://x/1.mp3"))
        // 规则取不出东西，但浏览器抓到了音频网址
        val s = source("抓", "/x") { getJSONObject("ruleContent").put("content", ".none@src").put("sourceRegex", ".*mp3.*") }
        Browser.engine = { _, _, _, _, _ -> Browser.Page("http://h.com/", "https://x.com/got.mp3") }
        try { assertEquals("https://x.com/got.mp3", SourceClient(parse(s)[0]).audio(emptyMap(), emptyMap(), WebChapter("一", "$base/play/1", false), null)) } finally { Browser.engine = null }
        assertEquals("不是小说、漫画或有声书", parse(source("x") { put("bookSourceType", 3) })[0].unsupported)
    }

    /** 一些整理站给出的是旧写法：规则是字符串，类型写成小说，正文规则用 $ 表示要开浏览器 */
    @Test fun acceptsOldFormatSources() {
        fun old(content: String, group: String = "") = source("旧", "/old") { put("bookSourceType", 0).put("bookSourceGroup", group); for (k in listOf("ruleSearch", "ruleToc")) put(k, getJSONObject(k).toString()); put("ruleContent", JSONObject().put("content", content).toString()) }
        for (c in listOf("\$id.jp_audio_0@src", "tag.source@src", "\$\$.mp3")) assertEquals(c, Kind.AUDIO, parse(old(c))[0].kind)
        assertEquals(Kind.AUDIO, parse(old("\$.data", "有声"))[0].kind); assertEquals(Kind.NOVEL, parse(old("id.content@html"))[0].kind); assertEquals(Kind.NOVEL, parse(old("\$.data"))[0].kind)
        assertEquals("\$.data", parse(old("\$.data"))[0].content["content"]); assertEquals("\$[0].a", parse(old("\$[0].a"))[0].content["content"])
        val ch = WebChapter("一", "$base/play/1", false); val asked = ArrayList<List<Any?>>()
        try {
            Browser.engine = { r, _, js, media, _ -> asked.add(listOf(r.url, js, media?.pattern)); Browser.Page(r.url, if (media != null) "http://h.com/got.mp3?k=1" else "http://h.com/a.mp3") }
            assertEquals("http://h.com/a.mp3", SourceClient(parse(old("\$id.jp_audio_0@src"))[0]).audio(emptyMap(), emptyMap(), ch, null))
            assertEquals("http://h.com/got.mp3?k=1", SourceClient(parse(old("\$\$.mp3@operate:play()"))[0]).audio(emptyMap(), emptyMap(), ch, null))
        } finally { Browser.engine = null }
        assertEquals(listOf("$base/play/1", Browser.LISTEN, null), asked[0]); assertEquals("play()", asked[1][1]); assertTrue(Regex(asked[1][2] as String).let { it.containsMatchIn("http://a/1.mp3?x") && !it.containsMatchIn("http://a/1xmp3") })
        // 以前当成小说收下的，再导入一次就挪到有声书
        sources.import(parse(old("\$.data"))); assertEquals(Kind.NOVEL, sources.list().single().kind)
        sources.import(parse(old("\$.data", "有声"))); assertEquals(Kind.AUDIO, sources.list().single().kind)
    }

    /** 恋听这类网站：搜索结果整条就是链接，分集只有数字，音频网址由网页脚本过一会儿才填进播放器 */
    @Test fun waitsForThePlayerWhenThePageHasNoLink() {
        val s = parse(JSONObject().put("bookSourceUrl", "http://h.com").put("bookSourceName", "恋?").put("bookSourceGroup", "有声").put("bookSourceType", 0).put("searchUrl", "http://h.com/search/{{key}}")
            .put("ruleSearch", "{\"bookList\":\"tag.a\",\"bookUrl\":\"tag.a@href\",\"name\":\"tag.h3@text\",\"kind\":\"tag.p.1@text\",\"lastChapter\":\"tag.p.2@text\"}")
            .put("ruleToc", "{\"chapterList\":\"class.plist@tag.a\",\"chapterName\":\"text\",\"chapterUrl\":\"href\"}").put("ruleContent", "{\"content\":\"tag.source@src\"}"))[0]
        assertEquals("恋", s.name); val asked = ArrayList<String>(); var got = "http://a.com/1.mp3?k=1"; var json = false
        val c = SourceClient(s) { r, _, _ -> Response(r.url, 200, emptyMap(), when {
            "/search/" in r.url -> "<a href='/book/1'><h3>书</h3><p>作者：甲</p><p>播音：乙</p><p>状态：完结</p></a>"
            r.url.endsWith("/book/1") -> "<div class=plist><a href='/book/1-1'>1</a><a href='/book/1-2'>2 大结局</a></div>"
            else -> if (json) "{}" else "<html><audio id=player></audio></html>" }) }
        val b = c.search("书")[0]; assertEquals("http://h.com/book/1", b.bookUrl); assertEquals("状态：完结", Tidy.newest(b.latest)); assertEquals("最新：第9集", Tidy.newest("第9集"))
        val i = c.info(b); assertEquals(listOf("第1集", "2 大结局"), i.chapters.map { it.title })
        fun audio(ch: WebChapter = i.chapters[0]) = runCatching { c.audio(emptyMap(), i.vars, ch, null) }
        try {
            Browser.engine = { r, _, js, _, _ -> assertEquals(Browser.LISTEN, js); asked.add(r.url); Browser.Page(r.url, got) }
            val link = audio().getOrThrow(); assertEquals(listOf("http://h.com/book/1-1"), asked)
            c.stream(link).let { (u, h) -> assertEquals("http://a.com/1.mp3?k=1", u); assertEquals("http://h.com/", h["Referer"]) }
            got = ""; assertEquals("这一集没有取到音频", audio().exceptionOrNull()?.message)
            asked.clear(); assertEquals("这是付费内容，请到原网站听", audio(WebChapter("三", "http://h.com/book/1-3", true)).exceptionOrNull()?.message)
            json = true; audio(); assertEquals("付费的、不是网页的都不用开浏览器", emptyList<String>(), asked)
        } finally { Browser.engine = null }
        assertEquals("本章节收费，请登录后购买收听！", Browser.notice("首页\n登录\n本章节收费，请登录后购买收听！\n")); assertEquals(null, Browser.notice("首页\n您好，请登录\n付费专区\n版权所有 听书网\n推荐使用chrome浏览器")); assertEquals("您访问过快！请1小时后用推荐浏览器收听！", Browser.notice("您访问过快！请1小时后用推荐浏览器收听！"))
    }

    /** 正文规则留空：目录里的网址就是音频，不把整个音频当网页下载 */
    // ---- “我的听书”的程序包 ----

    /** 程序包里的类就在测试代码里；这里照手机上的样子，用单独的加载器，只能看到 Gate 放行的 */
    private fun pack(): List<BookSource> {
        System.setProperty("plugin.base", base)
        Plugins.open = { _, gate -> object : ClassLoader(gate) {
            // 电脑上的 lambda 要用它，手机的程序格式里没有
            override fun loadClass(n: String, r: Boolean): Class<*> = if (n.startsWith("java.lang.invoke.")) Class.forName(n) else super.loadClass(n, r)
            override fun findClass(n: String): Class<*> = AudioTest::class.java.classLoader!!.getResourceAsStream(n.replace('.', '/') + ".class")?.takeIf { n.startsWith("com.github.eprendre.sources_by_test.") }?.readBytes()?.let { defineClass(n, it, 0, it.size) } ?: throw ClassNotFoundException(n)
        } }
        return Plugins.install(Plugins.offer("""{"version":1,"entry_package":"sources_by_test","download_url":"$base/p.jar"}""")!!) { "PK\u0003\u0004 假的".toByteArray() }
    }
    private fun why(f: () -> Any?) = runCatching(f).exceptionOrNull()?.message

    @Test fun programPackWorksLikeSources() {
        val all = pack()
        assertEquals(listOf("好站", "另一站", "越界站", "坏站"), all.map { it.name }); assertTrue(all.all { it.kind == Kind.AUDIO && it.unsupported == null && it.base == base })
        assertEquals(4, sources.import(all).added); assertEquals("再导入算重复", 4, sources.import(pack()).duplicates)
        assertEquals(4, sources.searchable(Kind.AUDIO).size); assertEquals(0, sources.searchable(Kind.NOVEL).size)
        for ((i, s) in all.take(2).withIndex()) {
            val c = SourceClient(sources.get(s.key)!!); val r = c.search("三体").single()
            assertEquals(listOf("三体", "刘慈欣", "演播：主播甲", "有声剧", "完结"), listOf(r.name, r.author, r.kind, r.intro, r.latest))
            val info = c.info(r); assertEquals(30, info.chapters.size); assertEquals("第1集", info.chapters[0].title); assertEquals("收费的标出来", listOf(29), info.chapters.indices.filter { info.chapters[it].vip })
            val u = c.audio(emptyMap(), emptyMap(), info.chapters[1], null)
            assertTrue(u, u.startsWith("$base/file/2.mp3?sign=")); assertEquals(if (i == 0) "$base/" else null, c.stream(u).second["Referer"])
        }
        // 加进书架，重新打开后照样能下载
        val (r, info) = SourceClient(all[0]).let { c -> c.search("三体").single().let { it to c.info(it) } }
        val id = books.addWeb(r, info).id
        val b = books.open(id) as WebBook; b.keep(0) { false }; assertTrue(0 in b.kept())
    }

    @Test fun programPackIsKeptInItsPlace() {
        val (_, _, nosy, broken) = pack()
        assertEquals("程序包用到了这里没有的功能（File）", why { SourceClient(nosy).search("x") }); assertEquals("程序包用到了这里没有的功能（ActivityThread）", why { SourceClient(nosy).info("$base/book", "", "", "", emptyMap()) })
        assertEquals("程序包出错：网页改版了", why { SourceClient(broken).search("x") })
        Browser.engine = { q, _, _, _, _ -> Browser.Page(q.url, "") }
        assertEquals("这一集没有取到音频。程序包没有给出网址；网页：里面没有播放器的网址", why { SourceClient(broken).audio(emptyMap(), emptyMap(), WebChapter("1", "$base/play/7", false), null) })
        // 它算不出音频时，换成用浏览器打开网页
        Browser.engine = { q, _, js, _, _ -> assertEquals(Browser.LISTEN, js); Browser.Page(q.url, "$base/file/7.mp3") }
        try { assertTrue(SourceClient(broken).audio(emptyMap(), emptyMap(), WebChapter("1", "$base/play/7", false), null).startsWith("$base/file/7.mp3")) } finally { Browser.engine = null }
        assertEquals("这是付费内容，请到原网站听", why { SourceClient(broken).audio(emptyMap(), emptyMap(), WebChapter("1", "$base/play/7", true), null) })
        // 内容变了就不运行
        val f = File(app.filesDir, "plugins").listFiles()!!.single(); f.setWritable(true); f.appendText("改")
        Plugins.init(app); Plugins::class.java.getDeclaredField("loaded").apply { isAccessible = true }.let { (it.get(Plugins) as MutableMap<*, *>).clear() }
        assertEquals("程序包被改动过，没有运行，请重新导入", why { SourceClient(broken).search("x") })
        val o = Plugins.offer("""{"entry_package":"a","download_url":"https://x/y.jar"}""")!!
        assertEquals("下载到的不是程序包", why { Plugins.install(o) { "<html>".toByteArray() } }); assertEquals("程序包用到了这里没有的功能（SourceEntry）", why { Plugins.install(o) { "PK00其它".toByteArray() } })
        assertEquals("装不上的不留下", 1, File(app.filesDir, "plugins").listFiles()!!.size)
        assertNull(Plugins.offer("[]")); assertEquals("程序包的说明写错了", why { Plugins.offer("""{"entry_package":"../a","download_url":"https://x/y.jar"}""") })
    }

    @Test fun chapterLinkCanBeTheAudioItself() {
        for (rule in listOf("", "@js:baseUrl")) {
            val s = parse(source("直接") { put("ruleContent", JSONObject().put("content", rule)) })[0]; assertNull(s.unsupported); log.clear()
            fun audio(u: String) = runCatching { SourceClient(s).audio(emptyMap(), emptyMap(), WebChapter("一", u, false), null) }
            assertEquals("$base/file/a.mp3?k=1", audio("$base/file/a.mp3?k=1").getOrThrow()); assertEquals("看网址就知道", 0, log.size)
            assertEquals("$base/file/12", audio("$base/file/12").getOrThrow()); assertEquals(1, log.size)
            try { Browser.engine = { r, _, _, _, _ -> Browser.Page(r.url, "http://h.com/x.mp3") }; assertEquals("http://h.com/x.mp3", audio("$base/play/3").getOrThrow()) } finally { Browser.engine = null }
            assertEquals("这是付费内容，请到原网站听", runCatching { SourceClient(s).audio(emptyMap(), emptyMap(), WebChapter("一", "$base/play/3", true), null) }.exceptionOrNull()?.message)
        }
        assertEquals("缺少目录或正文规则", parse(source("小说") { put("bookSourceType", 0).put("ruleContent", JSONObject()) })[0].unsupported)
    }

    @Test fun playsOneEpisodeAfterAnother() {
        val id = add(source("甲")); assertEquals(Kind.AUDIO, books.list()[0].kind)
        val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id, true)).setup().get()
        val s = startService(); settle { playing(s, 0) }
        val data = url(s)
        assertTrue(data, "/file/1.mp3?sign=1" in data)
        pass(40); settle { log.any { it.startsWith("/file/2.mp3") } } // 提前下载下一集
        assertEquals(40_000, books.progress(id)!!.offset, 11_000); assertEquals("第 1 / 30 集", a.findViewById<TextView>(R.id.chapter_count).text); assertEquals("10:00", a.findViewById<TextView>(R.id.length).text)
        shot(a, "40-audio")
        a.findViewById<View>(R.id.forward).performClick(); pass(1); assertEquals(71_000, Listening.position, 3_000)
        a.findViewById<View>(R.id.rewind).performClick(); pass(1); assertEquals(57_000, Listening.position, 3_000)
        // 暂停后再播，还在原处
        a.findViewById<View>(R.id.play).performClick(); assertFalse(Listening.playing); val at = Listening.position; pass(20); assertEquals(at, Listening.position)
        a.findViewById<View>(R.id.play).performClick(); pass(2); assertTrue(Listening.position in at..at + 4_000)
        // 放完一集接下一集；下一集已经下载好，不再联网
        Listening.seek(598_000); pass(4); settle { playing(s, 1) }
        assertTrue(url(s).startsWith("file:")); assertEquals(1, log.count { it.startsWith("/file/2.mp3") })
        assertEquals("第2集", a.findViewById<TextView>(R.id.chapter_title).text.toString())
        Listening.next(); settle { playing(s, 2) }; Listening.previous(); settle { playing(s, 1) }
        // 最后一集放完就退出，进度是 100%
        Listening.playAudio(app, id, 29, 0); startService(); settle { playing(s, 29) }; Listening.seek(598_000); pass(4); settle { !Listening.active }
        assertEquals(1f, books.progress(id)!!.percent, 0.001f)
    }
    private fun assertEquals(want: Int, got: Int, near: Int) = assertTrue("$got 应该接近 $want", kotlin.math.abs(want - got) <= near)
    private fun assertEquals(want: Int, got: Int) = Assert.assertEquals(want.toLong(), got.toLong())

    @Test fun reconnectsWhereItStopped() {
        val id = add(source("甲")); val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id)).setup().get()
        assertEquals(null, shadowOf(app).peekNextStartedService())
        a.findViewById<View>(R.id.play).performClick(); val s = startService(); settle { playing(s, 0) }; pass(50)
        // 网址失效：重新取一个，从原来的位置接着放
        val first = s.player(); val old = url(s); shadowOf(first).invokeErrorListener(1, -1004); settle { s.player() !== first && playing(s, 0) }
        assertTrue("/file/1.mp3?sign=" in url(s)); assertNotEquals(old, url(s)); pass(2); assertEquals(52_000, Listening.position, 4_000)
        // 断网时有的手机会说放完了：不能跳到下一集
        val second = s.player(); shadowOf(second).invokeCompletionListener(); settle { s.player() !== second && playing(s, 0) }; assertEquals(52_000, Listening.position, 5_000)
        // 又停在同一处，说明文件真的只有这么长
        shadowOf(s.player()).invokeCompletionListener(); settle { playing(s, 1) }
        // 卡住不动也算断了
        pass(5); val third = s.player(); shadowOf(third).doStop(); pass(40); settle { s.player() !== third && playing(s, 1) }
        // 一直连不上：试几次，告诉用户，进度还在；网好了再按播放就行
        Listening.seek(100_000); pass(2); down = true; ShadowAlertDialog.reset(); File(app.cacheDir, "comic").deleteRecursively()
        shadowOf(s.player()).invokeErrorListener(1, -1004)
        var n = 0; while (Listening.playing && n++ < 80) { pass(1); Thread.sleep(30) }
        assertFalse(Listening.playing); assertTrue(Listening.active); val d = ShadowAlertDialog.getLatestAlertDialog(); assertTrue(shadowOf(d).message.toString().contains("进度已保存"))
        assertEquals(101_000, books.progress(id)!!.offset, 4_000); assertEquals(1, books.progress(id)!!.chapter)
        down = false; d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle { playing(s, 1) }; pass(1); assertEquals(102_000, Listening.position, 5_000)
    }

    private fun message() = shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString()
    private fun ListenService.fails() { val p = player(); shadowOf(p).invokeErrorListener(1, -2147483648); settle { player() !== p && player() != null || !Listening.playing } }

    @Test fun triesOtherWaysWhenTheSoundDoesNotStart() {
        val id = add(source("甲")); val b = books.open(id) as WebBook
        // 服务器只给从自己网站来的：带上再试
        only = "$base/"; assertEquals("http://ref/", b.track(0).headers["Referer"]); assertEquals("$base/", b.track(0, 1).headers["Referer"])
        b.download(4, true) { false }; assertTrue("下载也一样", b.kept(4))
        val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id, true)).setup().get(); val s = startService()
        assertEquals("主播甲 · 来源：甲", a.findViewById<TextView>(R.id.author).text.toString())
        // 播放器怎么都不行：整集下载下来放
        ready = -1; settle { s.player() != null }; assertEquals("正在连接音频服务器…", a.findViewById<TextView>(R.id.chapter_count).text); assertTrue(url(s).startsWith("http")); s.fails(); assertTrue(url(s).startsWith("http"))
        ready = 200; val p = s.player(); shadowOf(p).invokeErrorListener(1, -1); settle { playing(s, 0) }; assertTrue(url(s), url(s).startsWith("file:"))
        // 怎么都不给：说明原因，不再让人干等
        only = "nobody"; ready = -1; Listening.playAudio(app, id, 2, 0); startService(); settle { Listening.chapter == 2 && s.player() != null }
        ShadowAlertDialog.reset(); shadowOf(s.player()).invokeErrorListener(1, -1); settle { !Listening.playing }
        assertTrue(message(), message().startsWith("音频服务器（127.0.0.1）不肯给这一集：网站返回错误 403。\n\n书源：甲"))
    }

    @Test fun givesUpOnASilentServer() {
        val id = add(source("甲")); ready = -1; val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id, true)).setup().get(); val s = startService()
        settle { s.player() != null }; val first = s.player(); ShadowAlertDialog.reset(); pass(20); assertSame(first, s.player())
        pass(7); settle { s.player() != null && s.player() !== first }
        var n = 0; while (Listening.playing && n++ < 70) { pass(1); Thread.sleep(30) }
        assertFalse(Listening.playing); assertTrue(n.toString(), n < 70); assertTrue(message(), "进度已保存" in message()); assertEquals("第 1 / 30 集", a.findViewById<TextView>(R.id.chapter_count).text)
        // 一直卡在取网址时换一集，不用等它
        ready = 200; Listening.playAudio(app, id, 1, 0); startService(); settle { playing(s, 1) }
    }

    @Test @Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h780dp-xxhdpi", fontScale = 1.3f) fun playerPageFitsLargeText() {
        val id = add(source("甲")); val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id)).setup().get()
        repeat(6) { main.idle(); a.window.decorView.run { measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)); layout(0, 0, width, height) } }; main.idle()
        val scroll = a.findViewById<View>(R.id.scroll); val body = a.findViewById<View>(R.id.body); shot(a, "43-audio-large")
        assertTrue("${body.height} ${scroll.height}", body.height <= scroll.height); assertTrue(a.findViewById<View>(R.id.chapter_count).bottom <= scroll.height)
    }

    @Test fun sharesTheSpeakerWithReadingAndCalls() {
        val id = add(source("甲")); val f = File(app.cacheDir, "小说.txt").also { it.writeText("第1章 甲\n" + "正文一句。".repeat(50)) }
        val novel = books.import(app.contentResolver, Uri.fromFile(f)).id
        Listening.play(app, novel, 0, 0); val t = startService(); settle { Listening.end > 0 }; Listening.setTimer(30)
        Listening.playAudio(app, id, 0, 0); val s = startService(); settle { playing(s, 0) }
        services[0].destroy(); main.idle(); assertTrue("朗读晚一点退出，不能影响有声书", Listening.active && Listening.playing && Listening.bookId == id && Listening.audio); assertEquals(0, Listening.timerMinutes); assertNotSame(t, s)
        // 来电暂停，挂断接着放；通知声不停
        val audio = app.getSystemService(AudioManager::class.java); val fake = shadowOf(audio)
        fun focus(c: Int) { fake.lastAudioFocusRequest.listener.onAudioFocusChange(c); main.idle() }
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); pass(3); assertTrue(s.player()!!.isPlaying)
        audio.mode = AudioManager.MODE_IN_CALL; focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertFalse(s.player()!!.isPlaying); assertFalse(Listening.playing)
        audio.mode = AudioManager.MODE_NORMAL; focus(AudioManager.AUDIOFOCUS_GAIN); assertTrue(s.player()!!.isPlaying)
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); main.idle(); assertFalse("拔耳机", Listening.playing); Listening.toggle(); main.idle(); assertTrue(Listening.playing)
        // 播放条打开的是有声书；定时到点退出
        val shelf = Robolectric.buildActivity(ShelfActivity::class.java).setup().get(); main.idle(); shelf.findViewById<View>(R.id.player_open).performClick()
        assertEquals(AudioActivity::class.java.name, shadowOf(shelf).nextStartedActivity.component!!.className)
        Listening.setTimer(15); pass(14 * 60); if (Listening.chapter > 0) settle { Listening.playing }; assertTrue(Listening.active); pass(70); assertFalse(Listening.active)
        // 反过来，开始朗读时有声书退出
        Listening.playAudio(app, id, 0, 0); startService(); settle { Listening.playing }; Listening.play(app, novel, 0, 0); startService(); settle { Listening.end > 0 }
        assertFalse(Listening.audio); assertEquals(novel, Listening.bookId)
    }

    @Test fun pausedBeforeItIsReadyStaysPaused() {
        val id = add(source("甲")); Listening.playAudio(app, id, 3, 90_000); val s = startService(); Listening.toggle()
        settle(); pass(3); settle(); assertFalse(Listening.playing); assertNull(s.player()?.takeIf { it.isPlaying }); assertEquals(3, Listening.chapter)
        Listening.toggle(); settle { playing(s, 3) }; pass(1); assertEquals(91_000, Listening.position, 3_000)
        Listening.toggle(); Listening.next(); settle(); assertFalse(Listening.playing); assertEquals(4, Listening.chapter); Listening.toggle(); settle { playing(s, 4) }; assertEquals(1_000, Listening.position, 2_000)
    }

    @Test fun cachesForOffline() {
        val id = add(source("甲")); val b = books.open(id) as WebBook
        b.download(0, true) { false }; val t = b.track(0); assertFalse(t.remote); assertEquals("file", t.uri.scheme); WebBook.trim(app, 0); assertEquals(5_000, File(b.track(0).uri.path!!).length().toInt())
        val r = b.track(1); assertTrue(r.remote); assertEquals("http://ref/", r.headers["Referer"]); assertEquals("sid=abc", r.headers["Cookie"]); assertTrue(r.headers["User-Agent"]!!.startsWith("Mozilla"))
        assertTrue(runCatching { b.download(2, true) { true } }.isFailure); assertTrue(b.track(2).remote)
        fun bad(c: String) = runCatching { SourceClient(parse(source("x"))[0]).download(c, File(app.cacheDir, "t")) { false } }.exceptionOrNull()!!.message
        assertEquals("下载到的不是音频", bad("$base/login.mp3")); assertEquals("这一集是分段播放的，不能下载", bad("$base/file/a.m3u8"))
        // 书架上长按，下载到本地
        Prefs.get(app).shelf = Kind.AUDIO.ordinal
        val a = Robolectric.buildActivity(ShelfActivity::class.java).setup().get(); main.idle(); val g = a.findViewById<GridView>(R.id.grid); assertEquals(1, g.adapter.count); shot(a, "41-shelf-audio")
        g.onItemLongClickListener!!.onItemLongClick(g, g.getChildAt(0), 0, 0); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(4)
        fun items() = shadowOf(ShadowAlertDialog.getLatestAlertDialog()).items.map { it.toString() }
        assertEquals(listOf("这一集（已下载）", "从这一集起的 20 集", "全部 30 集（已下载 1 集）", "删除已下载的（不到 1 MB）"), items())
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1); assertNull("用流量时先问", Downloads.of(id)); ShadowAlertDialog.getLatestAlertDialog().let { assertEquals("现在用的是手机流量", shadowOf(it).title); it.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle() }; assertEquals(DownloadService::class.java.name, generateSequence { shadowOf(app).nextStartedService }.last().component!!.className)
        assertEquals((1..19).toList(), Downloads.of(id)!!.chapters)
        DownloadService.PAUSE = longArrayOf(0, 0, 3_000) /* 先停在第一集后面，看进行中的通知 */; val sv = Robolectric.buildService(DownloadService::class.java).create().startCommand(0, 1); val nm = app.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(shadowOf(nm).allNotifications.map { it.extras.get("android.title") }.toString() + Downloads.all.size, shadowOf(nm).allNotifications.any { it.extras.getString("android.title") == "正在下载《三体》" })
        DownloadService.PAUSE = longArrayOf(0, 0, 0); settle { Downloads.of(id) == null }; assertEquals("已下载 19 集", org.robolectric.shadows.ShadowToast.getTextOfLatestToast()); assertTrue(shadowOf(sv.get()).isStoppedBySelf)
        assertTrue(shadowOf(nm).allNotifications.any { it.extras.getString("android.text") == "已下载 19 集" }); sv.destroy(); assertEquals((0..19).toSet(), (books.open(id) as WebBook).kept())
        // 播放页：目录里标出来；网站不通时连续失败五次就停，写明原因；停止后下好的还在
        val p = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id)).setup().get(); main.idle(); assertEquals("已下载", p.findViewById<TextView>(R.id.btn_download_text).text.toString())
        p.findViewById<View>(R.id.btn_toc).performClick(); ShadowAlertDialog.getLatestAlertDialog().listView.adapter.let { assertEquals("第1集  已下载", (it.getView(0, null, FrameLayout(p)) as TextView).text.toString()); assertEquals("第21集", (it.getView(20, null, FrameLayout(p)) as TextView).text.toString()) }
        down = true; p.findViewById<View>(R.id.btn_download).performClick(); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(2); ShadowAlertDialog.getLatestAlertDialog().let { assertEquals("现在用的是手机流量", shadowOf(it).title); it.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle() }; assertEquals("0/10", p.findViewById<TextView>(R.id.btn_download_text).text.toString()); shot(p, "43-audio-download")
        val s2 = Robolectric.buildService(DownloadService::class.java).create().startCommand(0, 1); settle { Downloads.of(id) == null }
        assertEquals("没有下载：网络不通或网站没有响应", org.robolectric.shadows.ShadowToast.getTextOfLatestToast()); s2.destroy()
        Downloads.start(app, books.list()[0], listOf(25, 26)); Downloads.stop(id); assertNull(Downloads.of(id)); val s3 = Robolectric.buildService(DownloadService::class.java).create().startCommand(0, 1); settle { Downloads.all.isEmpty() }; s3.destroy()
        // 2.3 以前存在书的文件夹里的，打开时挪到不备份的地方
        val store = WebBook.store(app, id); val old = File(app.filesDir, "books/$id/audio"); assertFalse(old.exists()); assertTrue(File(store, "audio").renameTo(old)); assertEquals(20, (books.open(id) as WebBook).kept().size); assertFalse(old.exists())
         assertFalse((books.open(id) as WebBook).track(19).remote)
        (books.open(id) as WebBook).let { it.dropKept(); assertEquals(0, it.kept().size); assertTrue(it.keptSize() == 0L) }
        books.delete(id); assertFalse(File(app.filesDir, "books/$id").exists()); assertFalse(store.exists())
    }

    @Test fun switchesAudioSource() {
        Browser.engine = { q, _, _, _, _ -> Browser.Page(q.url, "") }
        val id = add(source("甲"), source("乙", "/b"), source("没有声音", "/c") { getJSONObject("ruleContent").put("content", ".none@src") }); books.saveProgress(id, 6, 50_000, 0.2f)
        val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id)).setup().get()
        a.findViewById<View>(R.id.source).performClick(); val d = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        val l = d.findViewById<ListView>(R.id.choices); settle { d.findViewById<TextView>(R.id.status).text.startsWith("找到 2") }
        fun pick(n: String) = shadowOf(l).performItemClick((0 until l.adapter.count).first { l.adapter.getView(it, null, l).findViewById<TextView>(R.id.name).text.toString() == n })
        // 找到以后自动试这一集，标出哪个能听
        fun mark(n: String) = (0 until l.adapter.count).map { l.adapter.getView(it, null, l) }.first { it.findViewById<TextView>(R.id.name).text.toString() == n }.findViewById<TextView>(R.id.latest).text.toString()
        settle { d.findViewById<TextView>(R.id.status).text.toString() == "找到 2 个，1 个能听，点一个换过去" }; assertTrue(mark("乙"), mark("乙").startsWith("能听")); assertTrue(mark("没有声音"), mark("没有声音").startsWith("听不了：这一集没有取到音频"))
        pick("没有声音"); settle { ShadowAlertDialog.getLatestAlertDialog() !== d }; assertEquals("甲", (books.open(id) as WebBook).sourceName)
        (ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle()
        pick("乙"); settle { (books.open(id) as WebBook).sourceName == "乙" }; assertEquals(6, books.progress(id)!!.chapter); assertEquals("第 7 / 30 集", a.findViewById<TextView>(R.id.chapter_count).text); assertEquals("00:00", a.findViewById<TextView>(R.id.position).text)
    }

    @Test fun keepsThePlaceWhenLeavingAndSwitching() {
        val id = add(source("甲"), source("乙", "/b")); Listening.playAudio(app, id, 2, 30_000); val s = startService(); settle { playing(s, 2) }
        main.idleFor(4_500, TimeUnit.MILLISECONDS); Listening.stop(); assertEquals(34_500, books.progress(id)!!.offset, 900) // 退出时精确记到这一刻
        // 跳到别的集时马上按下一集，是从新的那集算
        Listening.playAudio(app, id, 9, 0); val s2 = startService(); Listening.next(); settle { s2.player()?.isPlaying == true }; val c = Listening.chapter; assertTrue("$c", c == 9 || c == 10)
        // 边播边换源：新书源从这一集开头放，不会被旧的进度盖掉
        pass(5); val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, id)).setup().get(); shadowOf(app).clearStartedServices()
        a.findViewById<View>(R.id.source).performClick(); val d = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        val l = d.findViewById<ListView>(R.id.choices); settle { d.findViewById<TextView>(R.id.status).text.startsWith("找到 1") }
        shadowOf(l).performItemClick((0 until l.adapter.count).first { l.adapter.getView(it, null, l).findViewById<TextView>(R.id.name).text.toString() == "乙" })
        settle { shadowOf(app).peekNextStartedService() != null }; assertEquals(c, books.progress(id)!!.chapter); assertEquals(0, books.progress(id)!!.offset)
        val s3 = startService(); settle { playing(s3, c) }; assertNotSame(s2, s3); assertEquals("乙", (books.open(id) as WebBook).sourceName)
    }

    // ---- 手机里的音频 ----

    @Test fun groupsFoldersIntoBooks() {
        fun g(vararg p: String) = AudioFolder.group(p.map { AudioFolder.Item(it, Uri.parse("content://x/$it")) }, "书").map { (n, l) -> n to l.map { it.path } }
        assertEquals(listOf("书" to listOf("第1集.mp3", "第2集.mp3", "第10集.mp3")), g("第10集.mp3", "第2集.mp3", "第1集.mp3"))
        assertEquals("分碟的还是一本", listOf("书" to listOf("CD1/01.mp3", "CD2/01.mp3", "CD10/01.mp3")), g("CD10/01.mp3", "CD2/01.mp3", "CD1/01.mp3"))
        assertEquals(listOf("三体", "斗破"), g("斗破/1.mp3", "三体/1.mp3", "三体/2.mp3").map { it.first }); assertEquals(emptyList<Any>(), g())
        assertTrue(AudioFolder.isAudio("a.MP3") && AudioFolder.isAudio("b.m4b") && !AudioFolder.isAudio("c.txt") && !AudioFolder.isAudio("mp3"))
        assertTrue(AudioFolder.compare("a007", "a7b") < 0 && AudioFolder.compare("a", "a") == 0 && AudioFolder.compare("99999999999999999999", "100000000000000000000") < 0)
    }

    @Test fun playsAFolderOnThePhone() {
        val items = (1..3).map { AudioFolder.Item("第${it}回.mp3", Uri.parse("content://media/$it")) }
        val m = books.addAudio(AudioFolder.Found("tree\nx", "评书", items)); books.saveProgress(m.id, 1, 5_000, 0.3f); books.rename(m.id, "我的评书")
        assertEquals(1, books.list().size); books.addAudio(AudioFolder.Found("tree\nx", "评书", items + AudioFolder.Item("第4回.mp3", Uri.parse("content://media/4"))))
        assertEquals("再选一次是更新，不会多一本", listOf("我的评书" to 4), books.list().map { it.title to it.chapters }); assertEquals(1, books.progress(m.id)!!.chapter)
        val a = Robolectric.buildActivity(AudioActivity::class.java, AudioActivity.intent(app, m.id)).setup().get()
        assertEquals("第2回", a.findViewById<TextView>(R.id.chapter_title).text.toString()); assertEquals(View.INVISIBLE, a.findViewById<View>(R.id.source).visibility)
        a.findViewById<View>(R.id.play).performClick(); val s = startService(); settle { playing(s, 1) }; pass(1); assertEquals(6_000, Listening.position, 2_500)
        // 文件被删了：说明原因，不反复重试
        shadowOf(s.player()).invokeErrorListener(1, 0); settle { !Listening.playing }; assertTrue(shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString().contains("打不开"))
        a.findViewById<View>(R.id.btn_toc).performClick(); val l = (ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog).listView; assertEquals(4, l.adapter.count)
        shadowOf(l).performItemClick(3); startService(); settle { playing(s, 3) }; Prefs.get(app).audioSpeed = 1.5f; Listening.speedChanged(); assertEquals("1.5 倍", a.findViewById<TextView>(R.id.btn_speed_text).text.toString().let { a.onListeningChanged(); a.findViewById<TextView>(R.id.btn_speed_text).text.toString() })
    }

    @Test fun clockText() { assertEquals("00:05", AudioActivity.clock(5_900)); assertEquals("59:59", AudioActivity.clock(3_599_000)); assertEquals("1:00:00", AudioActivity.clock(3_600_000)) }
}
