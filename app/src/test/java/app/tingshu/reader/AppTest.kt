package app.tingshu.reader

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.data.*
import app.tingshu.reader.tts.*
import app.tingshu.reader.ui.*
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
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.File
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 导入、阅读、翻页、朗读的整体流程（Robolectric，用模拟的 TTS 引擎）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = BookStore.get(app)
    private val main get() = shadowOf(Looper.getMainLooper())
    private var service: ServiceController<TtsService>? = null

    @Before fun setUp() {
        // 单例在用例之间要重置，否则会指向上一个用例的临时目录
        for (c in listOf(BookStore::class.java, Prefs::class.java)) c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE)
    }

    @After fun tearDown() { service?.destroy(); ShadowTextToSpeech.reset(); OfflineVoices.get(app).run { all.forEach { delete(it.id) } } }

    private fun file(name: String, bytes: ByteArray) = Uri.fromFile(File(app.cacheDir, name).apply { writeBytes(bytes) })

    private fun novel(chapters: Int = 12, paras: Int = 30) = buildString {
        append("《山中来信》\n作者：佚名\n\n")
        for (i in 1..chapters) {
            append("第${i}章 ${listOf("雨夜", "旧书店", "远行", "渡口")[i % 4]}\n\n")
            repeat(paras) { append("    那天夜里下着雨，街上的灯一盏一盏灭了。他把信折好，放进抽屉，听见楼下有人轻轻敲门。\n\n    “这么晚了，是谁？”他问。没有人回答。\n\n") }
        }
    }

    private fun import() = store.import(app.contentResolver, file("山中来信.txt", novel().toByteArray(Charset.forName("GB18030"))))

    private fun reader(id: String) = Robolectric.buildActivity(ReaderActivity::class.java, ReaderActivity.intent(app, id)).setup().get().also { settle() }

    /** 等后台线程和主线程都跑完 */
    private fun settle(cond: () -> Boolean = { true }) {
        val end = System.currentTimeMillis() + 30_000
        do { main.idle(); Thread.sleep(20); main.idle() } while (!cond() && System.currentTimeMillis() < end)
    }

    private fun startService() {
        val i = shadowOf(app).nextStartedService ?: error("没有启动朗读服务")
        if (service == null) service = Robolectric.buildService(TtsService::class.java, i).create()
        service!!.withIntent(i).startCommand(0, 1)
    }

    private fun shot(a: Activity, name: String) {
        val dir = System.getProperty("shots").orEmpty().ifEmpty { return }
        val v = a.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun Activity.tap(id: Int) { assertTrue(findViewById<View>(id).performClick()); settle() }
    private fun Activity.touch(fx: Float) {
        val v = findViewById<View>(R.id.reader)
        val t = android.os.SystemClock.uptimeMillis()
        for (a in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) v.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, a, v.width * fx, v.height / 2f, 0))
        main.idleFor(500, TimeUnit.MILLISECONDS)
    }
    private fun keepsScreenOn(a: Activity) = a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    private val Activity.view get() = findViewById<ReaderView>(R.id.reader)
    private fun shown(a: Activity, id: Int) = a.findViewById<View>(id).visibility == View.VISIBLE

    @Test fun choosesAndDeletesOfflineVoice() {
        val offline = OfflineVoices.get(app)
        val a = reader(import().id)
        fun dialog() = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        fun buttons(): List<Button> = ArrayList<Button>().also { out ->
            fun walk(v: View) { if (v is Button && v.isShown) out.add(v); if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
            walk(dialog().window!!.decorView)
        }
        fun press(label: String) { buttons().first { it.text.toString() == label }.performClick(); main.idle() }
        fun openVoices() { a.findViewById<View>(R.id.engine).performClick(); shadowOf(dialog()).clickOnItem(1); main.idle() }

        // 还没下载：选“离线人声”只打开下载界面，不切换引擎
        openVoices()
        assertEquals(listOf("下载 60 MB", "下载 163 MB", "下载 118 MB", "下载 364 MB", "完成"), buttons().map { it.text.toString() }); assertEquals("", Prefs.get(app).zh.engine)
        press("完成")

        for (id in listOf("chaowen", "zipvoice")) File(offline.dir(id), ".ready").apply { parentFile!!.mkdirs() }.createNewFile()
        openVoices(); assertEquals(app.packageName, Prefs.get(app).zh.engine)
        assertEquals("超文", a.findViewById<TextView>(R.id.voice).text); assertEquals("离线人声", a.findViewById<TextView>(R.id.engine).text)
        a.findViewById<View>(R.id.voice).performClick(); main.idle()
        assertEquals(listOf("删除", "使用中", "删除", "使用", "下载 118 MB", "下载 364 MB", "完成"), buttons().map { it.text.toString() })
        System.getProperty("shots").orEmpty().ifEmpty { null }?.let { p ->
            val v = dialog().window!!.decorView
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b))
            File(p, "16-voices.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        press("使用"); assertEquals("zipvoice:0", Prefs.get(app).zh.voice); assertEquals("ZipVoice 低沉男声", a.findViewById<TextView>(R.id.voice).text)

        // 删掉正在用的声音：换成剩下的那个；全部删掉就回到系统引擎
        buttons().filter { it.text == "删除" }[1].performClick(); main.idle(); dialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle()
        assertFalse(offline.installed("zipvoice")); assertEquals("chaowen", Prefs.get(app).zh.voice)
        a.findViewById<View>(R.id.voice).performClick(); main.idle(); press("删除"); dialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); main.idle()
        assertEquals("", Prefs.get(app).zh.engine)
    }

    @Test fun fewSpeakersShowOnOnePage() {
        val offline = OfflineVoices.get(app)
        File(offline.dir("roles"), ".ready").apply { parentFile!!.mkdirs() }.createNewFile()
        val p = Prefs.get(app); p.zh.engine = app.packageName
        val a = reader(import().id)
        fun dialog() = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        fun find(v: View, label: String): View? = if (v is Button && v.isShown && v.text.toString() == label) v else if (v is ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it), label) } else null
        a.findViewById<View>(R.id.voice).performClick(); main.idle()
        find(dialog().window!!.decorView, "选声音")!!.performClick(); main.idle()
        assertEquals(listOf("一", "二", "三", "四", "五"), shadowOf(dialog()).items.map { it.toString() })
        assertNull(find(dialog().window!!.decorView, "看女声")); assertNull(find(dialog().window!!.decorView, "看男声"))
        shadowOf(dialog()).clickOnItem(4); main.idle()
        assertEquals("roles:4", p.zh.voice); assertEquals("角色声 五", a.findViewById<TextView>(R.id.voice).text)
        offline.delete("roles")
    }

    @Test fun samplesSpeakerWhilePaused() {
        val offline = OfflineVoices.get(app)
        File(offline.dir("roles"), ".ready").apply { parentFile!!.mkdirs() }.createNewFile()
        for (id in offline.find("roles")!!.ids) ShadowTextToSpeech.addVoice(android.speech.tts.Voice(id, java.util.Locale.SIMPLIFIED_CHINESE, 400, 300, false, emptySet()))
        val p = Prefs.get(app); p.zh.engine = app.packageName; p.zh.voice = "roles:0"
        val a = reader(import().id)
        a.touch(0.9f); a.touch(0.5f); a.tap(R.id.btn_listen)
        val probe = ShadowTextToSpeech.getLastTextToSpeechInstance().also { shadowOf(it).onInitListener.onInit(TextToSpeech.SUCCESS); main.idle() }
        startService(); settle { Listening.end > 0 }
        fun pick(i: Int) {
            a.findViewById<View>(R.id.voice).performClick(); main.idle()
            val root = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
            val views = ArrayList<View>().also { root.findViewsWithText(it, "选声音", View.FIND_VIEWS_WITH_TEXT) }
            views.first { it is Button }.performClick(); main.idle()
            shadowOf(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(i); main.idle()
        }
        pick(1); assertTrue(Listening.playing); assertNull("正在读书时不插播试听", shadowOf(probe).lastSpokenText)
        service!!.get().pause()
        pick(2); assertNotNull(shadowOf(probe).lastSpokenText); assertEquals("roles:2", probe.voice?.name ?: shadowOf(probe).currentVoice?.name)
        offline.delete("roles")
    }

    @Test fun retiredVoiceFallsBackAndFreesSpace() {
        val dir = File(app.noBackupFilesDir, "voices/matcha").apply { mkdirs() }; File(dir, ".ready").createNewFile(); File(dir, "m.onnx").writeBytes(ByteArray(99))
        val p = Prefs.get(app); p.zh.engine = app.packageName; p.zh.voice = "matcha"
        OfflineVoices::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        assertFalse(OfflineVoices.get(app).installed("matcha"))
        for (i in 1..100) if (dir.exists()) Thread.sleep(20)
        assertFalse(dir.exists())
        val a = reader(import().id)
        assertEquals("", p.zh.engine); assertEquals("", p.zh.voice); assertTrue(a.findViewById<TextView>(R.id.engine).text.startsWith("跟随系统"))
        assertEquals("原来的离线人声已经不在了，先改用系统语音", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test fun choosesSpeakerInsideAPack() {
        val offline = OfflineVoices.get(app)
        for (id in listOf("chaowen", "kokoro")) File(offline.dir(id), ".ready").apply { parentFile!!.mkdirs() }.createNewFile()
        val p = Prefs.get(app); p.zh.engine = app.packageName; p.zh.voice = "chaowen"
        val a = reader(import().id)
        fun dialog() = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        fun press(d: android.app.AlertDialog, label: String) {
            fun find(v: View): View? = if (v is Button && v.isShown && v.text.toString() == label) v else if (v is ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) } else null
            find(d.window!!.decorView)!!.performClick(); main.idle()
        }
        a.findViewById<View>(R.id.voice).performClick(); main.idle()
        val packs = dialog(); val k = offline.find("kokoro")!!
        press(packs, "使用"); assertEquals(k.defaultId, p.zh.voice)
        press(packs, "选声音"); shadowOf(dialog()).clickOnItem(5); main.idle()
        assertEquals(k.ids[5], p.zh.voice); assertEquals("Kokoro ${k.speakers[5].name}", a.findViewById<TextView>(R.id.voice).text)
        // 男声另外列一页
        dialog().getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick(); main.idle(); shadowOf(dialog()).clickOnItem(0); main.idle()
        assertEquals(k.speakers.first { it.male }.name, k.speaker(p.zh.voice)!!.name)
        dialog().getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick(); main.idle(); shadowOf(dialog()).clickOnItem(5); main.idle(); assertEquals(k.ids[5], p.zh.voice)
        dialog().dismiss(); main.idle()
        // 换到别的包再换回来，还是上次选的那个声音
        press(packs, "使用"); assertEquals("chaowen", p.zh.voice)
        press(packs, "使用"); assertEquals(k.ids[5], p.zh.voice)
        offline.delete("kokoro"); offline.delete("chaowen")
    }

    @Test fun importsAndRejects() {
        val m = import()
        assertEquals("山中来信", m.title); assertEquals(13, m.chapters)
        assertEquals(m, import()); assertEquals(1, store.list().size)
        val b = store.open(m.id)!!
        assertTrue(b.load(1).text.startsWith("第1章 旧书店\n　　那天夜里"))
        assertTrue(b.load(12).text.endsWith("没有人回答。"))
        for ((n, x) in listOf("a.txt" to ByteArray(0), "b.zip" to byteArrayOf(0x50, 0x4B, 3, 4, 9), "c.txt" to "  \n".toByteArray()))
            assertThrows(n, ImportException::class.java) { store.import(app.contentResolver, file(n, x)) }
        store.rename(m.id, "新名字"); assertEquals("新名字", store.list()[0].title)
        store.delete(m.id); assertEquals(0, store.list().size); assertNull(store.open(m.id))
    }

    @Test fun shelfShowsBooks() {
        val empty = Robolectric.buildActivity(ShelfActivity::class.java).setup().get()
        settle(); shot(empty, "1-shelf-empty")
        assertTrue(shown(empty, R.id.empty))
        import()
        for (n in listOf("斗破苍穹", "一个名字特别特别长的小说用来测试换行和省略的效果", "三体")) store.import(app.contentResolver, file("$n.txt", "第一章 $n\n正文。".toByteArray()))
        val a = Robolectric.buildActivity(ShelfActivity::class.java).setup().get()
        settle(); shot(a, "2-shelf")
        assertEquals(4, a.findViewById<GridView>(R.id.grid).count)
    }

    @Test fun turnsPagesAndRemembersPosition() {
        val m = import()
        val a = reader(m.id)
        assertEquals(0, a.view.chapter)
        a.touch(0.9f); assertEquals("开头只有一页，应进入第一章", 1, a.view.chapter)
        shot(a, "3-reader")
        a.touch(0.9f); val second = a.view.offset; assertTrue(second > 0)
        a.touch(0.1f); assertEquals(0, a.view.offset)
        a.touch(0.1f); assertEquals(0, a.view.chapter)
        a.touch(0.1f); assertEquals(0, a.view.chapter)
        repeat(3) { a.touch(0.9f) }
        val pos = a.view.chapter to a.view.offset
        val again = reader(m.id)
        assertEquals(pos, again.view.chapter to again.view.offset)
        // 换字号后仍停在包含原位置的那一页
        again.touch(0.5f); assertTrue(shown(again, R.id.menu)); shot(again, "4-menu")
        again.tap(R.id.btn_style); shot(again, "5-style")
        repeat(6) { again.tap(R.id.size_plus) }
        assertEquals(26, Prefs.get(app).fontSize)
        assertTrue(again.view.shows(pos.first, pos.second)); shot(again, "6-big-font")
        repeat(3) { again.tap(R.id.space_plus) }
        assertTrue(again.view.shows(pos.first, pos.second))
    }

    @Test fun pagesCoverChapterExactly() {
        val b = store.open(import().id)!!
        val p = Paginator(b) {}
        for (size in listOf(24f, 40f, 90f)) {
            p.setStyle(PageStyle(600, 1000, size, 1.6f, android.graphics.Typeface.DEFAULT))
            val c = p.get(3)
            assertEquals(0, c.startOffset(0)); assertEquals(c.content.text.length, c.endOffset(c.pageCount - 1))
            for (i in 1 until c.pageCount) assertEquals(c.endOffset(i - 1), c.startOffset(i))
            for (i in 0 until c.pageCount) { assertEquals(i, c.pageOf(c.startOffset(i))); assertEquals(i, c.pageOf(c.endOffset(i) - 1)) }
        }
        p.close()
    }

    @Test fun nightTocAndJump() {
        val a = reader(import().id)
        a.touch(0.5f); a.tap(R.id.btn_night); assertTrue(Prefs.get(app).night); shot(a, "7-night")
        a.tap(R.id.btn_toc); main.idleFor(400, TimeUnit.MILLISECONDS); shot(a, "8-toc")
        val l = a.findViewById<ListView>(R.id.toc_list)
        l.performItemClick(l, 5, 5); settle()
        assertEquals(5, a.view.chapter); assertFalse(shown(a, R.id.toc))
    }

    /** 真实系统会自动回调“引擎就绪”，模拟的引擎要手动触发 */
    private fun engineReady(): TextToSpeech {
        settle { ShadowTextToSpeech.getLastTextToSpeechInstance() != null && Listening.active }
        return ShadowTextToSpeech.getLastTextToSpeechInstance().also { shadowOf(it).onInitListener.onInit(TextToSpeech.SUCCESS); main.idle() }
    }

    @Test fun readsAloudAcrossChapters() {
        val m = import()
        val a = reader(m.id)
        a.touch(0.9f)
        a.touch(0.5f); a.tap(R.id.btn_listen)
        startService()
        val tts = shadowOf(engineReady())
        // 模拟引擎瞬间读完一句，所以会一路读到全书结束后自动停止
        settle { !Listening.active }
        val spoken = tts.spokenTextList
        val b = store.open(m.id)!!
        val want = (1..12).flatMap { c -> b.load(c).let { t -> t.sentences.map { t.text.substring(it.start, it.end) } } }
        assertEquals("第1章 旧书店", spoken[0])
        assertEquals("一句不漏、不重复、顺序正确", want, spoken.toList())
        assertFalse(Listening.active)
        assertEquals(12, store.progress(m.id)!!.chapter)
    }

    /** 通知、弹窗的声音不能打断朗读；电话、闹钟、录音才暂停，完了自己接着读 */
    @Test fun otherSoundsDoNotStopReading() {
        val m = import()
        val a = reader(m.id)
        a.touch(0.9f); a.touch(0.5f); a.tap(R.id.btn_listen)
        startService(); settle { Listening.end > 0 }
        val s = service!!.get(); s.play()
        val audio = app.getSystemService(android.media.AudioManager::class.java); val fake = shadowOf(audio)
        val request = fake.lastAudioFocusRequest.audioFocusRequest
        assertFalse(request.willPauseWhenDucked())
        fun focus(change: Int) { fake.lastAudioFocusRequest.listener.onAudioFocusChange(change); main.idle() }
        fun playing(vararg usage: Int) = fake.setActivePlaybackConfigurationsFor(usage.map { android.media.AudioAttributes.Builder().setUsage(it).build() })
        fun wait(ms: Long) = main.idleFor(ms, TimeUnit.MILLISECONDS)
        val notification = android.media.AudioAttributes.USAGE_NOTIFICATION; val media = android.media.AudioAttributes.USAGE_MEDIA
        // 通知声，不管用哪种方式要声音，还不还，都不停
        for (change in listOf(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)) {
            playing(media, notification); focus(change); assertTrue(Listening.playing)
            playing(media); wait(6_000); assertTrue("$change", Listening.playing)
            focus(android.media.AudioManager.AUDIOFOCUS_GAIN); assertTrue(Listening.playing)
        }
        // 来电：铃声晚一点才响也要停，挂断后自己接着读
        focus(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertTrue(Listening.playing)
        audio.mode = android.media.AudioManager.MODE_RINGTONE; wait(500); assertFalse(Listening.playing); assertTrue(Listening.active)
        audio.mode = android.media.AudioManager.MODE_IN_CALL; wait(20 * 60_000); assertFalse(Listening.playing)
        audio.mode = android.media.AudioManager.MODE_NORMAL; focus(android.media.AudioManager.AUDIOFOCUS_GAIN); assertTrue(Listening.playing)
        // 网络电话、闹钟响完不归还声音，也能自己接着读
        for (u in listOf(android.media.AudioAttributes.USAGE_ALARM, android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)) {
            playing(u); focus(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertFalse(Listening.playing)
            playing(); wait(3_000); assertTrue("$u", Listening.playing)
        }
        // 弹窗把声音整个拿走，只响一下的接着读；一直放的（音乐、视频）就不抢回来
        fake.setIsMusicActive(true); focus(android.media.AudioManager.AUDIOFOCUS_LOSS); assertFalse(Listening.playing)
        fake.setIsMusicActive(false); wait(4_000); assertTrue(Listening.playing)
        fake.setIsMusicActive(true); focus(android.media.AudioManager.AUDIOFOCUS_LOSS); wait(40_000)
        fake.setIsMusicActive(false); wait(60_000); assertFalse(Listening.playing)
        // 用户自己按了暂停的，来电之后不能又读起来
        s.play(); playing(android.media.AudioAttributes.USAGE_ALARM); focus(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertFalse(Listening.playing)
        s.pause(); playing(); focus(android.media.AudioManager.AUDIOFOCUS_GAIN); wait(5_000); assertFalse(Listening.playing)
        s.shutdown(); focus(android.media.AudioManager.AUDIOFOCUS_GAIN); assertFalse(Listening.active)
    }

    /** 一直不回应的引擎：[mute] 说哪些话没有回应 */
    @org.robolectric.annotation.Implements(TextToSpeech::class) class MuteTts : ShadowTextToSpeech() {
        private var engine = ""; private var dead = false
        @org.robolectric.annotation.Implementation override fun __constructor__(c: android.content.Context?, l: TextToSpeech.OnInitListener?, e: String?, p: String?, f: Boolean) { engine = e.orEmpty(); made.add(this); super.__constructor__(c, l, e, p, f) }
        @org.robolectric.annotation.Implementation override fun speak(s: CharSequence?, q: Int, b: android.os.Bundle?, id: String?): Int {
            if (dead) return TextToSpeech.SUCCESS
            if (mute(engine, s.toString())) { dead = true; asked.add(engine to s.toString()); return TextToSpeech.SUCCESS }
            said.add(engine to s.toString()); return super.speak(s, q, b, id)
        }
        companion object { var mute: (String, String) -> Boolean = { _, _ -> false }; val made = ArrayList<MuteTts>(); val asked = ArrayList<Pair<String, String>>(); val said = ArrayList<Pair<String, String>>() }
    }

    private fun listenWith(voice: String, mute: (String, String) -> Boolean): BookMeta {
        MuteTts.made.clear(); MuteTts.asked.clear(); MuteTts.said.clear(); MuteTts.mute = mute
        val pm = shadowOf(app.packageManager)
        for (e in listOf("voice.picked", "voice.spare")) {
            val c = android.content.ComponentName(e, "$e.S"); pm.addServiceIfNotPresent(c)
            pm.addIntentFilterForService(c, android.content.IntentFilter(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE))
        }
        Prefs.get(app).zh.engine = voice
        val m = import(); val a = reader(m.id)
        a.touch(0.9f); a.touch(0.5f); a.tap(R.id.btn_listen); startService()
        settle { MuteTts.made.isNotEmpty() && Listening.end > 0 }
        var ready = 0
        for (i in 1..120) { while (ready < MuteTts.made.size) { MuteTts.made[ready++].onInitListener.onInit(TextToSpeech.SUCCESS); main.idle() }; main.idleFor(1, TimeUnit.SECONDS); Thread.sleep(3); if (!Listening.active) break }
        return m
    }

    @Test @Config(shadows = [MuteTts::class]) fun sentenceThatBreaksTheEngineIsSkipped() {
        var broken = ""
        val m = listenWith("voice.picked") { _, s -> if (broken.isEmpty() && "第3章" in s) broken = s; s == broken }
        assertEquals("只试两次", 2, MuteTts.asked.count { it.second == broken })
        assertTrue(MuteTts.said.all { it.first == "voice.picked" })
        val b = store.open(m.id)!!; val all = (1..12).flatMap { c -> b.load(c).let { t -> t.sentences.map { t.text.substring(it.start, it.end) } } }
        val said = MuteTts.said.map { it.second }
        assertFalse(Listening.active); assertTrue("只少这一句", (all - said.toSet()).toSet() == setOf(broken))
    }

    @Test @Config(shadows = [MuteTts::class]) fun brokenEngineIsReplacedForNow() {
        listenWith("voice.picked") { e, _ -> e == "voice.picked" }
        assertTrue(MuteTts.said.isNotEmpty()); assertTrue(MuteTts.said.all { it.first == "voice.spare" })
        assertEquals("用户的选择不变", "voice.picked", Prefs.get(app).zh.engine)
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("另一个声音"))
        assertFalse("一直读到全书结束", Listening.active)
        service!!.destroy(); service = null
        // 全都坏了才停下来，并且不退出，进度还在
        val m = listenWith("voice.picked") { _, _ -> true }
        assertFalse(Listening.playing); assertEquals(m.id, Listening.bookId)
    }

    @Test fun pauseSkipAndSleepTimer() {
        val m = import()
        val a = reader(m.id)
        a.touch(0.9f); a.touch(0.5f); a.tap(R.id.btn_listen)
        startService(); settle { Listening.end > 0 } // 引擎还没就绪，停在第一句
        assertTrue(Listening.playing)
        val s = service!!.get()
        s.pause(); assertFalse(Listening.playing); assertTrue(Listening.active)
        val first = Listening.start
        s.skip(1); assertTrue(Listening.start > first); s.skip(-1); assertEquals(first, Listening.start)
        s.skip(-1); settle { Listening.chapter == 0 }; assertEquals(0, Listening.chapter)
        s.skip(1); s.skip(1); settle { Listening.chapter == 1 }; assertEquals(1, Listening.chapter)
        s.play(); assertTrue(Listening.playing)
        assertFalse("听书时屏幕应能自动熄灭", keepsScreenOn(a))

        val chips = a.findViewById<LinearLayout>(R.id.timers)
        fun chip(label: String) = (0 until chips.childCount).map { chips.getChildAt(it) as TextView }.first { it.text == label }
        chip("30分钟").performClick(); settle()
        assertTrue(chip("30分钟").isSelected); assertFalse(chip("不限").isSelected)
        main.idleFor(1, TimeUnit.SECONDS); shot(a, "9-listen")
        assertTrue(a.findViewById<TextView>(R.id.timer_state).text.contains("后停止"))
        assertEquals(1, app.getSystemService(NotificationManager::class.java).activeNotifications.size)
        main.idleFor(28, TimeUnit.MINUTES); assertTrue(Listening.active)
        Listening.setTimer(0); main.idleFor(5, TimeUnit.MINUTES); assertTrue("取消后不应停止", Listening.active)
        Listening.setTimer(15); main.idleFor(16, TimeUnit.MINUTES)
        assertFalse("到点应停止", Listening.active); assertEquals(0L, Listening.timerAt)
        assertTrue(shadowOf(s).isStoppedBySelf)
        assertFalse("听完后屏幕应能自动熄灭", keepsScreenOn(a))
        a.onUserInteraction(); assertTrue(keepsScreenOn(a))
        main.idleFor(11, TimeUnit.MINUTES); assertFalse(keepsScreenOn(a))
    }

    @Test fun floatingPlayerHasExit() {
        val m = import()
        val a = reader(m.id)
        assertFalse(shown(a, R.id.mini))
        Listening.play(app, m.id, 1, 0); startService(); settle { Listening.end > 0 }
        assertTrue(shown(a, R.id.mini)); shot(a, "10-mini")
        a.touch(0.5f); assertFalse("菜单打开时收起", shown(a, R.id.mini)); a.touch(0.5f)
        a.findViewById<View>(R.id.scrim).performClick()
        a.tap(R.id.mini_toggle); assertFalse(Listening.playing); assertTrue(shown(a, R.id.mini))

        val shelf = Robolectric.buildActivity(ShelfActivity::class.java).setup().get(); settle()
        assertTrue(shown(shelf, R.id.player)); shot(shelf, "11-shelf-player")
        assertEquals("第1章 旧书店", shelf.findViewById<TextView>(R.id.player_chapter).text)
        shelf.tap(R.id.player_exit)
        assertFalse(Listening.active); assertFalse(shown(shelf, R.id.player)); assertFalse(shown(a, R.id.mini))
        assertTrue(shadowOf(service!!.get()).isStoppedBySelf)
    }

    @Test fun continuesIntoNextChapter() {
        val m = import()
        Listening.play(app, m.id, 3, 0); startService(); settle { Listening.end > 0 }
        val tts = shadowOf(engineReady())
        // 假引擎一瞬间就“读完”，所以看它读过什么，而不是现在读到哪
        settle { tts.spokenTextList.any { it.startsWith("第4章") } }
        assertEquals("第3章 渡口", tts.spokenTextList.first()); assertTrue("没有人回答。" in tts.spokenTextList)
    }

    @Test fun importsFontAndRejectsJunk() {
        val p = Prefs.get(app)
        assertFalse(p.importFont(file("x.ttf", "不是字体".toByteArray()))); assertEquals(Prefs.FONT_SYSTEM, p.font)
    }

    @Test fun missingChineseVoiceIsReported() {
        ShadowTextToSpeech.reset()
        val errors = ArrayList<Listening.Error>()
        val l = object : Listening.Listener { override fun onListeningChanged() {}; override fun onListeningError(e: Listening.Error) { errors.add(e) } }
        Listening.add(l)
        Listening.play(app, import().id, 1, 0); startService(); engineReady(); settle { errors.isNotEmpty() }
        Listening.remove(l)
        assertEquals(listOf(Listening.Error.NO_VOICE), errors); assertFalse(Listening.playing)
    }
}
