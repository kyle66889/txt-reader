package app.tingshu.reader.tts

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.*
import app.tingshu.reader.R
import app.tingshu.reader.data.Book
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.ui.bookIntent
import java.util.concurrent.Executors

/**
 * 在后台出声的前台服务：朗读和有声书共用的部分——让声音给电话、耳机按键、通知栏、定时关闭。
 * 同一时间只有一个在播，后开的会让先开的退出。[unit] 是上一个、下一个按钮的单位。
 */
abstract class ListenService(private val unit: String) : Service() {
    protected val main = Handler(Looper.getMainLooper())
    protected val io = Executors.newSingleThreadExecutor()!!
    protected val store by lazy { BookStore.get(this) }
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private lateinit var session: MediaSession
    private lateinit var wake: PowerManager.WakeLock

    protected var wantPlay = false
    @Volatile protected var closed = false
    /** 让给电话等声音而暂停的，不是用户按的暂停，之后要自己接着放 */
    private var yielded = false
    private var calm = 0
    private var waitUntil = 0L

    protected abstract val book: Book?
    protected abstract val chapter: Int
    /** 内容已经取到，可以出声 */
    protected abstract val loaded: Boolean
    protected abstract fun open(i: Intent)
    /** 开始出声 */
    protected abstract fun begin()
    /** 马上停下声音 */
    protected abstract fun halt()
    protected open fun silence() = Unit
    abstract fun skip(delta: Int)
    /** 更新 [Listening]、进度和通知栏 */
    protected abstract fun publish()

    // ---- 和别的声音相处 ----

