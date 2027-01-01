package app.tingshu.reader

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.core.*
import app.tingshu.reader.data.*
import app.tingshu.reader.library.Library
import app.tingshu.reader.tts.*
import app.tingshu.reader.ui.*
import app.tingshu.reader.voice.EnglishText
import app.tingshu.reader.voice.OfflineVoices
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread
import java.util.Locale

/** 古登堡计划：书目搜索、整理正文、下载上架，以及英文书只用英文声音 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = BookStore.get(app)
    private val main get() = shadowOf(Looper.getMainLooper())
    private var service: ServiceController<TtsService>? = null
    private var server: ServerSocket? = null

    @Before fun setUp() {
        for (c in listOf(BookStore::class.java, Prefs::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    @After fun tearDown() { service?.destroy(); server?.close(); Library.site = "https://www.gutenberg.org"; ShadowTextToSpeech.reset(); OfflineVoices.get(app).run { all.forEach { delete(it.id) } } }

    private fun settle(cond: () -> Boolean = { true }) {
        val end = System.currentTimeMillis() + 30_000
        do { main.idle(); Thread.sleep(20); main.idle() } while (!cond() && System.currentTimeMillis() < end)
    }

    private fun wrap(title: String, body: String) = "\uFEFFThe Project Gutenberg eBook of $title\n\nlicense text\n\n*** START OF THE PROJECT GUTENBERG EBOOK $title ***\n\n\nProduced by Somebody\n\n\n$body\n\n*** END OF THE PROJECT GUTENBERG EBOOK $title ***\n\nFULL LICENSE"

    private val chinese = wrap("紅樓夢", (1..4).joinToString("\n\n") { n ->
        "第${"一二三四"[n - 1]}回　甄士隱夢幻識通靈\n----------------------\n" + (1..12).joinToString("\n") {
            "　　卻說封肅因聽見公差傳喚，忙出來陪笑啟問，那些人只嚷快請出甄\n爺來，封肅忙陪笑道小人姓封並不姓甄，只有當日小婿姓甄，今已出家\n一二年了，不知可是問他，不敢多言。"
        }
    })

    private val english = wrap("The Blue Door", "THE BLUE DOOR\n\nContents\n\n  I. The Lamp\n  II. The Key\n  III. The Road\n\n\n" + listOf("I.\nTHE LAMP", "II.\nTHE KEY", "III.\nTHE ROAD").joinToString("\n\n\n") { h ->
        "$h\n\n" + (1..10).joinToString("\n\n") { "Mr. Hale had _always_ been fond of the little house by the river, and\nhe went there whenever the weather was fine enough for a long walk in\nthe evening. He never told his sister where he had been." }
    })

    // ---- 整理正文 ----

    @Test fun chineseIsUnwrappedAndSplit() {
        val (t, c) = Gutenberg.prepare(chinese)
        assertEquals(4, c.size); assertTrue(c[0].title.startsWith("第一回"))
        assertFalse("license" in t.lowercase()); assertFalse("Produced" in t); assertFalse("---" in t)
        assertTrue(t, "只嚷快請出甄爺來" in t); assertEquals(4 * 13, t.trim().lines().size)
    }

    @Test fun englishIsUnwrappedAndSplitByContents() {
        val (t, c) = Gutenberg.prepare(english)
        assertEquals(listOf("开头", "I. The Lamp", "II. The Key", "III. The Road"), c.map { it.title })
        assertTrue("had always been fond of the little house by the river, and he went" in t)
        val s = ChapterText.format(t.substring(c[1].start, c[1].end), true).let { x -> x.sentences.map { x.text.substring(it.start, it.end) } }
        assertTrue(s.toString(), s.any { it.startsWith("Mr. Hale had") }); assertTrue("He never told his sister where he had been." in s)
    }

    @Test fun versesAndGluedHeadings() {
        val poem = wrap("Poem", (1..30).joinToString("\n\n") { "The long line of ordinary prose goes on until it reaches the edge of\nthe page and then it is wrapped." } + "\n\nThe lamp is low,\nThe night is long,\nAnd I must go.")
        assertTrue("The lamp is low,\nThe night is long,\nAnd I must go." in Gutenberg.prepare(poem).first)
        val glued = wrap("封神", (1..3).joinToString("\n") { "　　不知後事如何，且聽下回分解。第${"一二三"[it - 1]}回　　子牙下山\n　　話說子牙。" })
        assertEquals(3, Gutenberg.prepare(glued).second.count { it.hasHeading })
    }

    @Test fun longEnglishSentenceBreaksBetweenWords() {
        val t = "word ".repeat(80).trim() + "."
        val parts = SentenceSplitter.split(t).map { t.substring(it.start, it.end) }
        assertTrue(parts.size > 1); parts.forEach { p -> assertTrue(p, p.trim('.').split(' ').all { it == "word" }) }
        assertEquals(2, SentenceSplitter.split("他说 J. K. 走了. 然后").size)
    }

    @Test fun simplifiesWithoutMovingAnything() {
        val s = Library.simplified(app)
        assertEquals("红楼梦，乾坤头发发展", s.convert("紅樓夢，乾坤頭髮發展")); assertEquals("说着话，看着显著的名著", s.convert("說著話，看著顯著的名著")); assertEquals("已经是简体的字不变", s.convert("已经是简体的字不变"))
        assertEquals(chinese.length, s.convert(chinese).length)
    }

    // ---- 书目 ----

    @Test fun searchesCatalog() {
        val l = Library.get(app)
        assertTrue(l.chinese.size > 400); assertTrue(l.english.size > 60_000)
        for (q in listOf("红楼梦", "紅樓夢", "曹雪芹", "cao xueqin")) assertEquals(q, 24264, l.search(l.chinese, q).first().id)
        assertEquals(1661, l.search(l.english, "sherlock holmes adventures").first().id)
        assertEquals(1342, l.search(l.english, "pride and prejudice").first().id)
        assertTrue(l.search(l.english, "charlotte bronte").isNotEmpty())
        assertTrue(l.search(l.chinese, "没有这本书的").isEmpty())
        assertEquals(l.chinese.size, l.search(l.chinese, "").size)
    }

    private fun serve(body: Map<String, String>) {
        val s = ServerSocket(0).also { server = it }
        thread(isDaemon = true) {
            while (true) runCatching { s.accept() }.getOrNull()?.use { c ->
                val path = c.getInputStream().bufferedReader().run { readLine().also { while (!readLine().isNullOrEmpty()) Unit } }.split(' ')[1]
                val b = body[path]?.toByteArray()
                c.getOutputStream().run { write("HTTP/1.1 ${if (b == null) "404 No" else "200 OK"}\r\nContent-Length: ${b?.size ?: 0}\r\nConnection: close\r\n\r\n".toByteArray()); if (b != null) write(b); flush() }
            } ?: return@thread
        }
        Library.site = "http://127.0.0.1:${s.localPort}"
    }

    private fun library(q: String) = Robolectric.buildActivity(LibraryActivity::class.java, LibraryActivity.intent(app, q)).setup().get()
    private fun Activity.list() = findViewById<ListView>(R.id.results)
    private fun Activity.open(i: Int) = list().run { onItemClickListener!!.onItemClick(this, View(app), i, i.toLong()) }

    @Test fun downloadsOntoShelfInSimplified() {
        serve(mapOf("/ebooks/24264.txt.utf-8" to chinese)) // 第一个网址没有时，换第二个
        val a = library("红楼梦"); settle { a.list().adapter.count > 0 }
        a.open(0); settle { store.list().isNotEmpty() && shadowOf(a).peekNextStartedActivity() != null }
        val m = store.list().single()
        assertEquals("红楼梦", m.title); assertEquals("曹雪芹", m.author); assertEquals("hant", m.lang); assertEquals(4, m.chapters)
        val b = store.open(m.id)!!
        assertEquals("第一回 甄士隐梦幻识通灵", b.chapters[0].title); assertTrue("却说封肃因听见" in b.load(0).text)
        Prefs.get(app).simplified = false
        val t = store.open(m.id)!!; assertTrue("卻說封肅因聽見" in t.load(0).text); assertEquals(b.load(0).text.length, t.load(0).text.length)
        shadowOf(a).nextStartedActivity; a.open(0); main.idle() // 已有的直接打开，不再下载
        assertEquals(m.id, shadowOf(a).nextStartedActivity.getStringExtra("book")); assertEquals(1, store.list().size)
    }

    @Test fun cancelKeepsABookThatWasAlreadyThere() {
        serve(mapOf("/cache/epub/24264/pg24264.txt" to chinese))
        val mine = store.import(app.contentResolver, file("mine.txt", chinese)); store.saveProgress(mine.id, 2, 5, 0.5f)
        val a = library("红楼梦"); settle { a.list().adapter.count > 0 }
        a.open(0); ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        for (i in 1..40) { main.idle(); Thread.sleep(10) }
        assertEquals(mine.id, store.list().single().id)
        a.open(0); settle { shadowOf(a).peekNextStartedActivity() != null }
        assertEquals(mine.id, shadowOf(a).nextStartedActivity.getStringExtra("book")); assertEquals(2, store.progress(mine.id)!!.chapter); assertEquals(1, store.list().size)
    }

    @Test fun failedDownloadLeavesNothing() {
        serve(emptyMap())
        val a = library("红楼梦"); settle { a.list().adapter.count > 0 }
        a.open(0); settle { shadowOf(ShadowAlertDialog.getLatestAlertDialog()).title == "没有下载成功" }
        assertEquals("这本书没有 TXT 版本", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message); assertTrue(store.list().isEmpty())
    }

    @Test fun switchesToTheLanguageThatHasIt() {
        val a = library("Sherlock"); settle { a.list().adapter.count > 0 }
        assertTrue(a.findViewById<View>(R.id.tab_en).isSelected)
    }

    @Test fun togglesTraditionalInReader() {
        val id = store.addLibrary("gutenberg:1", "红楼梦", "", chinese.toByteArray()).id
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get(); settle()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.script_row).visibility)
        a.findViewById<ViewGroup>(R.id.scripts).getChildAt(1).performClick(); main.idle()
        assertFalse(Prefs.get(app).simplified)
    }

    // ---- 老书、普通 TXT ----

    private fun file(name: String, s: String) = Uri.fromFile(File(app.cacheDir, name).apply { writeText(s) })

    @Test fun oldBooksLearnTheirLanguage() {
        val m = store.import(app.contentResolver, file("e.txt", english)); assertEquals("en", m.lang)
        val f = File(app.filesDir, "books/${m.id}/meta.json"); f.writeText(f.readText().replace("\"lang\":\"en\"", "\"x\":1"))
        assertTrue(store.open(m.id)!!.meta.english); assertTrue("\"lang\":\"en\"" in f.readText())
        assertEquals("zh", store.import(app.contentResolver, file("z.txt", "第一章 雨夜\n" + "他把信折好，放进 iPhone 盒子里。\n".repeat(50))).lang)
    }

    // ---- 英文书只用英文声音 ----

    private fun english() = store.addLibrary("gutenberg:2", "The Blue Door", "", english.toByteArray()).id

    private fun play(id: String) {
        Listening.play(app, id, 1, 0)
        val i = shadowOf(app).nextStartedService
        if (service == null) service = Robolectric.buildService(TtsService::class.java, i).create()
        service!!.get().onStartCommand(i, 0, 1)
        settle { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        ShadowTextToSpeech.getLastTextToSpeechInstance().let { shadowOf(it).onInitListener.onInit(TextToSpeech.SUCCESS) }; settle()
    }

    @Test fun readsEnglishWithAnEnglishVoice() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.US); ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
        play(english()); settle { shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).currentLanguage == Locale.US }
        assertEquals(Locale.US, shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).currentLanguage)
        assertTrue(shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).spokenTextList.any { it.startsWith("Mr. Hale had") })
    }

    @Test fun refusesEnglishBookWithoutEnglishVoice() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
        val errors = ArrayList<Listening.Error>()
        val l = object : Listening.Listener { override fun onListeningChanged() {}; override fun onListeningError(e: Listening.Error) { errors.add(e) } }
        Listening.add(l); play(english()); settle { errors.isNotEmpty() }; Listening.remove(l)
        assertEquals(listOf(Listening.Error.NO_VOICE), errors); assertFalse(Listening.playing)
    }

    @Test fun englishBookListsOnlyEnglishVoices() {
        fun v(n: String, l: Locale) = ShadowTextToSpeech.addVoice(Voice(n, l, 400, 300, false, emptySet()))
        v("zh1", Locale.SIMPLIFIED_CHINESE); v("en1", Locale.US); v("en2", Locale.UK); v("fr1", Locale.FRANCE)
        val p = Prefs.get(app); p.zh.voice = "zh1"
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, english())).setup().get(); settle()
        a.findViewById<View>(R.id.btn_listen).performClick(); main.idle()
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS); main.idle()
        a.findViewById<View>(R.id.voice).performClick(); main.idle()
        val d = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(3, d.items.size); assertEquals("默认英文", d.items[0]); assertTrue(d.items.drop(1).all { "英语" in it })
        d.clickOnItem(1); assertTrue(p.en.voice in listOf("en1", "en2")); assertEquals("中文书的声音不受影响", "zh1", p.zh.voice)
        // 离线人声里也只列能读英文的
        a.findViewById<View>(R.id.engine).performClick(); main.idle()
        assertEquals("离线人声（Kokoro）", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).items[1])
    }

    @Test fun engineWithoutEnglishIsNotAccepted() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
        val k = OfflineVoices.get(app); File(k.dir("kokoro"), ".ready").apply { parentFile!!.mkdirs() }.createNewFile()
        val p = Prefs.get(app)
        val a = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, english())).setup().get(); settle()
        fun ready() { shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS); main.idle() }
        a.findViewById<View>(R.id.btn_listen).performClick(); main.idle(); ready()
        a.findViewById<View>(R.id.engine).performClick(); main.idle(); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1); main.idle(); ready()
        assertEquals("读不了就换回来", "", p.en.engine); assertTrue("读不了英文" in shadowOf(ShadowAlertDialog.getLatestAlertDialog()).title)
        ShadowTextToSpeech.addLanguageAvailability(Locale.US)
        a.findViewById<View>(R.id.engine).performClick(); main.idle(); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1); main.idle(); ready()
        assertEquals(app.packageName, p.en.engine); assertEquals("", p.zh.engine)
    }

    @Test fun rewritesEnglishForTheModel() {
        fun r(s: String) = EnglishText.rewrite(s)
        assertEquals("Chapter 14. Mister Hale", r("Chapter XIV. Mr. Hale")); assertEquals("7. THE ROAD", r("VII. THE ROAD"))
        assertEquals("It cost 25 dollars, not 1 pound", r("It cost $25 — not £1")); assertEquals("I did. It's mine", r("I did. It’s mine"))
        assertEquals(listOf(1, 4, 9, 40, 99), listOf("I", "IV", "IX", "XL", "XCIX").map { EnglishText.roman(it) }); assertNull(EnglishText.roman("IIX"))
        assertEquals(1, EnglishText.pieces("It was 1,000 miles away, and no more.").size); assertEquals(2, EnglishText.pieces("He had walked all the way from the village to the river that day, and nobody had seen him go at all.").size)
    }
}
