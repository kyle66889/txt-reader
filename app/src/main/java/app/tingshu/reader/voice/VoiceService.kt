package app.tingshu.reader.voice

import android.app.ActivityManager
import android.content.Context
import android.media.AudioFormat
import android.os.Process
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * 离线人声，做成标准的 Android 语音引擎，朗读服务像用其他引擎一样用它。
 * 运行在单独的进程里：模型占的内存用完即还，底层库万一崩溃也不会带走正在朗读的应用。
 */
class VoiceService : TextToSpeechService() {
    private val voices by lazy { OfflineVoices(this) }
    private val worker = Executors.newSingleThreadExecutor()

    private data class Key(val voice: String, val text: String, val speed: Float)
    private class Audio(val pcm: ByteArray, val sampleRate: Int)

    /** 正在合成或合成好还没读的句子 */
    private val ready = LinkedHashMap<Key, List<Future<Audio>>>()
    /** 只在 worker 线程使用 */
    private var model: OfflineTts? = null
    private var modelId = ""
    private val kokoroText by lazy { KokoroText(File(voices.dir(OfflineVoices.KOKORO), "lexicon-us-en.txt")) }

    @Volatile private var stopped = false

    private fun chinese(lang: String?) = lang?.lowercase(Locale.ROOT) in setOf("zho", "chi", "zh", "cmn")
    private fun english(lang: String?) = lang?.lowercase(Locale.ROOT) in setOf("eng", "en")
    private fun china(country: String?) = country?.uppercase(Locale.ROOT) in setOf("CHN", "CN")

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?) = when {
        english(lang) -> when {
            voices.installed(true).isEmpty() -> TextToSpeech.LANG_NOT_SUPPORTED
            country?.uppercase(Locale.ROOT) in setOf("USA", "US", "GBR", "GB") -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            else -> TextToSpeech.LANG_AVAILABLE
        }
        !chinese(lang) -> TextToSpeech.LANG_NOT_SUPPORTED
        voices.installed().isEmpty() -> TextToSpeech.LANG_MISSING_DATA
        china(country) -> TextToSpeech.LANG_COUNTRY_AVAILABLE
        else -> TextToSpeech.LANG_AVAILABLE
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?) = onIsLanguageAvailable(lang, country, variant)
    override fun onGetLanguage(): Array<String> = arrayOf("zho", "CHN", "")

    override fun onGetVoices(): List<Voice> = listOf(false, true).flatMap { en -> voices.installed(en).flatMap { v -> v.ids(en) }.map {
        Voice(it, if (en) Locale.US else Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
    } }

    override fun onIsValidVoiceName(name: String?) = if (name != null && voices.installed(name)) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    override fun onLoadVoice(name: String?) = onIsValidVoiceName(name)
    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        if (chinese(lang) || english(lang)) english(lang).let { en -> voices.installed(en).firstOrNull()?.ids(en)?.first() } else null

    override fun onStop() { stopped = true }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopped = false
        val id = request.voiceName?.takeIf { voices.installed(it) } ?: onGetDefaultVoiceNameFor(request.language, null, null) ?: voices.installed().firstOrNull()?.defaultId
        if (id == null) { callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET); return }
        // 模型只能调语速。音调靠改变播放采样率实现，由此带来的快慢变化用语速抵消
        val pitch = (request.pitch / 100f).coerceIn(0.5f, 3f)
        val speed = (request.speechRate / 100f / pitch).coerceIn(0.2f, 5f)
        var current: List<Future<Audio>> = emptyList()
        try {
            val key = Key(id, request.charSequenceText.toString(), speed)
            current = ready[key] ?: submit(key)
            // 播这一句的同时合成后面的，句子之间才不会停顿
            val next = request.params?.getString(NEXT)?.split('\n').orEmpty().map { Key(id, it, speed) }
            ready.keys.toList().forEach { if (it != key && it !in next) ready.remove(it)?.forEach { f -> f.cancel(false) } } // 跳到别处后，旧的预合成就没用了
            ready.remove(key)
            for (n in next) ready.getOrPut(n) { submit(n) }
            for ((part, future) in current.withIndex()) {
                val audio = future.get()
                if (stopped) return
                if (part == 0 && callback.start((audio.sampleRate * pitch).toInt(), AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) return
                val step = callback.maxBufferSize and 1.inv()
                var i = 0
                while (i < audio.pcm.size && !stopped) {
                    val n = minOf(step, audio.pcm.size - i)
                    if (callback.audioAvailable(audio.pcm, i, n) != TextToSpeech.SUCCESS) return
                    i += n
                }
            }
            callback.done()
        } catch (e: Exception) {
            Log.e(TAG, "synthesis failed", e)
            callback.error(TextToSpeech.ERROR_SYNTHESIS)
        } finally {
            current.forEach { it.cancel(false) } // 中途停下时，这句剩下的不用再合成
        }
    }

    /** 慢一些的模型，长句分段合成，前一段好了就先播 */
    private fun submit(k: Key): List<Future<Audio>> {
        val v = voices.find(k.voice)
        val parts = if (v?.english(k.voice) == true) EnglishText.pieces(k.text) else if (v?.id in SLOW) KokoroText.pieces(k.text) else KokoroText.pieces(k.text, KokoroText.MOST)
        return parts.mapIndexed { i, t -> submit(k.copy(text = t), i == parts.lastIndex) }
    }

    private fun submit(k: Key, end: Boolean): Future<Audio> = worker.submit<Audio> {
        val began = System.nanoTime()
        val v = voices.find(k.voice)!!
        val who = v.speaker(k.voice)
        val a = speak(v, who, k.text, k.speed)
        val s = a.samples
        val gap = a.sampleRate * (if (!end) 0 else when (v.id) { OfflineVoices.KOKORO, OfflineVoices.ZIPVOICE -> 100; else -> 250 }) / 1000 // 句间停顿；几个模型自带的长短不同
        val loud = 32767f * (if (v.id == OfflineVoices.ZIPVOICE) level(s) else who?.gain ?: 1f)
        val pcm = ByteArray((s.size + gap) * 2)
        for (i in s.indices) {
            val x = (s[i] * loud).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = x.toByte(); pcm[i * 2 + 1] = (x shr 8).toByte()
        }
        Log.i(TAG, "${k.voice}: ${s.size * 1000L / a.sampleRate} ms of speech in ${(System.nanoTime() - began) / 1_000_000} ms")
        slim()
        Audio(pcm, a.sampleRate)
    }

    /**
     * 底层库合成过一个长句之后，占的内存就一直不还，听久了会被系统当成太占内存而结束，声音就没了。
     * 所以超过 [ROOM] 就释放模型，下一句重新装，要一两秒，后面的句子是提前合成的，听不出来。
     */
    private fun slim() {
        if (used() - base < ROOM) return
        Log.i(TAG, "memory ${used()} MB, reloading $modelId")
        model?.release(); model = null
    }
    private var base = 0
    /** 这个进程现在占的内存，MB */
    private fun used() = runCatching { File("/proc/self/statm").readText().split(' ')[1].toInt() / 256 }.getOrDefault(0)

    private fun speak(v: OfflineVoice, who: Speaker?, text: String, speed: Float): GeneratedAudio {
        val english = who != null && v.english(v.id(who))
        val tts = load(if (english) ENGLISH else v.id)
        // 模型自己读得太快会吞字，太慢会读糊，所以超出 own 的部分合成后再变速
        val own = when (v.id) {
            OfflineVoices.ZIPVOICE -> speed.coerceIn(0.8f, 2f)
            OfflineVoices.KOKORO -> speed.coerceIn(0.8f, 1.25f)
            else -> speed.coerceAtMost(1f)
        }
        val a = try {
            when (v.id) {
                OfflineVoices.KOKORO -> tts.generate(if (english) EnglishText.rewrite(text) else kokoroText.rewrite(text), who!!.sid, own)
                OfflineVoices.ROLES -> tts.generate(SpeechText.letters(SpeechText.marks(text)), who!!.sid, own)
                OfflineVoices.ZIPVOICE -> tts.generateWithConfig(SpeechText.numbers(SpeechText.marks(text)), GenerationConfig(
                    speed = 1f, referenceAudio = reference(who!!.sid, own), referenceSampleRate = 24_000, referenceText = REFERENCE, numSteps = 4
                ))
                else -> tts.generate(text, 0, own)
            }
        } catch (e: Exception) { if (SpeechText.readable(text)) throw e else null }
        // 整句都是符号或不会读的英文时，模型什么都不给；当作停顿，不算出错，否则连着几句就会停止听书
        if (a == null || a.samples.isEmpty() || a.sampleRate <= 0) return GeneratedAudio(FloatArray(0), tts.sampleRate())
        return GeneratedAudio(Stretch.apply(a.samples, speed / own, a.sampleRate), a.sampleRate)
    }

    /**
     * ZipVoice 照着一小段录音的音色和快慢来读。录音也是合成的，不是真人。
     * 语速靠改变录音的快慢实现：合成库自带的 speed 会把录音的长度也算进去，调快后会吞字，遇到短句还会写坏内存而崩溃。
     */
    private fun reference(sid: Int, speed: Float): FloatArray {
        val key = sid to speed
        reference?.let { if (it.first == key) return it.second }
        val b = assets.open("voices/zipvoice/$sid.pcm").use { it.readBytes() }
        val x = FloatArray(b.size / 2) { ((b[it * 2 + 1].toInt() shl 8) or (b[it * 2].toInt() and 255)) / 32768f }
        return Stretch.apply(x, speed, 24_000).also { reference = key to it }
    }
    private var reference: Pair<Pair<Int, Float>, FloatArray>? = null

    /** ZipVoice 每句的响度不一样，逐句拉平 */
    private fun level(s: FloatArray): Float {
        var sum = 0.0
        var n = 0
        for (x in s) if (x > 0.01f || x < -0.01f) { sum += x * x; n++ }
        return if (n == 0) 1f else (0.12 / Math.sqrt(sum / n)).toFloat().coerceIn(0.5f, 2.5f)
    }

    private fun load(id: String): OfflineTts {
        model?.let { if (modelId == id) return it else { it.release(); model = null } }
        val d = voices.dir(id)
        fun p(name: String) = File(d, name).path
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val c = if (id == OfflineVoices.ZIPVOICE) OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                zipvoice = OfflineTtsZipVoiceModelConfig(tokens = p("tokens.txt"), encoder = p("encoder.int8.onnx"), decoder = p("decoder.int8.onnx"), vocoder = p("vocos_24khz.onnx"), dataDir = p("espeak-ng-data"), lexicon = p("lexicon.txt")),
                numThreads = threads
            )
        ) else if (id == OfflineVoices.ROLES) OfflineTtsConfig(
            model = OfflineTtsModelConfig(vits = OfflineTtsVitsModelConfig(model = p("model.onnx"), lexicon = p("lexicon.txt"), tokens = p("tokens.txt")), numThreads = threads),
            ruleFsts = listOf("phone.fst", "date.fst", "number.fst").joinToString(",") { p(it) }
        ) else if (id == ENGLISH) OfflineTtsConfig( // 不带中文的数字规则，1887 才会用英文读
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(model = p("model.onnx"), voices = p("voices.bin"), tokens = p("tokens.txt"), dataDir = p("espeak-ng-data"), lexicon = "${p("lexicon-us-en.txt")},${p("lexicon-zh.txt")}", lang = "en-us"),
                numThreads = threads
            )
        ) else if (id == OfflineVoices.KOKORO) OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(model = p("model.onnx"), voices = p("voices.bin"), tokens = p("tokens.txt"), dataDir = p("espeak-ng-data"), lexicon = "${p("lexicon-us-en.txt")},${p("lexicon-zh.txt")}"),
                numThreads = threads
            ),
            ruleFsts = listOf("phone-zh.fst", "date-zh.fst", "number-zh.fst").joinToString(",") { p(it) }
        ) else OfflineTtsConfig(
            model = OfflineTtsModelConfig(vits = OfflineTtsVitsModelConfig(model = p("zh_CN-chaowen-medium.onnx"), lexicon = p("lexicon.txt"), tokens = p("tokens.txt")), numThreads = threads),
            ruleFsts = listOf("phone.fst", "date.fst", "number.fst").joinToString(",") { p(it) }
        )
        return OfflineTts(config = c).also { model = it; modelId = id; base = used() }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.execute { model?.release(); model = null }
        worker.shutdown()
    }

    companion object {
        /** 朗读服务用这个参数预告后面的句子，每句一行 */
        const val NEXT = "app.tingshu.next"
        /** 底层库卡死时，只能结束这个进程；下次用到时系统会重新启动它 */
        fun kill(c: Context) = c.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().filter { it.processName == "${c.packageName}:voice" }.forEach { Process.killProcess(it.pid) }
        private const val ROOM = 500
        private const val TAG = "TingshuVoice"
        /** 同一个 Kokoro，换成读英文的设置 */
        private const val ENGLISH = OfflineVoices.KOKORO + ":en"
        private val SLOW = setOf(OfflineVoices.KOKORO, OfflineVoices.ZIPVOICE, OfflineVoices.ROLES)
        /** voices/zipvoice 里录音的文字 */
        private const val REFERENCE = "窗外的雨渐渐停了，他合上书，轻轻地笑了笑。"
    }
}
