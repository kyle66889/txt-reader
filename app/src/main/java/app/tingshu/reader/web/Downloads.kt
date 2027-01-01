package app.tingshu.reader.web

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import app.tingshu.reader.R
import app.tingshu.reader.data.BookMeta
import app.tingshu.reader.data.BookStore
import app.tingshu.reader.ui.bookIntent
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/** 下载到本地的任务。一本一本地下，离开应用、息屏也继续；已经下载好的不再重复下 */
object Downloads {
    class Job(val book: BookMeta, val chapters: List<Int>) {
        /** 处理过的、成功的、失败的 */
        @Volatile var done = 0; internal set
        @Volatile var ok = 0; internal set
        @Volatile var bad = 0; internal set
        @Volatile var stop = false; internal set
        internal var why = ""
        val label get() = "$done/${chapters.size}"
    }
    fun interface Listener { fun onDownloadsChanged() }

    /** 只在主线程改 */
    private val jobs = ArrayList<Job>()
    private val listeners = CopyOnWriteArraySet<Listener>()
    val all: List<Job> get() = jobs
    fun of(id: String) = jobs.firstOrNull { it.book.id == id && !it.stop }
    fun add(l: Listener) { listeners.add(l) }
    fun remove(l: Listener) { listeners.remove(l) }
    internal fun changed() = listeners.forEach { it.onDownloadsChanged() }

    fun start(c: Context, book: BookMeta, chapters: List<Int>) {
        if (chapters.isEmpty() || of(book.id) != null) return
        jobs.add(Job(book, chapters)); changed()
        c.startForegroundService(Intent(c, DownloadService::class.java))
    }

    /** 已经下载好的保留 */
    fun stop(id: String? = null) { jobs.filter { id == null || it.book.id == id }.forEach { it.stop = true }; changed() }
    internal fun finish(j: Job) { jobs.remove(j); changed() }
    internal fun next() = jobs.firstOrNull()
}

class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tingshu:download").apply { setReferenceCounted(false) } }
    private val wifi by lazy { @Suppress("DEPRECATION") applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tingshu:download")?.apply { setReferenceCounted(false) } }
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private var current: Downloads.Job? = null
    private var shown = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "下载", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        foreground()
        if (i?.action == STOP) Downloads.stop()
        if (current == null) work()
        return START_NOT_STICKY
    }

    private fun foreground() {
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n)
    }

    private fun work() {
        val j = Downloads.next()
        current = j
        if (j == null) { release(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
        wake.acquire(6 * 3600_000L); runCatching { wifi?.acquire() }
        show(j)
        net.execute {
            val error = runCatching { download(j) }.exceptionOrNull()
            main.post {
                if (error != null && j.why.isEmpty()) j.why = "没有下载成功"
                Downloads.finish(j); report(j); work()
            }
        }
    }

    private fun download(j: Downloads.Job) {
        val b = BookStore.get(this).open(j.book.id) as? WebBook ?: return
        var row = 0
        for (i in j.chapters) {
            if (j.stop) return
            val had = b.kept(i)
            try { b.keep(i) { j.stop }; j.ok++; row = 0 } catch (e: Exception) {
                if (j.stop) return
                j.bad++; row++
                j.why = (e as? RuleException)?.message ?: if (b.room < ROOM) "手机剩余空间不足" else "网络不通或网站没有响应"
            }
            j.done++
            main.post { show(j) }
            if (b.room < ROOM) { j.why = "手机剩余空间不足"; return }
            if (row >= 5) return // 连续失败说明网站不通，不再继续
            // 一下子要得太快，有的网站会拒绝访问
            if (!had && i != j.chapters.last()) { var t = PAUSE[j.book.kind.ordinal]; while (t > 0 && !j.stop) { Thread.sleep(minOf(t, 200L)); t -= 200 } }
        }
    }

    private fun show(j: Downloads.Job) {
        if (j.stop || Downloads.next() !== j) return
        Downloads.changed()
        // 系统不让通知更新得太勤
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - shown > 800 || j.done == 0) { shown = now; manager.notify(ID, notification()) }
    }

    /** 结果留一条可以划掉的通知，睡前开始下载的第二天也看得到 */
    private fun report(j: Downloads.Job) {
        val unit = j.book.kind.unit
        val left = j.chapters.size - j.ok
        val text = if (j.ok == 0 && !j.stop) "没有下载：${j.why}" else "已下载 ${j.ok} $unit" + if (j.stop) "，已停止" else if (left > 0) "，还有 $left $unit 没有下载：${j.why}" else ""
        if (!j.stop) manager.notify(j.book.id, ID, Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download).setContentTitle("《${j.book.title}》").setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(open(j.book)).build())
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun open(b: BookMeta) = PendingIntent.getActivity(this, b.id.hashCode(), bookIntent(this, b.id, b.kind).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(): Notification {
        val j = Downloads.next()
        val n = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle(if (j == null) "正在准备…" else "正在下载《${j.book.title}》")
        if (j != null) {
            n.setContentText("${j.label} ${j.book.kind.unit}" + (if (j.bad > 0) "，${j.bad} 个失败" else "") + if (Downloads.all.size > 1) "，后面还有 ${Downloads.all.size - 1} 本" else "")
            n.setProgress(j.chapters.size, j.done, false).setContentIntent(open(j.book))
                .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_close), "停止", PendingIntent.getForegroundService(this, 0, Intent(this, javaClass).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build())
        }
        if (Build.VERSION.SDK_INT >= 31) n.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return n.build()
    }

    /** Android 15 起，这种后台下载一天最多六小时 */
    override fun onTimeout(startId: Int, type: Int) {
        Downloads.all.forEach { it.why = "系统限制了后台下载的时间，打开应用再点一次下载就会接着下" }
        val left = Downloads.all.toList()
        left.forEach { j -> j.stop = true; Downloads.finish(j); manager.notify(j.book.id, ID, Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download).setContentTitle("《${j.book.title}》").setContentText("已下载 ${j.ok} ${j.book.kind.unit}。${j.why}").setAutoCancel(true).setContentIntent(open(j.book)).build()) }
        release(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    private fun release() { if (wake.isHeld) wake.release(); runCatching { wifi?.let { if (it.isHeld) it.release() } } }

    override fun onDestroy() {
        super.onDestroy()
        current?.let { it.stop = true; Downloads.finish(it) } // 刚加进来的留给下一个服务
        net.shutdownNow(); main.removeCallbacksAndMessages(null); release()
    }

    companion object {
        private const val CHANNEL = "download"
        private const val STOP = "stop"
        private const val ID = 3
        private const val ROOM = 200L shl 20
        /** 两章之间停多久，按小说、漫画、有声书 */
        internal var PAUSE = longArrayOf(200, 500, 2_000)
    }
}
