package com.murshiduk.baseera

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.speech.tts.TextToSpeech
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * النطق. الصوت الطبيعي يُولَّد من Gemini TTS ويُشغَّل فور وصوله؛
 * وإذا تعذّر لأي سبب يتحول النطق تلقائيًا إلى صوت الهاتف حتى لا يبقى المستخدم بلا جواب.
 */
class Speaker(
    context: Context,
    private val prefs: SharedPreferences,
    private val onReady: (arabicAvailable: Boolean) -> Unit,
    private val onCloudFailure: (String) -> Unit,
) : TextToSpeech.OnInitListener {

    private val tts = TextToSpeech(context.applicationContext, this)
    private var ttsReady = false
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var epoch = 0
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var cloudBroken = false
    private var track: AudioTrack? = null

    private fun speed() = prefs.getFloat("speed", 1.2f)
    private fun useCloud() = prefs.getBoolean("naturalVoice", true) && !cloudBroken && key().isNotEmpty()
    private fun key() = prefs.getString("key", "").orEmpty().trim()
    private fun voice() = prefs.getString("voice", "").orEmpty().trim().ifEmpty { CloudVoice.DEFAULT_VOICE }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale("ar"))
            ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            if (ttsReady) pickBestPhoneVoice()
        }
        onReady(ttsReady)
    }

    /** أعلى أصوات الهاتف العربية جودة مما هو مثبّت فعلًا. */
    private fun pickBestPhoneVoice() {
        try {
            tts.voices
                ?.filter { it.locale.language == "ar" && it.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true && !it.isNetworkConnectionRequired }
                ?.maxByOrNull { it.quality }
                ?.let { tts.voice = it }
        } catch (_: Exception) {
        }
    }

    /** إعادة تفعيل الصوت الطبيعي بعد تغيير الإعدادات. */
    fun settingsChanged() { cloudBroken = false }

    /** رسائل التطبيق القصيرة: تُنطق بصوت الهاتف فورًا دون انتظار الشبكة. */
    fun system(text: String) {
        stop()
        phone(text, TextToSpeech.QUEUE_FLUSH)
    }

    /** يضيف مقطعًا إلى طابور النطق بالترتيب. */
    fun enqueue(text: String, onStart: ((natural: Boolean) -> Unit)? = null) {
        if (text.isBlank()) return
        val mine = epoch
        worker.execute {
            if (mine != epoch) return@execute
            if (useCloud()) {
                try {
                    playCloud(text, mine) { onStart?.invoke(true) }
                    return@execute
                } catch (e: Exception) {
                    if (mine != epoch) return@execute
                    cloudBroken = true
                    onCloudFailure(e.message ?: e.javaClass.simpleName)
                }
            }
            if (mine == epoch) { phone(text, TextToSpeech.QUEUE_ADD); onStart?.invoke(false) }
        }
    }

    /** يبدأ بثًّا صوتيًّا جديدًا ويعيد رقمه؛ المقاطع التي تحمل رقمًا أقدم تُهمل. */
    fun beginStream(): Int { stop(); return epoch }

    /** مقطع صوتي خام (PCM 24 كيلوهرتز) من الوضع المباشر، يُشغَّل بالترتيب. */
    fun enqueuePcm(pcm: ByteArray, mine: Int) {
        worker.execute { if (mine == epoch) write(pcm, 0, mine) }
    }

    fun stop() {
        epoch++
        try { connection?.disconnect() } catch (_: Exception) {}
        try { track?.let { it.pause(); it.flush() } } catch (_: Exception) {}
        if (ttsReady) tts.stop()
    }

    fun shutdown() {
        stop()
        worker.shutdownNow()
        try { track?.release() } catch (_: Exception) {}
        tts.shutdown()
    }

    private fun phone(text: String, mode: Int) {
        if (!ttsReady) return
        tts.setSpeechRate(speed())
        val limit = TextToSpeech.getMaxSpeechInputLength() - 100
        var m = mode
        for (chunk in text.chunked(limit)) {
            tts.speak(chunk, m, null, "u${System.nanoTime()}")
            m = TextToSpeech.QUEUE_ADD
        }
    }

    private fun track(): AudioTrack {
        val t = track ?: AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(CloudVoice.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            // مخزن يتسع لثوانٍ عدة، فيُطلب المقطع التالي والحالي ما زال يُسمع.
            .setBufferSizeInBytes(CloudVoice.SAMPLE_RATE * 2 * 8)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { track = it }
        t.play()
        try { t.playbackParams = PlaybackParams().setSpeed(speed()).setPitch(1f) } catch (_: Exception) {}
        return t
    }

    private fun playCloud(text: String, mine: Int, onFirstAudio: () -> Unit) {
        val model = prefs.getString("ttsModel", "").orEmpty().trim().ifEmpty { CloudVoice.DEFAULT_MODEL }
        val conn = URL(CloudVoice.URL).openConnection() as HttpURLConnection
        connection = conn
        var played = false
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10000
            conn.readTimeout = 30000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", key())
            conn.outputStream.use { it.write(CloudVoice.buildRequest(text, model, voice()).toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val msg = try { org.json.JSONObject(body).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
                throw VisionException(msg ?: "رمز الخطأ $code")
            }
            val other = StringBuilder()
            var carry: Byte? = null
            conn.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (mine != epoch) return
                    if (!line.startsWith("data:")) { if (other.length < 8_000_000) other.append(line); continue }
                    val b64 = CloudVoice.audioOf(line.substring(5)) ?: continue
                    var pcm = Base64.decode(b64, Base64.DEFAULT)
                    carry?.let { pcm = byteArrayOf(it) + pcm; carry = null }
                    if (pcm.size % 2 == 1) { carry = pcm.last(); pcm = pcm.copyOf(pcm.size - 1) }
                    if (!played) onFirstAudio()
                    write(pcm, 0, mine); played = true
                }
            }
            if (!played) {
                // الخدمة ردّت دون بثّ: ملف WAV كامل بترويسة من 44 بايتًا.
                val wav = CloudVoice.unaryAudioOf(other.toString())?.let { Base64.decode(it, Base64.DEFAULT) }
                    ?: throw VisionException("لم يصل صوت من الخدمة")
                onFirstAudio()
                write(wav, if (wav.size > 44) 44 else 0, mine)
            }
        } finally {
            connection = null
            conn.disconnect()
        }
    }

    private fun write(pcm: ByteArray, from: Int, mine: Int) {
        val t = track()
        var off = from
        while (off < pcm.size && mine == epoch) {
            val n = t.write(pcm, off, minOf(9600, pcm.size - off))
            if (n <= 0) break
            off += n
        }
    }
}
