package com.murshiduk.baseera

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaActionSound
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.util.Base64
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.murshiduk.baseera.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDate

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var speaker: Speaker
    private lateinit var quran: QuranStore

    private var source: PhoneCameraSource? = null
    private var recognizer: SpeechRecognizer? = null
    private val shutter = MediaActionSound()
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }
    private val handler = Handler(Looper.getMainLooper())

    private var busy = false
    private var torchOn = false
    private var lastAnswer: Spoken? = null
    private var lastImage: String? = null
    private var turns: List<Turn> = emptyList()

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.CAMERA] == true || has(Manifest.permission.CAMERA)) startCamera()
        else say(getString(R.string.need_camera))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("baseera", MODE_PRIVATE)
        quran = QuranStore(this)
        shutter.load(MediaActionSound.SHUTTER_CLICK)
        speaker = Speaker(
            this, prefs,
            onReady = { ok -> runOnUiThread { if (ok) say(getString(R.string.welcome)) else binding.status.text = getString(R.string.no_arabic_voice) } },
            onCloudFailure = { reason -> runOnUiThread { binding.status.append("\n\n" + getString(R.string.voice_fallback, reason)) } },
        )

        binding.btnRead.setOnClickListener { captureAndAsk(Mode.READ, null) }
        binding.btnMoney.setOnClickListener { captureAndAsk(Mode.MONEY, null) }
        binding.btnMedicine.setOnClickListener { captureAndAsk(Mode.MEDICINE, null) }
        binding.btnBoard.setOnClickListener { captureAndAsk(Mode.BOARD, null) }
        binding.btnBoard.setOnLongClickListener { summarizeLecture(); true }
        binding.btnBook.setOnClickListener { captureAndAsk(Mode.BOOK, null) }
        binding.btnPlace.setOnClickListener { captureAndAsk(Mode.PLACE, null) }
        binding.btnShop.setOnClickListener { captureAndAsk(Mode.SHOP, null) }
        binding.btnAsk.setOnClickListener { askByVoice() }
        binding.btnFollow.setOnClickListener { followUp() }
        binding.btnRepeat.setOnClickListener { repeatLast() }
        binding.btnStop.setOnClickListener { speaker.stop(); recognizer?.cancel() }
        binding.btnTorch.setOnClickListener { toggleTorch() }
        binding.btnSettings.setOnClickListener { showSettings() }

        if (has(Manifest.permission.CAMERA)) startCamera()
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filterNot { has(it) }
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
    }

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun startCamera() {
        if (source != null) return
        source = PhoneCameraSource(this, this, binding.preview).also { s ->
            s.start { say(getString(R.string.error_camera)) }
        }
    }

    /** رسالة قصيرة من التطبيق: تُعرض وتُنطق بصوت الهاتف فورًا. [detail] يُعرض ولا يُنطق. */
    private fun say(text: String, detail: String = "") {
        binding.status.text = if (detail.isEmpty()) text else "$text\n\n$detail"
        speaker.system(text)
    }

    // نقرة خافتة متكررة أثناء الانتظار، ليعرف المستخدم أن التطبيق يعمل.
    private val waitTone by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 30) }
    private val waitTick = object : Runnable {
        override fun run() {
            waitTone.startTone(ToneGenerator.TONE_PROP_BEEP, 40)
            handler.postDelayed(this, 1500)
        }
    }
    private fun startWaiting() { handler.removeCallbacks(waitTick); handler.postDelayed(waitTick, 1200) }
    private fun stopWaiting() = handler.removeCallbacks(waitTick)

    private fun seconds(ms: Long) = "%.1f".format(java.util.Locale.US, ms / 1000.0)

    private fun repeatLast() {
        val last = lastAnswer ?: run { say(getString(R.string.no_previous)); return }
        speaker.stop()
        binding.status.text = last.display
        speaker.enqueue(last.speech)
    }

    // ---------- الالتقاط والسؤال ----------

    private fun apiKey() = prefs.getString("key", "").orEmpty().trim()
    private fun model(): String {
        val saved = prefs.getString("model", "").orEmpty().trim()
        // الاسم الافتراضي القديم حُفظ تلقائيًا مع أول حفظ للإعدادات؛ لا يُعدّ اختيارًا من المستخدم.
        val chosen = saved.isNotEmpty() && (saved != VisionClient.OLD_DEFAULT_MODEL || prefs.getBoolean("modelPinned", false))
        return if (chosen) saved else VisionClient.DEFAULT_MODEL
    }

    override fun onResume() {
        super.onResume()
        Thread { VisionClient.prewarm() }.start()
        prepareLive()
    }

    override fun onPause() {
        liveSpare?.close(); liveSpare = null
        liveCurrent?.close(); liveCurrent = null
        super.onPause()
    }

    // ---------- الوضع المباشر (Gemini Live) ----------

    private var liveSpare: LiveSession? = null
    private var liveCurrent: LiveSession? = null
    private var liveFailures = 0
    private var liveNote = ""

    private fun voiceName() = prefs.getString("voice", "").orEmpty().trim().ifEmpty { CloudVoice.DEFAULT_VOICE }
    private fun liveEnabled() = prefs.getBoolean("live", true) && liveFailures < 2 && apiKey().isNotEmpty()
    private fun newLive() = LiveSession(apiKey(), LiveProtocol.DEFAULT_MODEL, voiceName()).also { it.connect() }

    /** يفتح جلسة احتياطية مسبقًا، فتكون جاهزة لحظة الالتقاط. */
    private fun prepareLive() {
        if (!liveEnabled()) return
        if (liveSpare == null || liveSpare?.state == LiveSession.State.CLOSED) liveSpare = newLive()
    }

    /** جلسة جديدة لكل صورة: الجلسة التي تحمل صورة قصيرة العمر، والصور السابقة تشوّش الجواب. */
    private suspend fun takeLive(): LiveSession? {
        val s = liveSpare?.takeIf { it.state != LiveSession.State.CLOSED } ?: newLive()
        liveSpare = null
        val t0 = System.currentTimeMillis()
        while (s.state == LiveSession.State.CONNECTING && System.currentTimeMillis() - t0 < 3000) kotlinx.coroutines.delay(50)
        if (s.state == LiveSession.State.READY) return s
        liveNote = "مباشر: " + (s.error ?: "لم يكتمل الاتصال")
        liveFailures++
        s.close()
        return null
    }

    /**
     * يسأل عبر الجلسة المباشرة ويشغّل الصوت فور وصوله.
     * يعيد false إذا لم يصل أي صوت، فيُستعمل المسار النصي بدلًا منه.
     */
    private suspend fun runLive(s: LiveSession, image: String?, attempt: List<Turn>, prep: String, onSuccess: (String) -> Unit = {}): Boolean {
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val started = System.currentTimeMillis()
        var firstAudio = -1L
        val transcript = StringBuilder()
        val stream = speaker.beginStream()
        binding.status.text = getString(R.string.thinking)
        startWaiting()
        s.onEvent = { ev ->
            for (a in ev.audio) speaker.enqueuePcm(Base64.decode(a, Base64.DEFAULT), stream)
            runOnUiThread {
                if (ev.audio.isNotEmpty() && firstAudio < 0) { firstAudio = System.currentTimeMillis() - started; stopWaiting() }
                if (ev.text.isNotEmpty()) { transcript.append(ev.text); binding.status.text = transcript }
                if (ev.turnComplete) done.complete(true)
            }
        }
        s.onFailure = { reason -> runOnUiThread { liveNote = "مباشر: $reason"; done.complete(firstAudio >= 0) } }
        val watchdog = Runnable {
            if (firstAudio < 0 && !done.isCompleted) { liveNote = "مباشر: لا رد خلال 8ث"; done.complete(false) }
        }
        handler.postDelayed(watchdog, 8000)
        if (!s.ask(image, attempt.last().text)) { liveNote = "مباشر: تعذّر الإرسال"; done.complete(false) }
        val ok = kotlinx.coroutines.withTimeoutOrNull(120_000) { done.await() } ?: (firstAudio >= 0)
        handler.removeCallbacks(watchdog)
        stopWaiting()
        if (!ok) {
            liveFailures++
            s.close()
            return false
        }
        liveFailures = 0
        liveNote = ""
        val text = transcript.toString().trim()
        lastAnswer = Spoken(text, text)
        lastImage = image ?: lastImage
        turns = attempt + Turn(false, text.ifEmpty { "(جواب صوتي)" })
        onSuccess(text)
        liveCurrent?.takeIf { it !== s }?.close()
        liveCurrent = s
        if (prefs.getBoolean("diagnostics", true)) {
            val parts = listOf(prep, "أول صوت ${seconds(firstAudio)}ث (مباشر)", "المجموع ${seconds(System.currentTimeMillis() - started)}ث", LiveProtocol.DEFAULT_MODEL)
            binding.status.append("\n\n⏱ " + parts.filter { it.isNotEmpty() }.joinToString(" · "))
        }
        prepareLive()
        return true
    }

    private fun ready(): Boolean {
        if (busy) return false
        if (apiKey().isEmpty()) { say(getString(R.string.need_key)); return false }
        return true
    }

    private fun captureAndAsk(mode: Mode, spoken: String?) {
        if (!ready()) return
        val src = source ?: run { say(getString(R.string.need_camera)); return }
        busy = true
        speaker.stop()
        lifecycleScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                val jpeg = try {
                    src.capture(if (mode.needsFineText) 1600 else 1152)
                } catch (t: Throwable) {
                    say(getString(R.string.error_camera), t.javaClass.simpleName + ": " + (t.message ?: ""))
                    return@launch
                }
                shutter.play(MediaActionSound.SHUTTER_CLICK)
                val image = withContext(Dispatchers.Default) { Base64.encodeToString(jpeg, Base64.NO_WRAP) }
                val attempt = listOf(Turn(true, Prompts.userText(mode, spoken, LocalDate.now().toString())))
                val prep = "التقاط ${seconds(System.currentTimeMillis() - t0)}ث · صورة ${jpeg.size / 1024} ك.ب"
                val keep: (String) -> Unit = { raw -> if (mode == Mode.BOARD && raw.isNotBlank()) addBoardReading(raw) }
                // الوضع المباشر يصغّر الصورة فلا يقرأ الكتابة الدقيقة (جُرّب على علبة دواء ففشل).
                // لذلك تبقى أنماط القراءة على المسار النصي الدقيق، ويُستعمل المباشر لما لا يحتاج حروفًا صغيرة.
                if (!mode.needsFineText && liveEnabled()) {
                    val live = takeLive()
                    if (live != null && runLive(live, image, attempt, prep, keep)) return@launch
                }
                send(image, attempt, prep, keep)
            } finally {
                busy = false
            }
        }
    }

    /**
     * يرسل المحادثة ويبدأ النطق مع وصول أول جملة، دون انتظار اكتمال الجواب.
     * المحادثة تُثبَّت في الذاكرة عند النجاح فقط، حتى لا تبقى أسئلة بلا جواب.
     */
    private suspend fun send(image: String?, attempt: List<Turn>, prep: String = "", onSuccess: (String) -> Unit = {}) {
        binding.status.text = getString(R.string.thinking)
        startWaiting()
        val trace = Trace()
        val started = System.currentTimeMillis()
        var voiceNote = ""
        var diagnosticsShown = false
        fun diagnostics(): String {
            if (!prefs.getBoolean("diagnostics", true)) return ""
            val parts = mutableListOf<String>()
            if (prep.isNotEmpty()) parts.add(prep)
            if (trace.uploadMs >= 0) parts.add("رفع ${seconds(trace.uploadMs)}ث")
            if (trace.firstByteMs >= 0) parts.add("أول رد ${seconds(trace.firstByteMs)}ث")
            parts.add("المجموع ${seconds(System.currentTimeMillis() - started)}ث")
            if (trace.model.isNotEmpty()) parts.add(trace.model)
            if (voiceNote.isNotBlank()) parts.add(voiceNote)
            if (liveNote.isNotEmpty()) parts.add(liveNote)
            return "⏱ " + (parts + trace.notes).joinToString(" · ")
        }
        val display = StringBuilder(); val speech = StringBuilder()
        val buffer = SentenceBuffer()
        val aloud = prefs.getBoolean("quranAloud", true)
        // الآيات تؤخذ من النص المضمَّن في التطبيق، لا من ناتج النموذج.
        fun emit(pieces: List<String>) {
            for (piece in pieces) {
                val s = QuranTags.expand(VisionClient.cleanForSpeech(piece), quran::verse, quran::name, aloud)
                if (s.display.isBlank()) continue
                stopWaiting()
                display.append(s.display).append(' '); speech.append(s.speech).append(' ')
                binding.status.text = display
                val first = voiceNote.isEmpty()
                speaker.enqueue(s.speech, if (!first) null else { natural ->
                    val note = "أول صوت ${seconds(System.currentTimeMillis() - started)}ث (${if (natural) "طبيعي" else "الهاتف"})"
                    runOnUiThread {
                        voiceNote = note
                        if (diagnosticsShown && prefs.getBoolean("diagnostics", true)) binding.status.append(" · $note")
                    }
                })
                if (first) voiceNote = " "
            }
        }
        try {
            val answer = withContext(Dispatchers.IO) {
                VisionClient.ask(apiKey(), model(), image, attempt, trace) { delta ->
                    runOnUiThread { emit(buffer.add(delta)) }
                }
            }
            // أحداث البث تُعالج على الخيط الرئيس بالترتيب؛ ما بقي في المخزن يخرج بعدها.
            handler.post {
                emit(buffer.flush())
                lastAnswer = Spoken(display.toString().trim(), speech.toString().trim())
                diagnostics().let { if (it.isNotEmpty()) binding.status.append("\n\n$it") }
                diagnosticsShown = true
            }
            lastImage = image
            turns = attempt + Turn(false, answer)
            onSuccess(answer)
        } catch (e: VisionException) {
            stopWaiting()
            say(
                when (e.kind) {
                    Failure.OVERLOADED -> getString(R.string.error_busy)
                    Failure.TIMEOUT -> getString(R.string.error_slow)
                    Failure.QUOTA -> getString(R.string.error_quota)
                    Failure.BAD_KEY -> getString(R.string.error_key)
                    Failure.BAD_MODEL -> getString(R.string.error_model)
                    else -> getString(R.string.error_prefix, e.message ?: "")
                },
                diagnostics()
            )
        } catch (e: IOException) {
            stopWaiting()
            // السبب التقني يُعرض على الشاشة ليُعرف هل هو انقطاع فعلي أم عطل في الاتصال بالخدمة.
            say(getString(R.string.error_network), listOf(e.javaClass.simpleName + ": " + (e.message ?: ""), diagnostics()).filter { it.isNotEmpty() }.joinToString("\n"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            stopWaiting()
            throw e
        } catch (e: Exception) {
            stopWaiting()
            say(getString(R.string.error_prefix, e.javaClass.simpleName), listOf(e.message.orEmpty(), diagnostics()).filter { it.isNotEmpty() }.joinToString("\n"))
        }
    }

    private fun askByVoice() {
        if (!ready()) return
        listen(
            onText = { captureAndAsk(Mode.AUTO, it) },
            onSilence = { captureAndAsk(Mode.AUTO, null) },
        )
    }

    private fun followUp() {
        if (!ready()) return
        if (turns.isEmpty()) { say(getString(R.string.no_image)); return }
        val image = lastImage
        listen(
            onText = { q ->
                busy = true
                lifecycleScope.launch {
                    try {
                        val attempt = turns + Turn(true, "سؤال آخر عن الصورة نفسها: $q")
                        // الجلسة المباشرة ما زالت تحمل الصورة؛ وإن انتهت يُعاد السؤال بالمسار النصي.
                        val live = liveCurrent?.takeIf { it.state == LiveSession.State.READY && liveEnabled() }
                        if (live == null || !runLive(live, null, attempt, "")) send(image, attempt)
                    } finally { busy = false }
                }
            },
            onSilence = { say(getString(R.string.not_heard_follow)) },
        )
    }

    // ---------- المحاضرة ----------

    /** قراءات السبورة تُحفظ نصًا في الهاتف، وتبدأ محاضرة جديدة إذا مضت ست ساعات على آخر لقطة. */
    private fun boardReadings(): List<String> {
        if (System.currentTimeMillis() - prefs.getLong("boardAt", 0) > 6 * 3600_000L) return emptyList()
        val arr = org.json.JSONArray(prefs.getString("board", "[]"))
        return List(arr.length()) { arr.getString(it) }
    }

    private fun addBoardReading(text: String) {
        val arr = org.json.JSONArray(boardReadings() + text)
        prefs.edit().putString("board", arr.toString()).putLong("boardAt", System.currentTimeMillis()).apply()
    }

    private fun summarizeLecture() {
        if (!ready()) return
        val readings = boardReadings()
        if (readings.isEmpty()) { say(getString(R.string.no_board)); return }
        busy = true
        speaker.stop()
        lifecycleScope.launch {
            try { send(null, listOf(Turn(true, BoardPrompt.summary(readings)))) } finally { busy = false }
        }
    }

    // ---------- الاستماع ----------

    private fun listen(onText: (String) -> Unit, onSilence: () -> Unit) {
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            say(getString(R.string.need_mic))
            permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { say(getString(R.string.no_speech_service)); return }
        speaker.stop()
        binding.status.text = getString(R.string.listening)
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                if (text.isNullOrEmpty()) onSilence() else onText(text)
            }
            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> onSilence()
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> say(getString(R.string.error_network))
                    else -> say(getString(R.string.no_speech_service))
                }
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-IQ")
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-IQ")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        // نغمة قصيرة تُعلم المستخدم ببدء الاستماع، ثم يبدأ التسجيل بعد انتهائها.
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        handler.postDelayed({ rec.startListening(intent) }, 300)
    }

    // ---------- الضوء والإعدادات ----------

    private fun toggleTorch() {
        val wanted = !torchOn
        if (source?.setTorch(wanted) == true) {
            torchOn = wanted
            say(getString(if (wanted) R.string.torch_on else R.string.torch_off))
        }
    }

    private val speeds = floatArrayOf(1.0f, 1.2f, 1.4f, 1.7f)

    private fun showSettings() {
        speaker.stop()
        val pad = (16 * resources.displayMetrics.density).toInt()
        fun field(hintRes: Int, value: String, password: Boolean = false) = EditText(this).apply {
            hint = getString(hintRes)
            inputType = InputType.TYPE_CLASS_TEXT or
                (if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            setText(value)
            textDirection = View.TEXT_DIRECTION_LTR
        }
        fun label(res: Int) = TextView(this).apply { text = getString(res); textSize = 15f; setPadding(0, pad / 2, 0, 0) }
        val key = field(R.string.settings_key_hint, apiKey(), password = true)
        val shownModel = model()
        val model = field(R.string.settings_model_hint, shownModel)
        val natural = CheckBox(this).apply {
            text = getString(R.string.settings_natural_voice)
            isChecked = prefs.getBoolean("naturalVoice", true)
        }
        val voice = field(R.string.settings_voice_hint, prefs.getString("voice", "").orEmpty().ifEmpty { CloudVoice.DEFAULT_VOICE })
        val speed = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                resources.getStringArray(R.array.speed_names)
            )
            val current = prefs.getFloat("speed", 1.2f)
            setSelection(speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - current) } ?: 1)
            contentDescription = getString(R.string.settings_speed)
        }
        val aloud = CheckBox(this).apply {
            text = getString(R.string.settings_quran_aloud)
            isChecked = prefs.getBoolean("quranAloud", true)
        }
        val live = CheckBox(this).apply {
            text = getString(R.string.settings_live)
            isChecked = prefs.getBoolean("live", true)
        }
        val diag = CheckBox(this).apply {
            text = getString(R.string.settings_diagnostics)
            isChecked = prefs.getBoolean("diagnostics", true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(label(R.string.settings_key_hint)); addView(key)
            addView(label(R.string.settings_model_hint)); addView(model)
            addView(label(R.string.settings_speed)); addView(speed)
            addView(live)
            addView(natural)
            addView(label(R.string.settings_voice_hint)); addView(voice)
            addView(aloud)
            addView(diag)
            addView(label(R.string.settings_note))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.edit()
                    .putString("key", key.text.toString().trim())
                    .putString("model", model.text.toString().trim())
                    .putBoolean("modelPinned", prefs.getBoolean("modelPinned", false) || model.text.toString().trim() != shownModel)
                    .putString("voice", voice.text.toString().trim())
                    .putBoolean("naturalVoice", natural.isChecked)
                    .putFloat("speed", speeds[speed.selectedItemPosition])
                    .putBoolean("quranAloud", aloud.isChecked)
                    .putBoolean("diagnostics", diag.isChecked)
                    .putBoolean("live", live.isChecked)
                    .apply()
                speaker.settingsChanged()
                liveFailures = 0
                liveSpare?.close(); liveSpare = null
                prepareLive()
                say(getString(R.string.saved))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        speaker.shutdown()
        shutter.release()
        super.onDestroy()
    }
}
