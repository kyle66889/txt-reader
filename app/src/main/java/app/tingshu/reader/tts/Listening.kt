package app.tingshu.reader.tts

import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** 朗读状态，界面和服务共用；只在主线程读写。 */
object Listening {
    enum class Error { NO_ENGINE, NO_CHINESE, FAILED, NETWORK }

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

    /** 定时关闭：到点时刻（elapsedRealtime），0 为未设；或读完本章停止 */
    var timerAt = 0L
        private set
    var timerMinutes = 0
        private set
    var stopAtChapterEnd = false
        private set

    val active get() = bookId != null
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

    internal fun fail(e: Error) = listeners.toList().forEach { it.onListeningError(e) }
    internal fun setTimerState(minutes: Int, chapterEnd: Boolean) {
        timerMinutes = minutes
        timerAt = if (minutes > 0) SystemClock.elapsedRealtime() + minutes * 60_000L else 0
        stopAtChapterEnd = chapterEnd
        notifyChanged()
    }
    private fun notifyChanged() = listeners.toList().forEach { it.onListeningChanged() }

    // ---- 控制命令 ----

    fun play(c: Context, bookId: String, chapter: Int, offset: Int, limit: Int = Int.MAX_VALUE) {
        c.startForegroundService(
            Intent(c, TtsService::class.java).setAction(TtsService.PLAY)
                .putExtra("book", bookId).putExtra("chapter", chapter).putExtra("offset", offset).putExtra("limit", limit)
        )
    }

    /** 换源以后内容变了，重新打开这本书 */
    fun reopen(c: Context, bookId: String, chapter: Int, offset: Int) { TtsService.instance?.forget(); play(c, bookId, chapter, offset) }

    fun toggle() { TtsService.instance?.toggle() }
    fun next() { TtsService.instance?.skip(1) }
    fun previous() { TtsService.instance?.skip(-1) }
    fun stop() { TtsService.instance?.shutdown() }
    /** 语速、音调、声音或引擎变了，从当前句重新读 */
    fun settingsChanged() { TtsService.instance?.reload() }

    fun setTimer(minutes: Int) { TtsService.instance?.setTimer(minutes) }
    fun setStopAtChapterEnd() { TtsService.instance?.setTimer(-1) }
}
