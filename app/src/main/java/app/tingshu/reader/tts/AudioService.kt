package app.tingshu.reader.tts

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import app.tingshu.reader.data.AudioBook
import app.tingshu.reader.data.Book
import app.tingshu.reader.data.Prefs
import app.tingshu.reader.data.Track
import app.tingshu.reader.web.Http
import app.tingshu.reader.web.RuleException
import app.tingshu.reader.web.WebBook
import java.util.concurrent.Executors

/** 播放有声书的前台服务，锁屏和切到后台时继续播 */
class AudioService : ListenService("集") {
    private val prefs by lazy { Prefs.get(this) }
    private val net = Executors.newSingleThreadExecutor()
    private val wifi by lazy { @Suppress("DEPRECATION") applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tingshu:audio")?.apply { setReferenceCounted(false) } }

    override var book: Book? = null
    override var chapter = 0
    override val loaded get() = book != null
    private var player: MediaPlayer? = null
    private var ready = false
    private var remote = false
    /** 这一集从哪里开始放；没准备好时也是当前位置 */
    private var at = 0
    /** 每次换一集或重新取都加一，用来丢弃旧播放器迟到的回调 */
    @Volatile private var gen = 0
    /** 正在取网址或准备播放器 */
    private var loading = false
    private var buffering = false
    private var tries = 0
    /** 上一次还没到头就说放完了的位置 */
    private var early = -1
    /** 播放位置上一次变化的时间 */
    private var moved = 0L
    private var played = 0
    /** 这一集已经放出过声音 */
    private var heard = false
    /** 正在取网址或下载的任务，以及播放器从什么时候开始连接 */
    private var task: java.util.concurrent.Future<*>? = null
    private var since = 0L
    /** 上一次失败的原因 */
    private var why = ""
    private var ticks = 0

    override val position: Long get() = at.toLong()
    override val length: Long get() = Listening.duration.toLong()
    override val speed: Float get() = prefs.audioSpeed
    override val waiting get() = loading || buffering
    override val extra get() = "$length/$speed/$seeks"
    private var seeks = 0

    override fun open(i: Intent) {
        val id = i.getStringExtra("book")!!
        val ch = i.getIntExtra("chapter", 0)
        val from = i.getIntExtra("offset", 0)
        halt() // 先记下上一本听到哪里
        release()
        book = null; chapter = ch; at = from; tries = 0; early = -1; played = 0; heard = false; why = ""
        wantPlay = true
        loading = true
        Listening.audio(0, 0, true)
        Listening.update(id, true, ch, 0, 0)
        val g = ++gen
        io.execute {
            val b = store.open(id)
            main.post {
                if (g != gen || closed) return@post
                if (b == null || ch !in b.chapters.indices) { Listening.fail(Listening.Error.FAILED); shutdown(); return@post }
                book = b; loading = false
                if (wantPlay) play() else publish() // 取到之前用户可能已经按了暂停
            }
        }
    }

    override fun play() { if (!wantPlay) { tries = 0; why = "" }; super.play() }

    override fun begin() {
        if (loading) return
        val p = player
        if (p == null || !ready) { load(); return }
        keepAwake()
        if (remote) wifi?.acquire()
        runCatching { p.start() }.onFailure { broken(); return }
        applySpeed()
        moved = SystemClock.elapsedRealtime()
        main.removeCallbacks(ticker); main.postDelayed(ticker, 1_000)
        publish()
    }

    /** 取这一集的网址，准备好以后从 [at] 开始放 */
    private fun load(wait: Long = 0) {
        release()
        val b = book ?: return
        val i = chapter
        val g = gen
        val attempt = if (heard) 0 else tries.coerceAtMost(2)
        loading = true
        Listening.note = when (attempt) { 0 -> if (b.meta.web) "正在取音频…" else "正在加载…"; 1 -> "没放出来，正在换办法…"; else -> "正在下载这一集，下完就放…" }
        keepAwake()
        publish()
        main.removeCallbacks(ticker); main.postDelayed(ticker, 1_000)
        main.postDelayed({
            if (g == gen && !closed) task = io.submit {
                val t = runCatching { (b as AudioBook).track(i, attempt) { g != gen || closed } }
                main.post { if (g == gen && !closed) t.onSuccess { prepare(it, g) }.onFailure { broken(it) } }
            }
        }, wait)
    }

    private fun prepare(t: Track, g: Int) {
        remote = t.remote
        since = SystemClock.elapsedRealtime()
        if (remote) { Listening.note = "正在连接音频服务器…"; publish() }
        val p = MediaPlayer()
        player = p
        fun on(block: () -> Unit) { if (g == gen && player === p && !closed) block() }
        p.setAudioAttributes(ATTRS)
        p.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
        p.setOnPreparedListener {
            on {
                ready = true; loading = false; buffering = false
                val d = runCatching { p.duration }.getOrDefault(0).coerceAtLeast(0)
                if (at > 0 && (d == 0 || at < d - 1_000)) p.seekTo(at.toLong(), MediaPlayer.SEEK_CLOSEST) else at = 0
                Listening.audio(at, d, false)
                if (wantPlay) begin() else publish()
            }
        }
        p.setOnInfoListener { _, what, _ ->
            on {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) buffering = true
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END || what == MediaPlayer.MEDIA_INFO_AUDIO_NOT_PLAYING) buffering = false
                publish()
            }
            false
        }
        p.setOnCompletionListener { on { completed() } }
        p.setOnErrorListener { _, what, extra -> on { broken(RuntimeException("手机的播放器放不了这个音频（$what, $extra）")) }; true }
        runCatching {
            if (t.remote) p.setDataSource(this, t.uri, t.headers) else p.setDataSource(this, t.uri)
            p.prepareAsync()
        }.onFailure { broken(it) }
    }

    private fun completed() {
        val d = Listening.duration
        // 网络断开时，有的手机会当作放完了。从停下的地方再取一次；还是停在这里，就是真的放完了
        if (remote && d > 0 && at < d - 15_000 && (early < 0 || at > early + 5_000)) { early = at; load(); return }
        move(chapter + 1)
    }

    /** 播不下去了：过一会儿重新取网址，从原来的位置接着放。网址常常过一阵就失效，所以每次都重新取 */
    private fun broken(e: Throwable? = null) {
        release()
        val b = book ?: return
        if (!b.meta.web) { stuck(Listening.Error.FAILED); return }
        if (e != null) why = if (e.javaClass == RuntimeException::class.java) e.message.orEmpty() else Http.reason(e)
        // 一次都没放出来过的，换三种办法都不行就不再等
        if (++tries > (if (heard) WAITS.size else 2) || e is RuleException) { stuck(Listening.Error.NETWORK, why); return }
        if (wantPlay) load(WAITS[tries - 1]) else publish()
    }

    /** 停在这里，再按播放会重新取 */
    private fun stuck(e: Listening.Error, why: String? = null) { Listening.reason = why.orEmpty(); pause(); Listening.fail(e) }

    /** 每秒一次：记位置和进度，发现卡住就重来 */
    private val ticker = object : Runnable {
        override fun run() {
            if (!wantPlay || closed) return
            if (Listening.timerExpired) { shutdown(); return }
            main.postDelayed(this, 1_000)
            keepAwake()
            val p = player
            if (p == null || !ready) {
                // 有的服务器接了连接却一直不给数据，播放器自己不会放弃
                if (p != null && book is WebBook && SystemClock.elapsedRealtime() - since > SILENT_MS) broken(java.io.IOException("音频服务器没有响应"))
                return
            }
            val now = runCatching { p.currentPosition }.getOrDefault(at)
            if (now != at) {
                // 不能刚放出声音就清零，有的网址每次都只放几秒就断
                if (++played % 30 == 0) { tries = 0; if (played == 30) ahead() }
                at = now; heard = true; moved = SystemClock.elapsedRealtime()
                if (buffering) { buffering = false; publish() }
                Listening.audio(at, Listening.duration, waiting)
                if (++ticks % 10 == 0) save()
            } else if (SystemClock.elapsedRealtime() - moved > STUCK_MS) broken()
        }
    }

    /** 先把下一集下载好，网络一时不好也接得上 */
    private fun ahead() {
        val b = book as? WebBook ?: return
        val i = chapter + 1
        if (i < b.chapters.size) net.execute { runCatching { b.download(i, false) { closed || chapter != i - 1 } } }
    }

    private fun move(to: Int) {
        val b = book ?: return
        if (to >= b.chapters.size) { release(); at = Listening.duration; save(); shutdown(); return } // 全书放完
        chapter = to.coerceAtLeast(0); at = 0
        tries = 0; early = -1; played = 0; heard = false; why = ""
        gen++
        Listening.audio(0, 0, wantPlay)
        if (wantPlay) { loading = false; load() } else { release(); publish() }
    }

    override fun skip(delta: Int) { if (book != null) { if (chapter + delta < (book?.chapters?.size ?: 0)) move(chapter + delta) } }

    override fun seek(ms: Long) {
        val d = Listening.duration
        at = ms.coerceIn(0, if (d > 0) maxOf(0, d - 500).toLong() else Long.MAX_VALUE).toInt()
        early = -1; seeks++
        if (ready) { runCatching { player!!.seekTo(at.toLong(), MediaPlayer.SEEK_CLOSEST) }; moved = SystemClock.elapsedRealtime() }
        Listening.audio(at, d, waiting)
        publish()
    }
    override fun jump(ms: Long) { if (book != null) seek(at + ms) }

    fun applySpeed() {
        val p = player ?: return
        // 设速度会让暂停着的播放器开始放，所以只在播放时设
        if (ready && wantPlay) runCatching { if (p.playbackParams.speed != prefs.audioSpeed) p.playbackParams = p.playbackParams.setSpeed(prefs.audioSpeed) }
        publish()
    }

    override fun halt() {
        main.removeCallbacks(ticker)
        val p = player
        if (p != null && ready) { runCatching { at = p.currentPosition; p.pause() }; save() }
        else if (p != null || loading && book != null) release() // 还没准备好就暂停：再按播放时重新取
        if (wifi?.isHeld == true) wifi!!.release()
    }

    private fun release() {
        gen++
        task?.cancel(true); task = null
        ready = false; loading = false; buffering = false
        player?.let { p -> player = null; runCatching { p.setOnCompletionListener(null); p.setOnErrorListener(null); p.release() } }
    }

    private fun save() { val b = book ?: return; store.saveProgress(b.meta.id, chapter, at, b.percent(chapter, if (length > 0) at / length.toFloat() else 0f)) }

    override fun publish() {
        val b = book
        if (b != null) {
            Listening.bookTitle = b.meta.title
            Listening.chapterTitle = b.chapters[chapter].title
            Listening.audio(at, Listening.duration, wantPlay && waiting)
            Listening.update(b.meta.id, wantPlay, chapter, 0, 0)
            save()
        } else Listening.bookId?.let { Listening.update(it, wantPlay, chapter, 0, 0) }
        notifyState()
    }

    override fun onDestroy() {
        super.onDestroy()
        release()
        net.shutdownNow()
        if (wifi?.isHeld == true) wifi!!.release()
        val app: Context = applicationContext
        Thread { WebBook.trim(app) }.start()
    }

    private companion object {
        private val WAITS = longArrayOf(0, 3_000, 10_000, 30_000)
        private const val STUCK_MS = 30_000L
        private const val SILENT_MS = 25_000L
    }
}
