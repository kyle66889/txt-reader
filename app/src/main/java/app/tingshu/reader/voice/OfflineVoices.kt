package app.tingshu.reader.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 一个要下载的文件；.tar.bz2 会解开，其他的原样保存 */
class VoiceFile(val url: String, val size: Long, val sha256: String) {
    val name get() = url.substringAfterLast('/')
}

/** 语音包里的一个声音。[sid] 是模型里的编号；[gain] 把各个声音调到差不多响 */
class Speaker(val sid: Int, val name: String, val male: Boolean, val gain: Float)

/** 一个语音包。有 [speakers] 的带很多声音，选中的声音写作“包:编号” */
class OfflineVoice(val id: String, val name: String, val note: String, val files: List<VoiceFile>, val speakers: List<Speaker> = emptyList(),
    /** 只读英文书的声音 */
    val english: List<Speaker> = emptyList()) {
    fun id(s: Speaker) = "$id:${s.sid}"
    /** 交给朗读引擎的声音名字 */
    val ids get() = ids(false)
    val defaultId get() = ids.first()
    fun speakers(english: Boolean) = if (english) this.english else speakers
    /** 能读这种语言的声音；一个也没有，就是读不了 */
    fun ids(english: Boolean): List<String> = speakers(english).map { id(it) }.ifEmpty { if (english) emptyList() else listOf(id) }
    fun english(id: String) = english.any { id(it) == id }
    /** 没选过，或选的已经不在了，就用第一个 */
    fun speaker(id: String): Speaker? = (speakers + english).firstOrNull { id(it) == id } ?: speakers.firstOrNull()
    val megabytes get() = files.sumOf { it.size } / 1_000_000
}

/** 可下载的离线人声：下载一次，之后不需要网络。 */
class OfflineVoices(context: Context, val all: List<OfflineVoice> = CATALOG) {
    // 不放 filesDir：那里会进系统云备份，几十 MB 的模型会把书架的备份额度挤掉
    private val root = File(context.noBackupFilesDir, "voices").apply { mkdirs() }
    private val main = Handler(Looper.getMainLooper())

    class Job(val voice: OfflineVoice) {
        @Volatile var percent = 0
        @Volatile var unpacking = false
        @Volatile internal var cancelled = false
    }

    /** 以下三项只在主线程读写 */
    var job: Job? = null
        private set
    var onChange: (() -> Unit)? = null
    /** 下载结束；参数二为空表示成功 */
    var onFinish: ((OfflineVoice, String?) -> Unit)? = null

    private fun pack(id: String) = id.substringBefore(':')
    fun find(id: String): OfflineVoice? = pack(id).let { p -> all.firstOrNull { it.id == p } }
    /** 显示给用户的名字 */
    fun label(id: String): String? = find(id)?.let { v -> v.speaker(id)?.let { "${v.name} ${it.name}" } ?: v.name }

    fun dir(id: String) = File(root, pack(id))
    fun installed(id: String) = find(id) != null && File(dir(id), READY).exists()
    fun installed(english: Boolean = false): List<OfflineVoice> = all.filter { installed(it.id) && it.ids(english).isNotEmpty() }
    /** 不再提供的语音包，把占的空间还给手机 */
    private fun dropRetired() {
        Thread { for (n in listOf("matcha", "matcha.tmp", "matcha-icefall-zh-en.tar.bz2.part", "vocos-16khz-univ.onnx.part")) File(root, n).deleteRecursively() }.start()
    }
    fun delete(id: String) { File(dir(id), READY).delete(); dir(id).deleteRecursively() }

    fun download(v: OfflineVoice) {
        if (job != null) return
        val j = Job(v)
        job = j
        onChange?.invoke()
        Thread({
            val error = try { install(j); null }
            catch (e: Cancelled) { "" }
            catch (e: Failed) { e.message }
            catch (e: IOException) { "网络不通或中途断开，再点一次会接着下载" }
            catch (e: Exception) { "安装失败：${e.message}" }
            main.post {
                job = null
                onChange?.invoke()
                if (error != "") onFinish?.invoke(v, error)
            }
        }, "voice-download").start()
    }

    fun cancel() { job?.cancelled = true }

    private class Cancelled : Exception()
    private class Failed(m: String) : Exception(m)

    private fun Job.check() { if (cancelled) throw Cancelled() }

    internal fun install(job: Job) {
        val v = job.voice
        val total = v.files.sumOf { it.size }
        val parts = v.files.map { File(root, it.name + ".part") }
        val have = parts.sumOf { it.length() }
        // 下载的压缩包和解开后的文件会同时存在
        if (root.usableSpace < total * 5 / 2 - have) throw Failed("手机存储空间不够，需要约 ${total * 5 / 2 / 1_000_000} MB")
        var done = 0L
        v.files.forEachIndexed { i, f ->
            fetch(f, parts[i], job) { job.percent = ((done + it) * 100 / total).toInt().coerceIn(0, 100) }
            done += f.size
        }
        job.unpacking = true
        val tmp = File(root, v.id + ".tmp").apply { deleteRecursively(); mkdirs() }
        v.files.forEachIndexed { i, f ->
            if (f.name.endsWith(".tar.bz2")) unpack(parts[i], tmp, job)
            else if (!parts[i].renameTo(File(tmp, f.name))) throw Failed("保存失败")
        }
        File(tmp, READY).createNewFile()
        dir(v.id).deleteRecursively()
        if (!tmp.renameTo(dir(v.id))) throw Failed("保存失败")
        parts.forEach { it.delete() }
    }

