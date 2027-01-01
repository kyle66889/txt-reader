package app.tingshu.reader.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.data.Book
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.tts.Listening
import app.tingshu.reader.web.Downloads
import app.tingshu.reader.web.WebBook

/** 有声书的播放页。离开这里也会继续播 */
class AudioActivity : Activity(), Listening.Listener {
    private val store by lazy { BookStore.get(this) }
    private val prefs by lazy { Prefs.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var book: Book
    private var switcher: SourceSwitcher? = null
    /** 没在播时，按播放从这里开始 */
    private var place = 0 to 0
    private val on get() = Listening.bookId == book.meta.id
    private var dragging = false
    private var shown = -1
    private val seek get() = findViewById<SeekBar>(R.id.seek)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_audio)
        edgeToEdge { b -> findViewById<View>(R.id.root).setPadding(b.side, b.top, b.side, b.bottom) }
        setDarkBars(resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
        book = intent.getStringExtra("book")?.let { store.open(it) } ?: run { toast("这本书打不开了"); finish(); return }
        place = store.progress(book.meta.id)?.let { it.chapter.coerceIn(0, book.chapters.size - 1) to it.offset } ?: (0 to 0)
        fun click(id: Int, f: () -> Unit) = findViewById<View>(id).setOnClickListener { f() }
        findViewById<CoverView>(R.id.cover).show(book.meta.title, book.meta.author, store.cover(book.meta.id))
        findViewById<TextView>(R.id.book_title).text = book.meta.title
        showSource()
        val scroll = findViewById<View>(R.id.scroll)
        for (v in listOf(scroll, findViewById(R.id.body))) v.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scroll.post { fit() } }
        click(R.id.back) { finish() }
        findViewById<View>(R.id.source).visibility = if (book is WebBook) View.VISIBLE else View.INVISIBLE
        click(R.id.source) { switcher = SourceSwitcher(this, book as WebBook, { now() to 0 }) { c, _ -> switched(c) }.also { it.open() } }
        click(R.id.play) { if (on) Listening.toggle() else start(place.first, place.second) }
        click(R.id.prev) { step(-1) }
        click(R.id.next) { step(1) }
        click(R.id.rewind) { jump(-15_000) }
        click(R.id.forward) { jump(30_000) }
        click(R.id.btn_toc) { toc() }
        click(R.id.btn_timer) { timer() }
        click(R.id.btn_speed) { speed() }
        findViewById<View>(R.id.btn_download).visibility = if (book is WebBook) View.VISIBLE else View.GONE // 手机里的文件不用下载
        click(R.id.btn_download) { (book as? WebBook)?.let { downloadMenu(it, now()) } }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { if (user) findViewById<TextView>(R.id.position).text = clock(v) }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; if (on) Listening.seek(s.progress) }
        })
        if (state == null && intent.getBooleanExtra("play", false)) { if (!on) start(place.first, place.second) else if (!Listening.playing) Listening.toggle() }
        onListeningChanged()
    }

    /** 有声书常常没有作者；放不出来时也要知道是哪个书源 */
    private fun showSource() {
        val t = listOf(book.meta.author, (book as? WebBook)?.let { "来源：" + it.sourceName }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" · ")
        findViewById<TextView>(R.id.author).apply { text = t; visibility = if (t.isEmpty()) View.GONE else View.VISIBLE }
    }

    /** 屏幕矮或字体大时放不下，把封面缩小，不让下面的字被切掉 */
    private fun fit() {
        val over = findViewById<View>(R.id.body).height - findViewById<View>(R.id.scroll).height
        val cover = findViewById<View>(R.id.cover)
        val least = (84 * resources.displayMetrics.density).toInt()
        if (over <= 0 || cover.width <= least) return
        cover.layoutParams = cover.layoutParams.apply { width = (cover.width - over * 3 / 4 - 1).coerceAtLeast(least) }
    }

    private fun now() = if (on) Listening.chapter else place.first

    private fun start(chapter: Int, ms: Int) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1) // 拒绝也能播，只是没有通知栏控制
        Listening.playAudio(this, book.meta.id, chapter, ms)
    }

    private fun step(d: Int) {
        val to = now() + d
        if (to !in book.chapters.indices) { toast(if (d < 0) "已经是第一集" else "已经是最后一集"); return }
        if (on) { if (d > 0) Listening.next() else Listening.previous() } else { place = to to 0; onListeningChanged() }
    }

    private fun jump(ms: Int) { if (on) Listening.jump(ms) else { place = place.first to (place.second + ms).coerceAtLeast(0); onListeningChanged() } }

    /** 换源以后集数可能对不上时间，所以从这一集的开头放 */
    private fun switched(chapter: Int) {
        val playing = on && Listening.playing
        if (on) Listening.stop()
        book = store.open(book.meta.id) ?: return finish()
        showSource()
        place = chapter to 0
        store.saveProgress(book.meta.id, chapter, 0, book.percent(chapter, 0f)) // 换的时候旧的还在播，可能又记了一次
        if (playing) main.post { start(chapter, 0) }
        onListeningChanged()
    }

    private val downloads = Downloads.Listener { showDownload() }
    private fun showDownload() { findViewById<TextView>(R.id.btn_download_text).text = Downloads.of(book.meta.id)?.label ?: if ((book as? WebBook)?.kept(now()) == true) "已下载" else "下载" }

    override fun onStart() { super.onStart(); Listening.add(this); Downloads.add(downloads); if (::book.isInitialized) { shown = -1; onListeningChanged() } }
    override fun onStop() { super.onStop(); Listening.remove(this); Downloads.remove(downloads); main.removeCallbacks(tick) }

    /** 定时的倒数每秒变一次 */
    private val tick = object : Runnable { override fun run() { showTimer(); main.postDelayed(this, 1_000) } }

    private fun showTimer() {
        findViewById<TextView>(R.id.btn_timer_text).text = if (on && Listening.timerAt > 0) (Listening.timerLeft / 1000).toInt().let { clock(it * 1000) } else "定时关闭"
    }

    override fun onListeningChanged() {
        if (!::book.isInitialized || isDestroyed) return
        if (on) place = Listening.chapter to Listening.position
        val (c, ms) = place
        findViewById<TextView>(R.id.chapter_title).text = book.chapters.getOrNull(c)?.title
        findViewById<TextView>(R.id.chapter_count).text = if (on && Listening.playing && Listening.waiting) Listening.note.ifEmpty { "正在加载…" } else "第 ${c + 1} / ${book.chapters.size} 集"
        val length = if (on) Listening.duration else 0
        seek.isEnabled = length > 0
        if (!dragging) { seek.max = maxOf(1, length); seek.progress = if (length > 0) ms else 0; findViewById<TextView>(R.id.position).text = clock(ms) }
        findViewById<TextView>(R.id.length).text = if (length > 0) clock(length) else "--:--"
        val playing = on && Listening.playing
        findViewById<ImageButton>(R.id.play).apply { setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play); contentDescription = if (playing) "暂停" else "播放" }
        findViewById<TextView>(R.id.btn_speed_text).text = "${label(prefs.audioSpeed)} 倍"
        if (shown != c) { shown = c; showDownload() }
        showTimer()
        main.removeCallbacks(tick); if (on && Listening.timerAt > 0) main.postDelayed(tick, 1_000)
    }

    override fun onListeningError(e: Listening.Error) {
        if (isFinishing || isDestroyed) return
        val web = book is WebBook
        val b = AlertDialog.Builder(this).setTitle("播放中断了").setNegativeButton("关闭", null).setPositiveButton("重试") { _, _ -> if (on) { if (!Listening.playing) Listening.toggle() } else start(place.first, place.second) }
        b.setMessage(if (web) (Listening.reason.ifEmpty { "网络不通，或者这个网站暂时打不开" }) + "。\n\n书源：${(book as WebBook).sourceName}\n进度已保存。网络正常的话，可以换一个书源试试。" else "这个音频文件打不开，可能已经移动、删除，或者格式不支持。")
        if (web) b.setNeutralButton("换源") { _, _ -> findViewById<View>(R.id.source).performClick() }
        b.show()
    }

    private fun toc() {
        val current = now()
        val kept = (book as? WebBook)?.kept().orEmpty()
        val rows = object : ArrayAdapter<String>(this, R.layout.item_chapter, book.chapters.map { it.title }) {
            override fun getView(i: Int, v: View?, parent: ViewGroup) = (super.getView(i, v, parent) as TextView).apply {
                setTextColor(getColor(if (i == current) R.color.brand else R.color.ink))
                if (i in kept) append(android.text.SpannableString("  已下载").apply { setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.dim)), 0, length, 0); setSpan(android.text.style.RelativeSizeSpan(0.8f), 0, length, 0) })
            }
        }
        AlertDialog.Builder(this).setTitle("目录 · 共 ${book.chapters.size} 集").setAdapter(rows) { _, i -> start(i, 0) }.setNegativeButton("关闭", null).show().listView.apply { isFastScrollEnabled = true; setSelection((current - 3).coerceAtLeast(0)) }
    }

    private fun speed() {
        val all = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
        AlertDialog.Builder(this).setTitle("播放速度").setSingleChoiceItems(all.map { "${label(it)} 倍" }.toTypedArray(), all.indexOfFirst { it == prefs.audioSpeed }) { d, i -> prefs.audioSpeed = all[i]; Listening.speedChanged(); onListeningChanged(); d.dismiss() }.setNegativeButton("取消", null).show()
    }
    private fun label(f: Float) = "%.2f".format(f).trimEnd('0').trimEnd('.')

    private fun timer() {
        if (!on) { toast("先开始播放，再设置定时"); return }
        val minutes = listOf(0, 15, 30, 60, 90)
        AlertDialog.Builder(this).setTitle("定时关闭").setSingleChoiceItems((minutes.map { if (it == 0) "不限" else "$it 分钟" } + "自定义").toTypedArray(), minutes.indexOf(Listening.timerMinutes).let { if (it < 0) minutes.size else it }) { d, i ->
            d.dismiss()
            if (i < minutes.size) Listening.setTimer(minutes[i]) else pickMinutes { Listening.setTimer(it) }
        }.setNegativeButton("取消", null).show()
    }

    override fun onDestroy() { super.onDestroy(); switcher?.close(); main.removeCallbacksAndMessages(null) }

    companion object {
        fun intent(c: Context, id: String, play: Boolean = false): Intent = Intent(c, AudioActivity::class.java).putExtra("book", id).putExtra("play", play)
        internal fun clock(ms: Int): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60) }
    }
}
