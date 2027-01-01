package app.tingshu.reader.voice

import android.media.AudioFormat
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
    private fun china(country: String?) = country?.uppercase(Locale.ROOT) in setOf("CHN", "CN")

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?) = when {
        !chinese(lang) -> TextToSpeech.LANG_NOT_SUPPORTED
        voices.installed().isEmpty() -> TextToSpeech.LANG_MISSING_DATA
        china(country) -> TextToSpeech.LANG_COUNTRY_AVAILABLE
        else -> TextToSpeech.LANG_AVAILABLE
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?) = onIsLanguageAvailable(lang, country, variant)
    override fun onGetLanguage(): Array<String> = arrayOf("zho", "CHN", "")

    override fun onGetVoices(): List<Voice> = voices.installed().flatMap { v -> v.ids }.map {
        Voice(it, Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
    }

    override fun onIsValidVoiceName(name: String?) = if (name != null && voices.installed(name)) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    override fun onLoadVoice(name: String?) = onIsValidVoiceName(name)
    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        if (chinese(lang)) voices.installed().firstOrNull()?.defaultId else null

    override fun onStop() { stopped = true }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopped = false
        val id = request.voiceName?.takeIf { voices.installed(it) } ?: voices.installed().firstOrNull()?.defaultId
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

    /** Kokoro 慢一些，长句分段合成，前一段好了就先播 */
    private fun submit(k: Key): List<Future<Audio>> {
        val parts = if (voices.find(k.voice)?.id == OfflineVoices.KOKORO) KokoroText.pieces(k.text) else listOf(k.text)
        return parts.mapIndexed { i, t -> submit(k.copy(text = t), i == parts.lastIndex) }
    }

    private fun submit(k: Key, end: Boolean): Future<Audio> = worker.submit<Audio> {
        val began = System.nanoTime()
        val v = voices.find(k.voice)!!
        val who = v.speaker(k.voice)
        val a = load(v.id).generate(if (v.id == OfflineVoices.KOKORO) kokoroText.rewrite(k.text) else k.text, who?.sid ?: 0, k.speed)
        val s = a.samples
        val gap = a.sampleRate * (when (v.id) { OfflineVoices.MATCHA -> 150; OfflineVoices.KOKORO -> if (end) 100 else 0; else -> 250 }) / 1000 // 句间停顿；几个模型自带的长短不同
        val loud = 32767f * (who?.gain ?: 1f)
        val pcm = ByteArray((s.size + gap) * 2)
        for (i in s.indices) {
            val x = (s[i] * loud).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = x.toByte(); pcm[i * 2 + 1] = (x shr 8).toByte()
        }
        Log.i(TAG, "${k.voice}: ${s.size * 1000L / a.sampleRate} ms of speech in ${(System.nanoTime() - began) / 1_000_000} ms")
        Audio(pcm, a.sampleRate)
    }

    private fun load(id: String): OfflineTts {
        model?.let { if (modelId == id) return it else { it.release(); model = null } }
        val d = voices.dir(id)
        fun p(name: String) = File(d, name).path
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val c = if (id == OfflineVoices.MATCHA) OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                matcha = OfflineTtsMatchaModelConfig(acousticModel = p("model-steps-3.onnx"), vocoder = p("vocos-16khz-univ.onnx"), lexicon = p("lexicon.txt"), tokens = p("tokens.txt"), dataDir = p("espeak-ng-data")),
                numThreads = threads
            ),
            ruleFsts = listOf("phone-zh.fst", "date-zh.fst", "number-zh.fst").joinToString(",") { p(it) }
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
        return OfflineTts(config = c).also { model = it; modelId = id }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.execute { model?.release(); model = null }
        worker.shutdown()
    }

    companion object {
        /** 朗读服务用这个参数预告后面的句子，每句一行 */
        const val NEXT = "app.tingshu.next"
        private const val TAG = "TingshuVoice"
    }
}
