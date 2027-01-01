package app.tingshu.reader.tts

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.*
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import app.tingshu.reader.R
import app.tingshu.reader.core.ChapterText
import app.tingshu.reader.core.SentenceSplitter
import app.tingshu.reader.data.*
import app.tingshu.reader.ui.ReaderActivity
import app.tingshu.reader.voice.VoiceService
import java.util.Locale
import java.util.concurrent.Executors

/** 用 Android 系统 TTS 逐句朗读的前台服务，锁屏和切到后台时继续读。 */
class TtsService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val prefs by lazy { Prefs.get(this) }
    private val store by lazy { BookStore.get(this) }
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private lateinit var session: MediaSession
    private lateinit var wake: PowerManager.WakeLock

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsEngine = ""
    private var ttsToken = 0

    private var book: Book? = null
    private var text: ChapterText? = null
    private var chapter = 0
    private var sentence = 0
    private var queued = 0
    private var wantPlay = false
    /** 每次重新开始朗读都加一，用来丢弃旧队列迟到的回调 */
    private var gen = 0
    @Volatile private var loadGen = 0
    private var errors = 0
    /** 上一次出错时读到哪一句；同一句再出错就跳过它 */
    private var badAt = -1 to -1
    /** 用户选的声音坏了，暂时顶替的引擎 */
    private var spare: String? = null
    @Volatile private var lastEvent = 0L
    /** 让给电话等声音而暂停的，不是用户按的暂停，之后要自己接着读 */
    private var yielded = false
    private var calm = 0
    private var waitUntil = 0L
    @Volatile private var closed = false

    private val focus by lazy {
        // 通知声、弹窗声来时也会要求让出声音，这些一律不停。只有电话、闹钟、录音这些才暂停
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(ATTRS)
            .setOnAudioFocusChangeListener({ change ->
                main.removeCallbacks(listenAround)
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> if (yielded) play()
                    // 别的应用开始放歌、放视频。如果只是响一下，停了就接着读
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "听书", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tingshu:tts").apply { setReferenceCounted(false) }
        session = MediaSession(this, "tingshu").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = shutdown()
                override fun onCustomAction(action: String, extras: Bundle?) { if (action == STOP) shutdown() }
                override fun onSkipToNext() = skip(1)
                override fun onSkipToPrevious() = skip(-1)
            }, main)
            isActive = true
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED) else registerReceiver(noisy, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService 之后必须立刻进入前台，否则系统会杀掉应用
        foreground()
        when (intent?.action) {
            PLAY -> open(intent.getStringExtra("book")!!, intent.getIntExtra("chapter", 0), intent.getIntExtra("offset", 0), intent.getIntExtra("limit", Int.MAX_VALUE))
            TOGGLE -> toggle()
            NEXT -> skip(1)
            PREV -> skip(-1)
            else -> shutdown()
        }
        if (book == null && intent?.action != PLAY) shutdown()
        return START_NOT_STICKY
    }

    // ---- 控制 ----

    private fun open(id: String, ch: Int, offset: Int, limit: Int) {
        halt()
        wantPlay = true
        spare = null
        Listening.update(id, true, ch, offset, offset)
        val g = ++loadGen
        io.execute {
            val b = book?.takeIf { it.meta.id == id } ?: store.open(id)
            val t = b?.let { read(it, ch) { g == loadGen && !closed } }
            main.post {
                if (g != loadGen || closed) return@post
                if (b == null || t == null) { Listening.fail(if (b?.meta?.web == true) Listening.Error.NETWORK else Listening.Error.FAILED); shutdown(); return@post }
                book = b; text = t; chapter = ch
                b.ahead(ch + 1)
                sentence = t.sentenceFrom(offset, limit)
                publish()
                if (wantPlay) play()
            }
        }
    }

    fun forget() { halt(); loadGen++; book = null; text = null }

    fun toggle() = if (wantPlay) pause() else play()

    fun play() {
        if (closed) return
        wantPlay = true
        yielded = false
        main.removeCallbacks(listenAround)
        errors = 0
        if (book == null || text == null) return
        if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) { pause(); return } // 正在通话
        publish() // 引擎可能还在启动，先让界面显示为播放中
        startSpeaking()
    }

    fun pause() {
        wantPlay = false
        yielded = false
        halt()
        Silence.stop()
        if (wake.isHeld) wake.release()
        publish()
    }

    fun skip(delta: Int) {
        val t = text ?: return
        when (val target = sentence + delta) {
            in t.sentences.indices -> { sentence = target; restart() }
            else -> loadChapter(chapter + delta, last = delta < 0)
        }
    }

    fun reload() { spare = null; errors = 0; if (wantPlay && text != null) startSpeaking() }

    private fun restart() { publish(); if (wantPlay) startSpeaking() }

    fun shutdown() {
        if (closed) return
        closed = true
        wantPlay = false
        halt()
        Listening.setTimerState(0)
        Listening.update(null, false)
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

    // ---- 朗读 ----

    /**
     * 引擎进程崩溃或被系统回收时不会有任何回调，朗读会静默卡住。
     * 所以定期检查：该出声却没动静，就重新连接引擎，从当前句继续。
     */
    private fun watch() {
        lastEvent = SystemClock.uptimeMillis()
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, WATCH_MS)
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!wantPlay || closed) return
            main.postDelayed(this, WATCH_MS)
            val quiet = SystemClock.uptimeMillis() - lastEvent
            val engine = tts
            when {
                text == null || engine == null -> Unit
                !ttsReady -> if (quiet > 20_000) recover(Listening.Error.NO_ENGINE)
                // 正常播放时不断有回调。引擎说自己在读，却一直没有动静，是卡死了；它的进程不结束，重连也没有用
                quiet > STUCK_MS -> { if (ttsEngine == packageName) VoiceService.kill(this@TtsService); recover(Listening.Error.FAILED) }
                quiet > 5_000 && !engine.isSpeaking -> recover(Listening.Error.FAILED)
            }
        }
    }

    /**
     * 引擎没反应或出错：先重连；还停在同一句就跳过它；再不行就换手机上别的引擎接着读，
     * 不能让人睡前听着听着没声音了。都不行才停下来报告。
     */
    private fun recover(e: Listening.Error) {
        dropTts()
        val at = chapter to sentence
        val again = at == badAt
        badAt = at
        errors++
        if (e == Listening.Error.NO_ENGINE || errors > 3) {
            val other = if (spare == null) another() else null
            if (other == null) { pause(); Listening.fail(e); return }
            spare = other
            errors = 0
            Toast.makeText(this, "选的声音没有反应，先换成手机上的另一个声音接着读", Toast.LENGTH_LONG).show()
        } else if (again && sentence < text!!.sentences.size - 1) { sentence++; badAt = -1 to -1 }
        startSpeaking()
    }

    /** 手机上除了正在用的和本应用自带的以外，还有哪个引擎 */
    private fun another(): String? {
        val all = packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).map { it.serviceInfo.packageName }
        val main = Settings.Secure.getString(contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
        return (listOfNotNull(main) + all).firstOrNull { it in all && it != packageName && it != ttsEngine.ifEmpty { main } }
    }

    private fun dropTts() { ttsToken++; tts?.shutdown(); tts = null; ttsReady = false }

    /** 熄屏后保持 CPU 运行；每句续期，万一服务异常也会自动释放 */
    private fun keepAwake() = wake.acquire(10 * 60_000L)

    private fun halt() {
        gen++
        tts?.stop()
    }

    private fun startSpeaking() {
        if (!ensureTts()) return
        val engine = tts ?: return
        gen++
        engine.stop()
        engine.setSpeechRate(prefs.rate)
        engine.setPitch(prefs.pitch)
        engine.setAudioAttributes(ATTRS)
        if (!selectVoice(engine)) { pause(); Listening.fail(Listening.Error.NO_VOICE); return }
        queued = sentence
        watch()
        keepAwake()
        Silence.start()
        publish()
        if (text!!.sentences.isEmpty()) loadChapter(chapter + 1) else fill()
    }

    /** 引擎就绪返回 true；否则开始初始化，完成后自动继续。 */
    private fun ensureTts(): Boolean {
        val want = spare ?: choice.engine
        if (tts != null && ttsEngine == want) { if (!ttsReady) watch(); return ttsReady }
        tts?.shutdown()
        ttsReady = false
        ttsEngine = want
        val token = ++ttsToken
        watch()
        // 某些引擎会在构造函数返回之前回调，所以一律转到主线程队列里处理
        tts = TextToSpeech(this, { status ->
            main.post {
                if (token != ttsToken || closed) return@post
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.setOnUtteranceProgressListener(progress)
                    if (wantPlay && text != null) startSpeaking()
                } else if (wantPlay && text != null) recover(Listening.Error.NO_ENGINE)
                else { dropTts(); pause(); Listening.fail(Listening.Error.NO_ENGINE) }
            }
        }, ttsEngine.ifEmpty { null })
        return false
    }

    private val choice get() = prefs.voices(book?.meta?.english == true)

    private fun selectVoice(t: TextToSpeech): Boolean {
        val choice = choice
        if (choice.voice.isNotEmpty() && spare == null) {
            val v = runCatching { t.voices }.getOrNull()?.firstOrNull { it.name == choice.voice }
            if (v != null && t.setVoice(v) == TextToSpeech.SUCCESS) return true
        }
        return locales(choice.english).any { t.setLanguage(it) >= TextToSpeech.LANG_AVAILABLE } || choice.anyLanguage
    }

    /** 提前排几句，句子之间才不会有明显停顿 */
    private fun fill() {
        val t = text ?: return
        val engine = tts ?: return
        while (queued < t.sentences.size && queued <= sentence + 2) {
            val s = SentenceSplitter.speakable(t.text, t.sentences[queued])
            if (engine.speak(s, TextToSpeech.QUEUE_ADD, ahead(t, queued + 1), "$gen/$queued") != TextToSpeech.SUCCESS) {
                recover(Listening.Error.FAILED) // 引擎进程被系统回收时会走到这里
                return
            }
            queued++
        }
    }

    /** 离线人声靠它提前合成后面两句；其他引擎会忽略这个参数 */
    private fun ahead(t: ChapterText, i: Int): Bundle? =
        if (ttsEngine != packageName || errors > 0) null else t.sentences.subList(minOf(i, t.sentences.size), minOf(i + 2, t.sentences.size)).ifEmpty { null }?.let { l -> Bundle().apply { putString(VoiceService.NEXT, l.joinToString("\n") { SentenceSplitter.speakable(t.text, it) }) } }

    private val progress = object : UtteranceProgressListener() {
        private fun on(id: String?, block: (Int) -> Unit) {
            val (g, i) = id?.split("/")?.map { it.toInt() } ?: return
            main.post { if (g == gen && wantPlay && !closed) { lastEvent = SystemClock.uptimeMillis(); block(i) } }
        }

        override fun onStart(id: String?) = on(id) {
            sentence = it
            keepAwake()
            publish()
            fill()
        }

        override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) = on(id) {
            val s = text?.sentences?.getOrNull(it) ?: return@on
            Listening.update(book?.meta?.id, true, chapter, s.start, s.end, s.start + start)
        }

        override fun onBeginSynthesis(id: String?, rate: Int, format: Int, channels: Int) { lastEvent = SystemClock.uptimeMillis() }
        override fun onAudioAvailable(id: String?, audio: ByteArray?) { lastEvent = SystemClock.uptimeMillis() }

        override fun onDone(id: String?) = on(id) { errors = 0; badAt = -1 to -1; finished(it) }

        @Deprecated("Deprecated in Java")
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onError(id: String?) = onError(id, TextToSpeech.ERROR)

        override fun onError(id: String?, code: Int) = on(id) {
            if (++errors >= 3) recover(Listening.Error.FAILED) else finished(it)
        }
    }

    private fun finished(i: Int) {
        // Handler 的计时在 CPU 休眠时会变慢，所以每句再按真实时间核对一次
        if (Listening.timerExpired) { shutdown(); return }
        if (i >= text!!.sentences.size - 1) {
            loadChapter(chapter + 1)
        } else {
            sentence = maxOf(sentence, i + 1)
            fill()
        }
    }

    /** 联网的书偶尔断网，隔一会儿重试几次再放弃 */
    private fun read(b: Book, index: Int, wanted: () -> Boolean): ChapterText? {
        for (wait in longArrayOf(0, 3_000, 10_000, 30_000)) {
            if (wait > 0 && !b.meta.web) return null
            val until = SystemClock.elapsedRealtime() + wait
            do { if (!wanted()) return null; if (wait > 0) Thread.sleep(300) } while (SystemClock.elapsedRealtime() < until)
            runCatching { b.load(index) }.onSuccess { return it }
        }
        return null
    }

    private fun loadChapter(index: Int, last: Boolean = false) {
        val b = book ?: return
        if (index < 0) { sentence = 0; restart(); return }
        if (index >= b.chapters.size) { shutdown(); return } // 全书读完
        halt()
        val g = ++loadGen
        io.execute {
            val t = read(b, index) { g == loadGen && !closed }
            main.post {
                if (g != loadGen || closed) return@post
                if (t == null) { Listening.fail(if (b.meta.web) Listening.Error.NETWORK else Listening.Error.FAILED); shutdown(); return@post }
                chapter = index; text = t
                b.ahead(index + 1)
                sentence = if (last) (t.sentences.size - 1).coerceAtLeast(0) else 0
                restart()
            }
        }
    }

    // ---- 状态、通知 ----

    private fun publish() {
        val b = book
        val t = text
        if (b != null && t != null) {
            val s = t.sentences.getOrNull(sentence)
            Listening.bookTitle = b.meta.title
            Listening.chapterTitle = b.chapters[chapter].title
            Listening.update(b.meta.id, wantPlay, chapter, s?.start ?: 0, s?.end ?: 0)
            store.saveProgress(b.meta.id, chapter, s?.start ?: 0, b.percent(chapter, (s?.start ?: 0) / t.text.length.coerceAtLeast(1).toFloat()))
        }
        notifyState()
    }

    private var shown = ""

    private fun notifyState() {
        val key = "${book?.meta?.id}/$chapter/$wantPlay"
        if (key == shown || closed) return // 每句都刷新通知会被系统限流
        shown = key
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, book?.chapters?.getOrNull(chapter)?.title ?: "听书")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, book?.meta?.title ?: "").build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP
                )
                // Android 13 起，播放卡片只显示这里声明的按钮，不再看通知里的 action
                .addCustomAction(STOP, "退出听书", R.drawable.ic_close)
                .setState(if (wantPlay) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build()
        )
        foreground()
    }

    private fun foreground() {
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIFICATION, n)
    }

    private fun notification(): Notification {
        fun action(icon: Int, title: String, act: String) = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, icon), title,
            PendingIntent.getForegroundService(this, act.hashCode(), Intent(this, TtsService::class.java).setAction(act), PendingIntent.FLAG_IMMUTABLE)
        ).build()
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_headphones)
            .setContentTitle(book?.chapters?.getOrNull(chapter)?.title ?: "正在准备朗读…")
            .setContentText(book?.meta?.title ?: "")
            .setOngoing(true).setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(R.drawable.ic_prev, "上一句", PREV))
            .addAction(if (wantPlay) action(R.drawable.ic_pause, "暂停", TOGGLE) else action(R.drawable.ic_play, "继续", TOGGLE))
            .addAction(action(R.drawable.ic_next, "下一句", NEXT))
            .addAction(action(R.drawable.ic_close, "退出", STOP))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(1, 2, 3))
        (book?.meta?.id ?: Listening.bookId)?.let {
            b.setContentIntent(PendingIntent.getActivity(this, 0, ReaderActivity.intent(this, it).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    override fun onDestroy() {
        closed = true
        instance = null
        main.removeCallbacksAndMessages(null)
        if (Listening.active) Listening.update(null, false)
        tts?.shutdown()
        Silence.stop()
        audio.abandonAudioFocusRequest(focus)
        unregisterReceiver(noisy)
        session.release()
        if (wake.isHeld) wake.release()
        io.shutdown()
        super.onDestroy()
    }

    /**
     * TTS 的声音由引擎进程播放，系统因此不认为本应用在放音频，耳机按键会发给别的应用。
     * 朗读期间循环播放一段无声音频来解决。
     */
    private object Silence {
        private var track: AudioTrack? = null
        fun start() {
            if (track != null) return
            track = runCatching {
                val frames = 8000
                AudioTrack.Builder().setAudioAttributes(ATTRS)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(8000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(frames * 2).build()
                    .apply { write(ShortArray(frames), 0, frames); setLoopPoints(0, frames, -1); play() }
            }.getOrNull()
        }
        fun stop() {
            runCatching { track?.stop(); track?.release() }
            track = null
        }
    }

    companion object {
        fun locales(english: Boolean): List<Locale> = if (english) listOf(Locale.US, Locale.UK, Locale.ENGLISH) else listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE)
        const val PLAY = "play"
        const val TOGGLE = "toggle"
        const val NEXT = "next"
        const val PREV = "prev"
        const val STOP = "stop"
        private const val CHANNEL = "tts"
        private const val NOTIFICATION = 1
        /** 别的应用的声音在这么久以内停下，就接着读 */
        private const val SHORT_SOUND = 30_000L
        private const val CALL = 3 * 3600_000L
        private val YIELD = intArrayOf(AudioAttributes.USAGE_ALARM, AudioAttributes.USAGE_NOTIFICATION_RINGTONE, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
        private const val STUCK_MS = 40_000L
        private const val WATCH_MS = 3_000L
        private val ATTRS: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        var instance: TtsService? = null
            private set
    }
}
