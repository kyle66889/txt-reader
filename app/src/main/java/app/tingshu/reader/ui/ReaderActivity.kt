package app.tingshu.reader.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.*
import app.tingshu.reader.tts.Listening
import app.tingshu.reader.tts.TtsService
import app.tingshu.reader.voice.OfflineVoice
import app.tingshu.reader.voice.OfflineVoices
import app.tingshu.reader.web.WebBook
import java.util.Locale

/** 阅读界面，以及目录、排版设置、听书面板。 */
class ReaderActivity : Activity(), ReaderView.Callback, Listening.Listener {
    private enum class Overlay { NONE, MENU, STYLE, LISTEN, TOC }

    private val prefs by lazy { Prefs.get(this) }
    private val store by lazy { BookStore.get(this) }
    private lateinit var book: Book
    private lateinit var reader: ReaderView
    private var overlay = Overlay.NONE
    private var bars = Bars(0, 0, 0)
    private val dp by lazy { resources.displayMetrics.density }
    private val main = Handler(Looper.getMainLooper())

    /** 页面是否跟着朗读走；用户自己翻开后就不再抢页 */
    private var follow = true
    /** 这本书用的引擎和声音：中文书和英文书分开选 */
    private val choice by lazy { prefs.voices(book.meta.english) }
    private val en get() = choice.english
    private val lang get() = if (en) "英文" else "中文"
    private val listening get() = Listening.bookId == book.meta.id

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val b = intent.getStringExtra("book")?.let { store.open(it) }
        if (b == null || b.chapters.isEmpty()) { toast("这本书打不开了，请重新导入"); finish(); return }
        book = b
        setContentView(R.layout.activity_reader)
        reader = findViewById(R.id.reader)
        reader.callback = this
        edgeToEdge {
            bars = it
            reader.setInsets(it.top, it.bottom, it.side)
            findViewById<View>(R.id.top_bar).setPadding(it.side, it.top, it.side, 0)
            for (id in intArrayOf(R.id.menu, R.id.style_panel, R.id.listen_panel)) findViewById<View>(id).setPadding(it.side, 0, it.side, it.bottom)
            findViewById<View>(R.id.toc).setPadding(it.side, it.top, 0, it.bottom)
            (findViewById<View>(R.id.mini).layoutParams as FrameLayout.LayoutParams).let { p -> p.topMargin = it.top + (5 * dp).toInt(); p.marginEnd = it.side + (12 * dp).toInt() }
            findViewById<View>(R.id.mini).requestLayout()
        }
        val p = store.progress(book.meta.id)
        if (listening) reader.open(book, Listening.chapter, Listening.word) else reader.open(book, p?.chapter ?: 0, p?.offset ?: 0)
        // 打开即记一次，书架按最近阅读排序
        savePosition(reader.chapter, reader.offset)
        setUpMenu()
        setUpStyle()
        setUpListen()
        setUpToc()
        applyTheme()
        show(Overlay.NONE)
        keepScreenOn(true)
        offline.onFinish = { v, error -> offlineReady(v.id, v.name, error) }
        if (choice.engine == packageName && offline.installed(en).isEmpty()) {
            // 唯一装着的语音包删掉了，或者在新版里去掉了
            choice.engine = ""; loadEngine(); Listening.settingsChanged()
            toast("原来的离线人声已经不在了，先改用系统语音")
        }
        Listening.add(this)
        onListeningChanged()
    }

    override fun onDestroy() {
        Listening.remove(this)
        switcher?.close()
        offline.onChange = null
        offline.onFinish = null
        main.removeCallbacksAndMessages(null)
        probe?.shutdown()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (this::book.isInitialized && listening) { if (follow) reader.goTo(Listening.chapter, Listening.word, false); onListeningChanged() }
    }

    private fun savePosition(chapter: Int, offset: Int) {
        val c = book.chapters[chapter]
        store.saveProgress(book.meta.id, chapter, offset, book.percent(chapter, if (book.meta.web) reader.fraction else offset / (c.end - c.start).coerceAtLeast(1).toFloat()))
    }

    // ---- ReaderView.Callback ----

    override fun onCenterTap() { if (overlay == Overlay.NONE) { reader.retry(); show(Overlay.MENU) } else show(Overlay.NONE) }

    override fun onLongPress(chapter: Int, offset: Int) {
        val t = book.ready(chapter) ?: return
        val s = t.sentences.getOrNull(t.sentenceAt(offset)) ?: return
        listenFrom(chapter, s.start)
        toast("从这一句开始朗读")
    }

    override fun onPosition(chapter: Int, offset: Int, byUser: Boolean) {
        if (byUser) follow = listening && reader.shows(Listening.chapter, Listening.word)
        // 朗读时进度以朗读位置为准，由服务保存
        if (!listening) savePosition(chapter, offset)
        updateMenu()
    }

    override fun onEdge(end: Boolean) = toast(if (end) "已经是最后一页" else "已经是第一页")

    // ---- 听书 ----

    private fun listenFrom(chapter: Int, offset: Int, limit: Int = Int.MAX_VALUE) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1) // 拒绝也能朗读，只是没有通知栏控制
        follow = true
        Listening.play(this, book.meta.id, chapter, offset, limit)
    }

    private fun listenFromPage() = listenFrom(reader.chapter, reader.pageStart, reader.pageEnd)

    /**
     * 看书时保持亮屏，10 分钟没有操作则恢复自动熄屏。听书时始终允许熄屏，
     * 定时结束后也不会重新点亮，睡着了屏幕不会亮一整夜。
     */
    override fun onUserInteraction() {
        super.onUserInteraction()
        keepScreenOn(!Listening.active)
    }

    private fun keepScreenOn(on: Boolean) {
        main.removeCallbacks(allowSleep)
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) { window.addFlags(flag); main.postDelayed(allowSleep, 10 * 60_000L) } else window.clearFlags(flag)
    }

    private val allowSleep = Runnable { keepScreenOn(false) }

    override fun onListeningChanged() {
        if (Listening.active) keepScreenOn(false)
        if (listening) {
            reader.setSpeaking(Listening.chapter, Listening.start, Listening.end)
            if (follow && !reader.shows(Listening.chapter, Listening.word)) reader.goTo(Listening.chapter, Listening.word, false)
        } else reader.setSpeaking(-1, 0, 0)
        updateListen()
    }

    override fun onListeningError(e: Listening.Error) {
        if (isFinishing || isDestroyed) return
        if (e == Listening.Error.NO_VOICE && choice.engine == packageName) { offlineVoices(); return } // 声音已被删除
        val b = AlertDialog.Builder(this).setNegativeButton("取消", null).setPositiveButton("去设置") { _, _ -> openTtsSettings() }
        when (e) {
            Listening.Error.NO_ENGINE -> b.setTitle("语音引擎无法启动").setMessage("手机上没有可用的“文字转语音”引擎。请在系统设置里启用一个，或安装 Google 文字转语音等引擎。也可以下载本应用的离线人声。")
                .setNeutralButton(OFFLINE) { _, _ -> offlineVoices() }
            Listening.Error.NO_VOICE -> b.setTitle("当前引擎没有${lang}语音").setMessage("这是一本${lang}书。请在系统的“文字转语音”设置里下载${lang}语音包，或换一个引擎。" + if (en) "也可以下载离线人声里的 Kokoro。" else "")
                .setNeutralButton("仍然朗读") { _, _ -> choice.anyLanguage = true; Listening.toggle() }
            Listening.Error.NETWORK -> b.setTitle("没有取到下一章").setMessage("网络不通，或者这个网站暂时打不开。听书已经停止，进度已保存。网络正常的话，可以在上方菜单里换源。").setNegativeButton(null, null).setPositiveButton("知道了", null)
            Listening.Error.FAILED -> b.setTitle("朗读中断了").setMessage("语音引擎连续出错。如果用的是在线声音，请检查网络；也可以换一个声音或引擎再试。")
        }
        b.show()
    }

    // ---- 菜单 ----

    private fun show(o: Overlay) {
        val before = overlay
        overlay = o
        fun vis(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        vis(R.id.top_bar, o == Overlay.MENU)
        vis(R.id.menu, o == Overlay.MENU)
        vis(R.id.style_panel, o == Overlay.STYLE)
        vis(R.id.listen_panel, o == Overlay.LISTEN)
        vis(R.id.scrim, o != Overlay.NONE)
        findViewById<View>(R.id.scrim).setBackgroundColor(if (o == Overlay.TOC) 0x66000000 else 0)
        val toc = findViewById<View>(R.id.toc)
        toc.animate().cancel()
        if (o == Overlay.TOC) {
            openToc()
            toc.visibility = View.VISIBLE
            toc.translationX = -320 * dp
            toc.animate().translationX(0f).setDuration(200).start()
        } else toc.visibility = View.GONE
        if (o != Overlay.NONE && before == Overlay.NONE && o != Overlay.TOC) {
            val v = findViewById<View>(when (o) { Overlay.MENU -> R.id.menu; Overlay.STYLE -> R.id.style_panel; else -> R.id.listen_panel })
            v.translationY = 60 * dp; v.alpha = 0f
            v.animate().translationY(0f).alpha(1f).setDuration(160).start()
        }
        if (o == Overlay.MENU) updateMenu()
        updateListen()
        if (o == Overlay.LISTEN) loadEngine()
        tick()
    }

    private fun click(id: Int, f: () -> Unit) = findViewById<View>(id).setOnClickListener { f() }

    private fun setUpMenu() {
        click(R.id.scrim) { show(Overlay.NONE) }
        click(R.id.back) { finish() }
        findViewById<TextView>(R.id.book_title).text = book.meta.title
        (book as? WebBook)?.let { w ->
            findViewById<View>(R.id.source).visibility = View.VISIBLE
            click(R.id.source) {
                show(Overlay.NONE)
                switcher = SourceSwitcher(this, w, { if (listening) Listening.chapter to Listening.word else reader.chapter to reader.offset }, ::switched).also { it.open() }
            }
        }
        click(R.id.prev_chapter) { jumpChapter(reader.chapter - 1) }
        click(R.id.next_chapter) { jumpChapter(reader.chapter + 1) }
        findViewById<SeekBar>(R.id.chapter_seek).apply {
            max = book.chapters.size - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { if (user) label(v) }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = jumpChapter(s.progress)
            })
        }
        click(R.id.btn_toc) { show(Overlay.TOC) }
        click(R.id.btn_listen) {
            show(Overlay.LISTEN)
            if (!listening) listenFromPage()
        }
        click(R.id.btn_night) { prefs.night = !prefs.night; applyTheme() }
        click(R.id.btn_style) { show(Overlay.STYLE) }
    }

    private var switcher: SourceSwitcher? = null

    /** 换源之后重新打开这本书；正在听的话从同一位置接着听，定时不变 */
    private fun switched(chapter: Int, offset: Int) {
        val on = listening
        Listening.remove(this) // 这个界面还拿着旧目录，不能再跟着新书源翻页
        if (on) { if (Listening.playing) Listening.reopen(this, book.meta.id, chapter, offset) else Listening.stop() }
        recreate()
    }

    private fun jumpChapter(i: Int) {
        if (i !in book.chapters.indices) { onEdge(i > 0); return }
        reader.goTo(i, 0)
    }

    private fun label(i: Int) { findViewById<TextView>(R.id.chapter_label).text = "${book.chapters[i].title}（${i + 1}/${book.chapters.size}）" }

    private fun updateMenu() {
        label(reader.chapter)
        findViewById<SeekBar>(R.id.chapter_seek).progress = reader.chapter
    }

    // ---- 目录 ----

    private fun setUpToc() {
        findViewById<TextView>(R.id.toc_title).text = book.meta.title
        findViewById<TextView>(R.id.toc_count).text = "共 ${book.chapters.size} 章"
        findViewById<ListView>(R.id.toc_list).apply {
            adapter = object : ArrayAdapter<String>(this@ReaderActivity, R.layout.item_chapter, book.chapters.map { it.title }) {
                override fun getView(i: Int, v: View?, parent: ViewGroup) = (super.getView(i, v, parent) as TextView).apply {
                    setTextColor(if (i == reader.chapter) prefs.theme.accent else prefs.theme.fg)
                }
            }
            setOnItemClickListener { _, _, i, _ -> show(Overlay.NONE); jumpChapter(i) }
        }
    }

    private fun openToc() = findViewById<ListView>(R.id.toc_list).run {
        (adapter as BaseAdapter).notifyDataSetChanged()
        setSelection((reader.chapter - 4).coerceAtLeast(0))
    }

    // ---- 排版设置 ----

    private fun setUpStyle() {
        fun stepper(minus: Int, value: Int, plus: Int, show: () -> String, change: (Int) -> Unit) {
            val v = findViewById<TextView>(value)
            v.text = show()
            fun step(d: Int) { change(d); v.text = show(); reader.applyPrefs() }
            click(minus) { step(-1) }
            click(plus) { step(1) }
        }
        stepper(R.id.size_minus, R.id.size_value, R.id.size_plus, { "${prefs.fontSize}" }) { prefs.fontSize += it }
        stepper(R.id.space_minus, R.id.space_value, R.id.space_plus, { "%.1f".format(prefs.lineSpacing / 10f) }) { prefs.lineSpacing += it }
        stepper(R.id.margin_minus, R.id.margin_value, R.id.margin_plus, { "${prefs.margin}" }) { prefs.margin += it * 2 }
    }

    private fun buildStyleChoices() {
        choices(R.id.fonts, buildList {
            add(Choice("系统字体", prefs.font == Prefs.FONT_SYSTEM) { font(Prefs.FONT_SYSTEM) })
            add(Choice("宋体", prefs.font == Prefs.FONT_SERIF, Typeface.SERIF) { font(Prefs.FONT_SERIF) })
            for (f in prefs.customFonts()) add(Choice(f.substringBeforeLast('.'), prefs.font == f, onLong = {
                AlertDialog.Builder(this@ReaderActivity).setTitle("删除这个字体？").setMessage(f).setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ -> prefs.deleteFont(f); applyTheme() }.show()
            }) { font(f) })
            add(Choice("＋ 导入字体", false) { pickFont() })
        })
        choices(R.id.anims, listOf("覆盖" to Prefs.ANIM_COVER, "平移" to Prefs.ANIM_SLIDE, "无" to Prefs.ANIM_NONE).map { (n, v) ->
            Choice(n, prefs.pageAnim == v) { prefs.pageAnim = v; buildStyleChoices() }
        })
        findViewById<View>(R.id.script_row).visibility = if (book.meta.lang == "hant") View.VISIBLE else View.GONE
        choices(R.id.scripts, listOf("简体" to true, "繁体原文" to false).map { (n, v) ->
            Choice(n, prefs.simplified == v) { if (prefs.simplified != v) { prefs.simplified = v; if (listening) switched(Listening.chapter, Listening.word) else switched(reader.chapter, reader.offset) } }
        })
        findViewById<LinearLayout>(R.id.themes).apply {
            removeAllViews()
            Prefs.THEMES.forEachIndexed { i, t ->
                val on = !prefs.night && prefs.dayTheme == i
                addView(View(this@ReaderActivity).apply {
                    contentDescription = "背景：${t.name}" + if (on) "，已选" else ""
                    background = pill(t.bg, if (on) prefs.theme.accent else withAlpha(t.fg, 50), 18 * dp, t.fg)
                    setOnClickListener { prefs.night = false; prefs.dayTheme = i; applyTheme() }
                }, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1f).apply { marginEnd = (10 * dp).toInt() })
            }
        }
    }

    private fun font(f: String) { prefs.font = f; applyTheme() }

    @Suppress("DEPRECATION")
    private fun pickFont() = runCatching {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), FONT)
    }.onFailure { toast("系统没有文件选择器") }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (code != FONT || result != RESULT_OK) return
        Thread {
            val ok = prefs.importFont(uri)
            main.post { if (ok) applyTheme() else toast("这个文件不是可用的字体（支持 TTF / OTF）") }
        }.start()
    }

    // ---- 听书面板 ----

    private fun setUpListen() {
        click(R.id.tts_toggle) { if (listening) Listening.toggle() else listenFromPage() }
        click(R.id.tts_prev) { follow = true; Listening.previous() }
        click(R.id.tts_next) { follow = true; Listening.next() }
        click(R.id.tts_stop) { Listening.stop(); show(Overlay.NONE) }
        click(R.id.mini_toggle) { Listening.toggle() }
        click(R.id.mini_exit) { Listening.stop() }
        click(R.id.tts_here) {
            if (listening && !reader.shows(Listening.chapter, Listening.word)) { follow = true; reader.goTo(Listening.chapter, Listening.word, false); updateListen() }
            else listenFromPage()
        }
        fun slider(id: Int, value: Int, get: () -> Float, set: (Float) -> Unit) {
            val label = findViewById<TextView>(value)
            label.text = "%.1f".format(get())
            findViewById<SeekBar>(id).apply {
                max = 25 // 0.5 ~ 3.0
                contentDescription = if (id == R.id.rate_seek) "语速" else "音调"
                progress = Math.round(get() * 10) - 5
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { label.text = "%.1f".format((v + 5) / 10f) }
                    override fun onStartTrackingTouch(s: SeekBar) = Unit
                    override fun onStopTrackingTouch(s: SeekBar) { set((s.progress + 5) / 10f); Listening.settingsChanged() }
                })
            }
        }
        slider(R.id.rate_seek, R.id.rate_value, { prefs.rate }) { prefs.rate = it }
        slider(R.id.pitch_seek, R.id.pitch_value, { prefs.pitch }) { prefs.pitch = it }
        click(R.id.engine) { chooseEngine() }
        click(R.id.voice) { chooseVoice() }
        click(R.id.tts_settings) { openTtsSettings() }
    }

    private fun updateListen() {
        val playing = listening && Listening.playing
        findViewById<ImageButton>(R.id.tts_toggle).apply {
            setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            contentDescription = if (playing) "暂停" else "开始朗读"
        }
        findViewById<ImageButton>(R.id.mini_toggle).apply {
            setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            contentDescription = if (playing) "暂停" else "继续朗读"
        }
        val mini = listening && overlay == Overlay.NONE
        findViewById<View>(R.id.mini).visibility = if (mini) View.VISIBLE else View.GONE
        reader.setHeaderReserve(if (mini) 132 * dp else 0f)
        findViewById<TextView>(R.id.tts_here).text = if (listening && !reader.shows(Listening.chapter, Listening.word)) "回到朗读处" else "从本页读"
        val t = findViewById<TextView>(R.id.timer_state)
        t.text = when {
            !listening -> "开始朗读后可设置"
            Listening.timerAt > 0 -> (Listening.timerLeft / 1000).let { "%d:%02d 后停止".format(it / 60, it % 60) }
            else -> "未开启"
        }
        val key = "$listening/${Listening.timerAt}/${prefs.night}/${prefs.dayTheme}"
        if (overlay == Overlay.LISTEN && key != timerKey) { timerKey = key; buildTimer() }
        findViewById<TextView>(R.id.btn_listen_text).text = if (listening) "正在听" else "听书"
    }

    private var timerKey = ""

    private fun buildTimer() {
        val minutes = Listening.timerMinutes
        val off = Listening.timerAt == 0L
        fun set(m: Int) { if (listening) { Listening.setTimer(m) } else toast("先开始朗读，再设置定时") }
        choices(R.id.timers, buildList {
            add(Choice("不限", off) { set(0) })
            for (m in PRESETS) add(Choice("${m}分钟", minutes == m) { set(m) })
            add(Choice(if (minutes > 0 && minutes !in PRESETS) "自定义 ${minutes}分" else "自定义", minutes > 0 && minutes !in PRESETS) { customTimer { set(it) } })
        })
    }

    private fun customTimer(set: (Int) -> Unit) {
        val pick = NumberPicker(this).apply { minValue = 1; maxValue = 300; value = 45; wrapSelectorWheel = false }
        AlertDialog.Builder(this).setTitle("多少分钟后停止朗读").setView(FrameLayout(this).apply {
            addView(pick, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }).setNegativeButton("取消", null).setPositiveButton("确定") { _, _ -> pick.clearFocus(); set(pick.value) }.show()
    }

    /** 面板打开时每秒刷新倒计时 */
    private fun tick() {
        main.removeCallbacks(ticker)
        if (overlay == Overlay.LISTEN) main.postDelayed(ticker, 1000)
    }

    private val ticker = Runnable { updateListen(); tick() }

    /** 只用来列出引擎和声音，不发声 */
    private var probe: TextToSpeech? = null
    private var probeEngine: String? = null
    private var probeReady = false

    private fun loadEngine() {
        if (probe != null && probeEngine == choice.engine) { labelEngine(); return }
        probe?.shutdown()
        probeEngine = choice.engine
        probeReady = false
        val want = choice.engine
        probe = TextToSpeech(this, { s ->
            main.post { if (want == probeEngine && !isDestroyed) { probeReady = s == TextToSpeech.SUCCESS; labelEngine(); checkEnglish() } }
        }, want.ifEmpty { null })
        labelEngine()
    }

    /** 刚才换引擎之前用的；英文书要等新引擎确认能读英文才算换成 */
    private var before: Pair<String, String>? = null

    private fun checkEnglish() {
        val (engine, voice) = before ?: return
        before = null
        if (!en) return
        val name = findViewById<TextView>(R.id.engine).text
        if (probeReady && TtsService.locales(true).any { (probe?.isLanguageAvailable(it) ?: -1) >= TextToSpeech.LANG_AVAILABLE }) { Listening.settingsChanged(); return }
        choice.engine = engine; choice.voice = voice
        loadEngine()
        AlertDialog.Builder(this).setTitle("“$name”读不了英文").setMessage("它没有英文语音，或者还没下载。这是一本英文书，所以没有换。").setPositiveButton("知道了", null).show()
    }

    private fun labelEngine() {
        val engines = runCatching { probe?.engines }.getOrNull().orEmpty()
        findViewById<TextView>(R.id.engine).text = if (choice.engine == packageName) OFFLINE else if (choice.engine.isEmpty()) "跟随系统" + (engines.firstOrNull { it.name == probe?.defaultEngine }?.let { "（${it.label}）" } ?: "")
        else engines.firstOrNull { it.name == choice.engine }?.label ?: choice.engine
        findViewById<TextView>(R.id.voice).text = if (choice.engine == packageName) (if (choice.voice.isNotEmpty() && offline.installed(choice.voice)) offline.label(choice.voice) else offline.installed(en).firstOrNull()?.let { offline.label(it.ids(en).first()) }) ?: "点这里下载声音"
        else if (choice.voice.isEmpty()) "默认$lang" else voices().firstOrNull { it.second == choice.voice }?.first ?: "默认$lang"
    }

    private fun chooseEngine() {
        val engines = runCatching { probe?.engines }.getOrNull().orEmpty().filter { it.name != packageName }
        val names = listOf("", packageName) + engines.map { it.name }
        AlertDialog.Builder(this).setTitle("语音引擎").setSingleChoiceItems((listOf("跟随系统", "$OFFLINE（${packs.joinToString("、") { it.name }}）") + engines.map { it.label }).toTypedArray(), names.indexOf(choice.engine)) { d, i ->
            d.dismiss()
            if (names[i] == packageName && offline.installed(en).isEmpty()) offlineVoices()
            else if (names[i] != choice.engine) { before = choice.engine to choice.voice; choice.engine = names[i]; loadEngine(); if (!en) Listening.settingsChanged() }
        }.setNegativeButton("取消", null).show()
    }

    private fun voices(): List<Pair<String, String>> {
        if (!probeReady) return emptyList()
        val zh = runCatching { probe?.voices }.getOrNull().orEmpty()
            .filter { it.locale.language in (if (en) listOf("en", "eng") else listOf("zh", "cmn", "yue", "zho", "chi")) && "notInstalled" !in it.features.orEmpty() }
            .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.locale.toString() }, { it.name }))
        val count = HashMap<String, Int>()
        return zh.map { v ->
            val kind = v.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE)
            val n = (count[kind] ?: 0) + 1
            count[kind] = n
            "$kind $n${if (v.isNetworkConnectionRequired) " · 在线" else ""}" to v.name
        }
    }

    // ---- 离线人声 ----

    private val offline by lazy { OfflineVoices.get(this) }
    /** 读得了这本书的语音包 */
    private val packs get() = offline.all.filter { it.ids(en).isNotEmpty() }

    private fun offlineReady(id: String, name: String, error: String?) {
        if (error != null) AlertDialog.Builder(this).setTitle("“$name”没有下载完").setMessage(error).setPositiveButton("知道了", null).show()
        else {
            useOffline(id); labelEngine(); offline.onChange?.invoke()
            toast(if (offline.find(id)?.speakers(en).isNullOrEmpty()) "“$name”可以用了" else "“$name”可以用了，点“选声音”挑一个喜欢的")
        }
    }

    /** 只给出语音包时，用上次在这个包里选的声音 */
    private fun useOffline(pack: String) {
        val v = offline.find(pack) ?: return
        val ids = v.ids(en)
        val id = if (pack in ids) pack else choice.speaker(v.id).takeIf { it in ids } ?: ids.firstOrNull() ?: return
        if (v.speakers(en).isNotEmpty()) choice.setSpeaker(v.id, id)
        if (choice.engine == packageName && choice.voice == id) return
        choice.engine = packageName; choice.voice = id
        loadEngine(); Listening.settingsChanged()
    }

    /** 列出内置的几个声音，在这里下载、选用和删除 */
    private fun offlineVoices() {
        val pad = (20 * dp).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        fun fill() {
            box.removeAllViews()
            for (v in packs) {
                val job = offline.job
                val mine = job?.voice === v
                val on = offline.installed(v.id)
                val using = on && choice.engine == packageName && (offline.find(choice.voice) === v || !offline.installed(choice.voice) && offline.installed(en).first() === v)
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, pad / 2, 0, pad / 2) }
                row.addView(TextView(this).apply {
                    textSize = 16f
                    text = v.name + "\n" + when {
                        mine && job!!.unpacking -> "正在安装…"
                        mine -> "正在下载 ${job!!.percent}%"
                        using && v.speakers(en).isNotEmpty() -> "正在用：${speaker(v).name}"
                        en -> "${v.english.size} 个英语声音，对手机速度要求高"
                        else -> v.note
                    }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                fun button(label: String, enabled: Boolean = true, act: () -> Unit) = row.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                    text = label; isEnabled = enabled; minWidth = 0; minimumWidth = 0
                    setOnClickListener { act() }
                })
                when {
                    mine -> button("取消") { offline.cancel() }
                    !on -> button("下载 ${v.megabytes} MB", job == null) { offline.download(v) }
                    else -> {
                        button("删除") {
                            AlertDialog.Builder(this).setTitle("删除“${v.name}”？").setMessage("再次使用需要重新下载。").setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                                offline.delete(v.id)
                                if (using) offline.installed(en).firstOrNull()?.let { useOffline(it.id) } ?: run { choice.engine = ""; loadEngine(); Listening.settingsChanged() }
                                labelEngine(); fill()
                            }.show()
                        }
                        if (using && v.speakers(en).isNotEmpty()) button("选声音") { chooseSpeaker(v) }
                        else button(if (using) "使用中" else "使用", !using) { useOffline(v.id); labelEngine(); fill() }
                    }
                }
                box.addView(row)
            }
            box.addView(TextView(this).apply { textSize = 13f; setPadding(0, pad / 2, 0, 0); text = (if (en) "这里只列出能读英文书的声音。" else "") + "下载一次后不需要网络，熄屏也能用。下载时请不要关闭应用。" })
        }
        fill()
        offline.onChange = { fill() }
        val timer = object : Runnable { override fun run() { if (offline.job != null) fill(); main.postDelayed(this, 500) } }
        main.postDelayed(timer, 500)
        AlertDialog.Builder(this).setTitle(OFFLINE).setView(ScrollView(this).apply { addView(box) }).setPositiveButton("完成", null)
            .setOnDismissListener { offline.onChange = null; main.removeCallbacks(timer) }.show()
    }

    /** 一个包里的全部声音：点哪个就用哪个，并马上听到 */
    private fun speaker(v: OfflineVoice) = v.speaker(choice.voice.ifEmpty { v.ids(en).first() })!!

    private fun chooseSpeaker(v: OfflineVoice, male: Boolean = speaker(v).male) {
        // 声音很多时，男声和女声分两页
        val all = v.speakers(en)
        val paged = all.size > 20
        val list = if (paged) all.filter { it.male == male } else all
        AlertDialog.Builder(this).setTitle("${v.name} 的声音").setSingleChoiceItems(list.map { it.name }.toTypedArray(), list.indexOf(speaker(v))) { _, i ->
            useOffline(v.id(list[i])); labelEngine()
            if (!Listening.playing) sample(choice.voice) // 正在读书时，会直接用新声音重读这一句
        }.setPositiveButton("完成", null).apply { if (paged) setNeutralButton(if (male) "看女声" else "看男声") { _, _ -> chooseSpeaker(v, !male) } }
            .setOnDismissListener { runCatching { probe?.stop() }; offline.onChange?.invoke() }.show()
    }

    private fun sample(id: String) {
        val t = probe?.takeIf { probeReady && probeEngine == packageName } ?: run { toast("语音引擎还没准备好，稍等再点一次"); return }
        val voice = runCatching { t.voices }.getOrNull()?.firstOrNull { it.name == id } ?: return
        t.voice = voice
        t.setSpeechRate(prefs.rate); t.setPitch(prefs.pitch)
        t.speak(if (en) SAMPLE_EN else SAMPLE, TextToSpeech.QUEUE_FLUSH, null, "sample")
    }

    private fun chooseVoice() {
        if (choice.engine == packageName) { offlineVoices(); return }
        val v = voices()
        if (v.isEmpty()) { toast(if (probeReady) "这个引擎没有列出${lang}声音，将使用它的默认声音" else "语音引擎还没准备好"); return }
        val names = listOf("") + v.map { it.second }
        AlertDialog.Builder(this).setTitle("声音").setSingleChoiceItems((listOf("默认$lang") + v.map { it.first }).toTypedArray(), names.indexOf(choice.voice)) { _, i ->
            choice.voice = names[i]; labelEngine(); Listening.settingsChanged() // 不关闭，方便边听边选
        }.setPositiveButton("完成", null).show()
    }

    // ---- 外观 ----

    private class Choice(val label: String, val on: Boolean, val face: Typeface? = null, val onLong: (() -> Unit)? = null, val action: () -> Unit)

    private fun choices(id: Int, list: List<Choice>) {
        val t = prefs.theme
        findViewById<LinearLayout>(id).apply {
            removeAllViews()
            for (c in list) addView(TextView(this@ReaderActivity).apply {
                text = c.label
                textSize = 14f
                gravity = Gravity.CENTER
                isSelected = c.on
                c.face?.let { typeface = it }
                setTextColor(if (c.on) t.accent else t.fg)
                background = pill(if (c.on) withAlpha(t.accent, 26) else withAlpha(t.fg, 14), if (c.on) t.accent else 0, 18 * dp, t.fg)
                setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
                setOnClickListener { c.action() }
                c.onLong?.let { f -> setOnLongClickListener { f(); true } }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (36 * dp).toInt()).apply { marginEnd = (10 * dp).toInt() })
        }
    }

    private fun applyTheme() {
        val t = prefs.theme
        reader.applyPrefs()
        setDarkBars(t.dark)
        for (id in intArrayOf(R.id.top_bar, R.id.menu, R.id.style_panel, R.id.listen_panel, R.id.toc)) findViewById<View>(id).let { it.setBackgroundColor(t.panel); tint(it, t) }
        findViewById<TextView>(R.id.source).setTextColor(t.accent)
        findViewById<ImageView>(R.id.btn_night_icon).setImageResource(if (prefs.night) R.drawable.ic_sun else R.drawable.ic_moon)
        findViewById<TextView>(R.id.btn_night_text).text = if (prefs.night) "日间" else "夜间"
        findViewById<ImageButton>(R.id.tts_toggle).apply { background = pill(t.accent, 0, 30 * dp, 0xFFFFFF); imageTintList = ColorStateList.valueOf(t.panel) }
        findViewById<ListView>(R.id.toc_list).let { (it.adapter as? BaseAdapter)?.notifyDataSetChanged() }
        findViewById<View>(R.id.mini).background = pill(t.panel, withAlpha(t.fg, 40), 18 * dp, t.fg)
        findViewById<ImageButton>(R.id.mini_toggle).imageTintList = ColorStateList.valueOf(t.fg)
        findViewById<TextView>(R.id.mini_exit).apply { background = pill(t.accent, 0, 18 * dp, 0xFFFFFF); setTextColor(t.panel) }
        findViewById<TextView>(R.id.tts_stop).apply { background = pill(withAlpha(t.accent, 26), t.accent, 18 * dp, t.accent); setTextColor(t.accent) }
        buildStyleChoices()
        timerKey = ""
        updateListen()
    }

    private fun tint(v: View, t: ReadTheme) {
        when (v) {
            is AbsListView -> return
            is TextView -> v.setTextColor(if (v.tag == "dim") t.dim else t.fg)
            is ImageView -> v.imageTintList = ColorStateList.valueOf(t.fg)
            is SeekBar -> {
                v.thumbTintList = ColorStateList.valueOf(t.accent)
                v.progressTintList = ColorStateList.valueOf(t.accent)
                v.progressBackgroundTintList = ColorStateList.valueOf(t.dim)
            }
            is ViewGroup -> for (i in 0 until v.childCount) tint(v.getChildAt(i), t)
        }
        if (v.tag == "line") v.setBackgroundColor(withAlpha(t.fg, 24))
        if (v.tag == "step") v.background = pill(withAlpha(t.fg, 14), 0, 18 * dp, t.fg)
    }

    // ---- 按键 ----

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (overlay != Overlay.NONE) show(Overlay.NONE) else finish() }

    /** 音量键翻页；朗读时留给系统调音量 */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        val dir = when (code) { KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> 1; KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP -> -1; else -> 0 }
        if (dir == 0 || Listening.active || overlay != Overlay.NONE) return super.onKeyDown(code, e)
        reader.turn(dir)
        return true
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean =
        if ((code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) && !Listening.active && overlay == Overlay.NONE) true else super.onKeyUp(code, e)

    companion object {
        private const val FONT = 1
        private const val OFFLINE = "离线人声"
        private const val SAMPLE = "雨下了一整夜，街上的灯一盏一盏灭了。她轻声问道，你怎么还在这里？"
        private const val SAMPLE_EN = "It had rained all night, and one by one the street lamps were going out. “Why are you still here?” she asked softly."
        private val PRESETS = listOf(15, 30, 60, 90)
        fun intent(c: Context, id: String): Intent = Intent(c, ReaderActivity::class.java).putExtra("book", id)
    }
}