    private fun fetch(f: VoiceFile, part: File, job: Job, progress: (Long) -> Unit) {
        if (part.length() > f.size) part.delete()
        if (part.length() < f.size) {
            val from = part.length()
            val c = URL(f.url).openConnection() as HttpURLConnection
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            try {
                val code = c.responseCode
                if (code != 200 && code != 206) throw Failed("下载服务器返回 $code，请稍后再试")
                // 服务器不支持续传时会从头给
                FileOutputStream(part, code == 206).use { out ->
                    c.inputStream.use { input ->
                        val buf = ByteArray(1 shl 16)
                        var at = if (code == 206) from else 0L
                        while (true) {
                            job.check()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            at += n
                            if (at > f.size) break
                            progress(at)
                        }
                    }
                }
            } finally { c.disconnect() }
            if (part.length() < f.size) throw IOException("incomplete")
        }
        if (sha256(part) != f.sha256) { part.delete(); throw Failed("下载的文件不完整，请再试一次") }
    }

    private fun unpack(archive: File, into: File, job: Job) {
        val base = into.canonicalPath + File.separator
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive), 1 shl 16))).use { tar ->
            while (true) {
                val e = tar.nextTarEntry ?: break
                job.check()
                val path = e.name.removePrefix("./").substringAfter('/', "") // 去掉最外层目录
                if (path.isEmpty() || e.isDirectory || e.isSymbolicLink || e.isLink) continue
                val out = File(into, path)
                if (!out.canonicalPath.startsWith(base)) throw Failed("安装包内容不正常")
                out.parentFile!!.mkdirs()
                out.outputStream().use { tar.copyTo(it, 1 shl 16) }
            }
        }
    }

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val READY = ".ready"
        private const val RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
        const val CHAOWEN = "chaowen"
        const val KOKORO = "kokoro"
        const val ZIPVOICE = "zipvoice"
        const val ROLES = "roles"

        val CATALOG = listOf(
            OfflineVoice(CHAOWEN, "超文", "声音较低，不读英文字母", listOf(
                VoiceFile("$RELEASES/tts-models/vits-piper-zh_CN-chaowen-medium.tar.bz2", 60443846, "1b69bdcf10bb6331c7f8a7591940febeb175c6bb86caa3802d96531f8e4ad211")
            )),
            OfflineVoice(ZIPVOICE, "ZipVoice", "一个低沉男声，一个女声，会读英文，对手机速度要求高", listOf(
                VoiceFile("$RELEASES/tts-models/sherpa-onnx-zipvoice-distill-int8-zh-en-emilia.tar.bz2", 109162785, "77219c8b40f4ee8d73a7f902305ff6c1128ef9b54461c41b4ca6ed890b6c2803"),
                VoiceFile("$RELEASES/vocoder-models/vocos_24khz.onnx", 54157409, "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0")
            ), listOf(Speaker(0, "低沉男声", true, 1f), Speaker(1, "女声", false, 1f))),
            OfflineVoice(ROLES, "角色声", "五个声音，英文只会读缩写", listOf(
                VoiceFile("$RELEASES/tts-models/sherpa-onnx-vits-zh-ll.tar.bz2", 118810709, "f7393d1bbc59709d5f52ea76cd5bceeec62f6a29f9c1f79ff64b4c15ec841f3a")
            ), listOf(Speaker(0, "一", false, 1.9f), Speaker(1, "二", true, 1.65f), Speaker(2, "三", false, 1.75f), Speaker(3, "四", true, 1.3f), Speaker(4, "五", true, 1.6f))),
            // int8 版只有 147 MB，但在电脑上实测慢 3 倍多，所以用完整版
            OfflineVoice(KOKORO, "Kokoro", "100 个男女声可选，能读英文书，对手机速度要求高", listOf(
                VoiceFile("$RELEASES/tts-models/kokoro-multi-lang-v1_1.tar.bz2", 364828737, "6875844c082121da6e448dcb1e7f22f579042589e48611907a7d4913e88bed62")
            ), KokoroSpeakers.ALL, listOf(Speaker(0, "美式女声 1", false, 1.7f), Speaker(1, "美式女声 2", false, 1.15f), Speaker(2, "英式女声", false, 1.7f)))
        )

        @Volatile private var instance: OfflineVoices? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: OfflineVoices(context.applicationContext).also { instance = it; it.dropRetired() } }
    }
}