    private val focus by lazy {
        // 通知声、弹窗声来时也会要求让出声音，这些一律不停。只有电话、闹钟、录音这些才暂停
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(ATTRS)
            .setOnAudioFocusChangeListener({ change ->
                main.removeCallbacks(listenAround)
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> if (yielded) play()
                    // 别的应用开始放歌、放视频。如果只是响一下，停了就接着放
                    AudioManager.AUDIOFOCUS_LOSS -> if (wantPlay) { yielded(SHORT_SOUND); main.postDelayed(listenAround, 1_000) }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (wantPlay) listenAround.run()
                }
            }, main).build()
    }

    private fun yielded(wait: Long) { pause(); yielded = true; calm = 0; waitUntil = SystemClock.elapsedRealtime() + wait; wake.acquire(minOf(wait, 10 * 60_000L)) }

    /**
     * 别的应用要了声音之后，隔一会儿看一次：铃声可能晚一点才响，所以不能只看一次；
     * 有的应用用完不归还，所以也不能只等系统通知。
     */
    private val listenAround = object : Runnable {
        override fun run() {
            if (closed || !wantPlay && !yielded) return
            val busy = important()
            when {
                wantPlay -> if (busy) yielded(CALL)
                busy || audio.isMusicActive -> calm = 0
                ++calm >= 2 -> { play(); return }
            }
            if (yielded && SystemClock.elapsedRealtime() > waitUntil) { yielded = false; if (wake.isHeld) wake.release(); return }
            main.postDelayed(this, if (wantPlay) 400 else 800)
        }
    }

    /** 来电、语音通话、闹钟、录音 */
    private fun important(): Boolean =
        audio.mode in intArrayOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION) ||
            runCatching { audio.activePlaybackConfigurations.any { it.audioAttributes.usage in YIELD } || audio.activeRecordingConfigurations.any { it.clientAudioSource in 0..7 } }.getOrDefault(false)

    /** 拔掉耳机时暂停，避免突然外放 */
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (wantPlay || yielded) pause() }
    }

    // ---- 生命周期 ----

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        current?.takeIf { it !== this }?.shutdown()
        current = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "听书", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tingshu:listen").apply { setReferenceCounted(false) }
        session = MediaSession(this, "tingshu").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = shutdown()
                override fun onCustomAction(action: String, extras: Bundle?) { if (action == STOP) shutdown() }
                override fun onSkipToNext() = skip(1)
                override fun onSkipToPrevious() = skip(-1)
                override fun onSeekTo(pos: Long) = seek(pos)
                override fun onFastForward() = jump(15_000)
                override fun onRewind() = jump(-15_000)
            }, main)
            isActive = true
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED) else registerReceiver(noisy, filter)
    }

    /** 有声书才有的：跳到某一毫秒，和往前往后跳 */
    open fun seek(ms: Long) = Unit
    open fun jump(ms: Long) = Unit

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService 之后必须立刻进入前台，否则系统会杀掉应用
        foreground()
        when (intent?.action) {
            PLAY -> open(intent)
            TOGGLE -> toggle()
            NEXT -> skip(1)
            PREV -> skip(-1)
            else -> shutdown()
        }
        if (book == null && intent?.action != PLAY) shutdown()
        return START_NOT_STICKY
    }

    fun toggle() = if (wantPlay) pause() else play()

    open fun play() {
        if (closed) return
        wantPlay = true
        yielded = false
        main.removeCallbacks(listenAround)
        if (!loaded) return
        if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) { pause(); return } // 正在通话
        publish() // 声音可能过一会儿才出来，先让界面显示为播放中
        begin()
    }

    fun pause() {
        wantPlay = false
        yielded = false
        halt()
        silence()
        if (wake.isHeld) wake.release()
        publish()
    }

    fun shutdown() {
        if (closed) return
        closed = true
        wantPlay = false
        halt()
        if (current === this) { Listening.setTimerState(0); Listening.update(null, false) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** minutes > 0 定时；0 取消 */
    fun setTimer(minutes: Int) {
        main.removeCallbacks(timer)
        if (minutes > 0) main.postDelayed(timer, minutes * 60_000L)
        Listening.setTimerState(minutes)
    }

    private val timer = Runnable { shutdown() }

    /** 熄屏后保持 CPU 运行；播放中不断续期，万一服务异常也会自动释放 */
    protected fun keepAwake() = wake.acquire(10 * 60_000L)

    override fun onDestroy() {
        closed = true
        if (current === this) { current = null; if (Listening.active) Listening.update(null, false) }
        main.removeCallbacksAndMessages(null)
        audio.abandonAudioFocusRequest(focus)
        unregisterReceiver(noisy)
        session.release()
        if (wake.isHeld) wake.release()
        io.shutdown()
        super.onDestroy()
    }

    // ---- 通知栏和锁屏 ----

    private var shown = ""

    /** 播放卡片上除了播放、暂停以外随时间变化的东西；变了才刷新，太频繁会被系统限流 */
    protected open val extra: String get() = ""
    protected open val position: Long get() = PlaybackState.PLAYBACK_POSITION_UNKNOWN
    protected open val length: Long get() = 0
    protected open val speed: Float get() = 1f
    protected open val waiting: Boolean get() = false

    protected fun notifyState() {
        val key = "${book?.meta?.id}/$chapter/$wantPlay/$waiting/$extra"
        if (key == shown || closed) return
        shown = key
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, book?.chapters?.getOrNull(chapter)?.title ?: "听书")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, book?.meta?.title ?: "")
                .apply { if (length > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, length) }.build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP or
                        (if (length > 0) PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND else 0)
                )
                // Android 13 起，播放卡片只显示这里声明的按钮，不再看通知里的 action
                .addCustomAction(STOP, "退出听书", R.drawable.ic_close)
                .setState(if (!wantPlay) PlaybackState.STATE_PAUSED else if (waiting) PlaybackState.STATE_BUFFERING else PlaybackState.STATE_PLAYING, position, speed).build()
        )
        foreground()
    }

    private fun foreground() {
        val n = notification()
        // 换播放方式时旧服务可能晚一点才退出，用不同的编号才不会把新的通知一起撤掉
        val id = if (this is TtsService) 1 else 2
        if (Build.VERSION.SDK_INT >= 29) startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(id, n)
    }

    private fun notification(): Notification {
        fun action(icon: Int, title: String, act: String) = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, icon), title,
            PendingIntent.getForegroundService(this, act.hashCode(), Intent(this, javaClass).setAction(act), PendingIntent.FLAG_IMMUTABLE)
        ).build()
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_headphones)
            .setContentTitle(book?.chapters?.getOrNull(chapter)?.title ?: "正在准备…")
            .setContentText(book?.meta?.title ?: "")
            .setOngoing(true).setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(R.drawable.ic_prev, "上一$unit", PREV))
            .addAction(if (wantPlay) action(R.drawable.ic_pause, "暂停", TOGGLE) else action(R.drawable.ic_play, "继续", TOGGLE))
            .addAction(action(R.drawable.ic_next, "下一$unit", NEXT))
            .addAction(action(R.drawable.ic_close, "退出", STOP))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(1, 2, 3))
        (book?.meta?.id ?: Listening.bookId)?.let {
            b.setContentIntent(PendingIntent.getActivity(this, 0, bookIntent(this, it, if (this is TtsService) app.tingshu.reader.web.Kind.NOVEL else app.tingshu.reader.web.Kind.AUDIO).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    companion object {
        const val PLAY = "play"
        const val TOGGLE = "toggle"
        const val NEXT = "next"
        const val PREV = "prev"
        const val STOP = "stop"
        private const val CHANNEL = "tts"
        /** 别的应用的声音在这么久以内停下，就接着放 */
        private const val SHORT_SOUND = 30_000L
        private const val CALL = 3 * 3600_000L
        private val YIELD = intArrayOf(AudioAttributes.USAGE_ALARM, AudioAttributes.USAGE_NOTIFICATION_RINGTONE, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
        val ATTRS: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        /** 正在用的那个服务 */
        var current: ListenService? = null
            private set
    }
}
