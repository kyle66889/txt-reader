package app.tingshu.reader.tts

import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** 朗读和有声书的播放状态，界面和服务共用；只在主线程读写。 */
object Listening {
    enum class Error { NO_ENGINE, NO_VOICE, FAILED, NETWORK }

    var bookId: String? = null
        private set
    var bookTitle = ""
        internal set
    var chapterTitle = ""
        internal set
    var playing = false
        private set
    var chapter = 0
        private set
    /** 正在读的句子，及引擎报告的当前字位置 */
    var start = 0
        private set
    var end = 0
        private set
    var word = 0
        private set

    /** 有声书放到第几毫秒、这一集多长（0 为不知道）、是不是在等网络 */
    var position = 0
        private set
    var duration = 0
        private set
    var waiting = false
        private set
    /** 等的时候在做什么 */
    var note = ""
        internal set
    /** 播不下去的原因，可能为空 */
    var reason = ""
        internal set

    /** 定时关闭：到点时刻（elapsedRealtime），0 为未设 */
    var timerAt = 0L
        private set
    var timerMinutes = 0
        private set

    val active get() = bookId != null
    /** 在放的是有声书，不是朗读 */
    val audio get() = ListenService.current is AudioService
    val timerExpired get() = timerAt != 0L && SystemClock.elapsedRealtime() >= timerAt
    val timerLeft get() = if (timerAt == 0L) 0L else (timerAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    interface Listener {
        fun onListeningChanged()
        fun onListeningError(e: Error) {}
    }

    private val listeners = LinkedHashSet<Listener>()
    fun add(l: Listener) { listeners.add(l) }
    fun remove(l: Listener) { listeners.remove(l) }

    internal fun update(bookId: String?, playing: Boolean, chapter: Int = this.chapter, start: Int = this.start, end: Int = this.end, word: Int = start) {
        this.bookId = bookId; this.playing = playing; this.chapter = chapter; this.start = start; this.end = end; this.word = word
        notifyChanged()
    }

    internal fun audio(position: Int, duration: Int, waiting: Boolean) {
        if (this.position == position && this.duration == duration && this.waiting == waiting) return
        this.position = position; this.duration = duration; this.waiting = waiting
        notifyChanged()
    }

    internal fun fail(e: Error) = listeners.toList().forEach { it.onListeningError(e) }
    internal fun setTimerState(minutes: Int) {
        timerMinutes = minutes
        timerAt = if (minutes > 0) SystemClock.elapsedRealtime() + minutes * 60_000L else 0
        notifyChanged()
    }
    private fun notifyChanged() = listeners.toList().forEach { it.onListeningChanged() }

    // ---- 控制命令 ----

    fun play(c: Context, bookId: String, chapter: Int, offset: Int, limit: Int = Int.MAX_VALUE) {
        c.startForegroundService(
            Intent(c, TtsService::class.java).setAction(ListenService.PLAY)
                .putExtra("book", bookId).putExtra("chapter", chapter).putExtra("offset", offset).putExtra("limit", limit)
        )
    }

    /** 播放有声书；[ms] 是从第几毫秒开始 */
    fun playAudio(c: Context, bookId: String, chapter: Int, ms: Int) {
        c.startForegroundService(Intent(c, AudioService::class.java).setAction(ListenService.PLAY).putExtra("book", bookId).putExtra("chapter", chapter).putExtra("offset", ms))
    }
    fun seek(ms: Int) { ListenService.current?.seek(ms.toLong()) }
    fun jump(ms: Int) { ListenService.current?.jump(ms.toLong()) }
    fun speedChanged() { (ListenService.current as? AudioService)?.applySpeed() }

    /** 换源以后内容变了，重新打开这本书 */
    fun reopen(c: Context, bookId: String, chapter: Int, offset: Int) { (ListenService.current as? TtsService)?.forget(); play(c, bookId, chapter, offset) }

    fun toggle() { ListenService.current?.toggle() }
    fun next() { ListenService.current?.skip(1) }
    fun previous() { ListenService.current?.skip(-1) }
    fun stop() { ListenService.current?.shutdown() }
    /** 语速、音调、声音或引擎变了，从当前句重新读 */
    fun settingsChanged() { (ListenService.current as? TtsService)?.reload() }

    fun setTimer(minutes: Int) { ListenService.current?.setTimer(minutes) }
}
