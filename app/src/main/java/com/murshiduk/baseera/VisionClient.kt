package com.murshiduk.baseera

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** دور في المحادثة: سؤال المستخدم أو جواب النموذج. */
data class Turn(val fromUser: Boolean, val text: String)

/** نوع الخطأ يحدد التصرف: الازدحام والتأخر ينقلان الطلب إلى نموذج آخر، والباقي يُعرض. */
enum class Failure { OVERLOADED, TIMEOUT, QUOTA, BAD_KEY, BAD_MODEL, BAD_REQUEST, OTHER }

class VisionException(message: String, val kind: Failure = Failure.OTHER) : Exception(message)

/** سجل زمني للطلب يُعرض على الشاشة في نسخ الاختبار، لمعرفة أين يذهب الوقت. */
class Trace {
    val notes = mutableListOf<String>()
    var model: String = ""
    /** زمن إرسال الطلب والصورة في آخر محاولة. */
    var uploadMs: Long = -1
    var firstByteMs: Long = -1
    var totalMs: Long = -1
}

/**
 * عميل نموذج الرؤية (Gemini API).
 * نسخة الاختبار ترسل الطلب من الهاتف مباشرة بمفتاح يدخله صاحب الهاتف.
 * قبل النشر العام يُنقل النداء إلى خادم وسيط حتى يبقى المفتاح خارج التطبيق.
 */
object VisionClient {

    /** النموذج الخفيف هو الأساسي: أجاب في التجربة الميدانية خلال ثوانٍ حين كان الأكبر مزدحمًا. */
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    const val OLD_DEFAULT_MODEL = "gemini-3.6-flash"
    /** نماذج بديلة تُجرَّب بالترتيب إذا ازدحم النموذج الأساسي أو تأخر. */
    val FALLBACK_MODELS = listOf("gemini-3.6-flash", "gemini-3.5-flash")
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val CONNECT_TIMEOUT_MS = 8000
    /** أقصى انتظار لأول رد ولكل فجوة بين أجزاء البث؛ بعده يُجرَّب النموذج التالي. */
    private const val READ_TIMEOUT_MS = 12000
    private const val STICKY_MS = 10 * 60_000L

    /** يبني جسم الطلب. الصورة ترافق أول دور للمستخدم فقط، وتغيب في الطلبات النصية كتلخيص المحاضرة. */
    fun buildRequest(imageBase64: String?, turns: List<Turn>, fastThinking: Boolean = false): JSONObject {
        require(turns.isNotEmpty() && turns.first().fromUser) { "أول دور يجب أن يكون للمستخدم" }
        val contents = JSONArray()
        turns.forEachIndexed { i, t ->
            val parts = JSONArray()
            if (i == 0 && imageBase64 != null) {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", imageBase64)
                    )
                )
            }
            parts.put(JSONObject().put("text", t.text))
            contents.put(JSONObject().put("role", if (t.fromUser) "user" else "model").put("parts", parts))
        }
        return JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", Prompts.SYSTEM.trim()))))
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.2).put("maxOutputTokens", 4096).apply {
                    // أدنى مستوى تفكير يقصّر زمن الانتظار؛ المهمة قراءة ووصف لا تحتاج تفكيرًا طويلًا.
                    if (fastThinking) put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                }
            )
    }

    /** يستخرج نص رد كامل، أو يرمي خطأ برسالة مفهومة. */
    fun parseResponse(body: String): String {
        val text = cleanForSpeech(chunkText(body, requireCandidates = true))
        if (text.isEmpty()) throw VisionException("وصل جواب فارغ من الخدمة")
        return text
    }

    /**
     * نص جزء واحد من الرد (رد كامل أو حدث من أحداث البث). يرمي خطأ الخدمة إن وُجد.
     * أحداث البث قد تخلو من النص، فلا يُشترط فيها وجود مرشّحين.
     */
    fun chunkText(body: String, requireCandidates: Boolean = false): String {
        val trimmed = body.trim()
        val json = try {
            // نقطة البث ترجع الخطأ أحيانًا داخل مصفوفة.
            if (trimmed.startsWith("[")) JSONArray(trimmed).getJSONObject(0) else JSONObject(trimmed)
        } catch (e: Exception) { throw VisionException("رد غير مفهوم من الخدمة") }
        json.optJSONObject("error")?.let { throw VisionException(it.optString("message", "خطأ من الخدمة"), classify(it)) }
        val reason = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
        if (reason.isNotEmpty()) throw VisionException("رفضت الخدمة الطلب: $reason")
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            if (requireCandidates) throw VisionException("لم يصل جواب من الخدمة")
            return ""
        }
        val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (!p.optBoolean("thought", false)) sb.append(p.optString("text"))
        }
        return sb.toString()
    }

    private fun classify(error: JSONObject): Failure {
        val status = error.optString("status")
        val message = error.optString("message")
        return when {
            error.optInt("code") == 503 || status == "UNAVAILABLE" -> Failure.OVERLOADED
            error.optInt("code") == 504 || status == "DEADLINE_EXCEEDED" -> Failure.TIMEOUT
            error.optInt("code") == 429 || status == "RESOURCE_EXHAUSTED" -> Failure.QUOTA
            error.optInt("code") == 404 || status == "NOT_FOUND" -> Failure.BAD_MODEL
            message.contains("API key", ignoreCase = true) || status == "PERMISSION_DENIED" || status == "UNAUTHENTICATED" -> Failure.BAD_KEY
            error.optInt("code") == 400 || status == "INVALID_ARGUMENT" -> Failure.BAD_REQUEST
            else -> Failure.OTHER
        }
    }

    /**
     * يجرّب النماذج بالترتيب، كل واحد مرة واحدة.
     * النموذج الأساسي يُتجاوز عند الازدحام أو التأخر أو استنفاد حصته؛ وأي خطأ آخر منه يُعرض كما هو.
     * النماذج البديلة يُتجاوز أي خطأ منها، وإذا فشلت كلها يُعرض خطأ النموذج الأساسي.
     */
    fun <T> tryModels(models: List<String>, trace: Trace? = null, once: (String) -> T): T {
        var first: VisionException? = null
        for ((i, model) in models.withIndex()) {
            val started = System.currentTimeMillis()
            try {
                return once(model).also { trace?.model = model }
            } catch (e: VisionException) {
                trace?.notes?.add("$model: ${e.kind} بعد ${(System.currentTimeMillis() - started) / 100 / 10.0}ث")
                if (first == null) first = e
                val skippable = e.kind == Failure.OVERLOADED || e.kind == Failure.TIMEOUT || e.kind == Failure.QUOTA
                if (i == 0 && !skippable) throw e
            }
        }
        throw first ?: VisionException("لا يوجد نموذج لتجربته")
    }

    /** يفتح الاتصال بالخدمة مسبقًا، فيُعفى أول طلب من زمن المصافحة. يُستدعى من خيط خلفي. */
    fun prewarm() {
        try {
            val conn = URL(BASE).openConnection() as HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.responseCode
            (conn.errorStream ?: conn.inputStream)?.use { it.readBytes() }
        } catch (_: Exception) {
        }
    }

    /** يزيل رموز التنسيق التي يقرؤها محرك النطق حرفيًا. */
    fun cleanForSpeech(s: String): String =
        s.replace(Regex("[*#`_>|]"), "").replace(Regex("[ \\t]+"), " ").replace(Regex("\\n{3,}"), "\n\n").trim()

    /** نماذج رفضت إعداد التفكير الأدنى؛ تُطلب بعدها دونه. */
    private val noFastThinking = java.util.Collections.synchronizedSet(HashSet<String>())

    /** نموذج بديل نجح مؤخرًا بعد تعثّر الأساسي: يُبدأ به لعشر دقائق حتى لا تُدفع مهلة الانتظار في كل طلب. */
    @Volatile private var sticky: Pair<String, Long>? = null

    fun modelOrder(configured: String, now: Long = System.currentTimeMillis()): List<String> {
        val all = (listOf(configured) + FALLBACK_MODELS).distinct()
        val s = sticky
        return if (s != null && now - s.second < STICKY_MS && s.first in all) listOf(s.first) + (all - s.first) else all
    }

    /**
     * نداء شبكي حاجب يبثّ الجواب أجزاءً عبر [onDelta] فور وصولها، ويعيد النص الكامل.
     * يُستدعى من خيط خلفي.
     */
    @Throws(IOException::class, VisionException::class)
    fun ask(
        apiKey: String, model: String, imageBase64: String?, turns: List<Turn>,
        trace: Trace? = null, onDelta: (String) -> Unit = {},
    ): String {
        var emitted = false
        val started = System.currentTimeMillis()
        val guarded: (String) -> Unit = {
            if (!emitted) { emitted = true; trace?.firstByteMs = System.currentTimeMillis() - started }
            onDelta(it)
        }
        val order = modelOrder(model)
        val answer = tryModels(order, trace) { m ->
            try {
                try {
                    askOnce(apiKey, m, imageBase64, turns, m !in noFastThinking, guarded, trace)
                } catch (e: VisionException) {
                    if (e.kind != Failure.BAD_REQUEST || m in noFastThinking || emitted) throw e
                    noFastThinking.add(m)
                    trace?.notes?.add("$m: بلا إعداد التفكير")
                    askOnce(apiKey, m, imageBase64, turns, false, guarded, trace)
                }
            } catch (e: SocketTimeoutException) {
                // بعد بدء النطق لا يُنتقل إلى نموذج آخر، حتى لا يتكرر الكلام.
                throw VisionException("انتهت مهلة الانتظار", if (emitted) Failure.OTHER else Failure.TIMEOUT)
            } catch (e: VisionException) {
                if (emitted && e.kind != Failure.OTHER) throw VisionException(e.message ?: "", Failure.OTHER) else throw e
            }
        }
        trace?.totalMs = System.currentTimeMillis() - started
        val used = trace?.model.orEmpty()
        sticky = if (used.isNotEmpty() && used != model) used to System.currentTimeMillis() else null
        return answer
    }

    private fun askOnce(
        apiKey: String, model: String, imageBase64: String?, turns: List<Turn>,
        fastThinking: Boolean, onDelta: (String) -> Unit, trace: Trace? = null,
    ): String {
        val t0 = System.currentTimeMillis()
        val conn = URL("$BASE$model:streamGenerateContent?alt=sse").openConnection() as HttpURLConnection
        try {
            val payload = buildRequest(imageBase64, turns, fastThinking).toString().toByteArray(Charsets.UTF_8)
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(payload.size)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "text/event-stream")
            // بلا ضغط، حتى تصل أحداث البث فور صدورها ولا تتجمع في مخزن فكّ الضغط.
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(payload) }
            trace?.uploadMs = System.currentTimeMillis() - t0
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (body.isEmpty()) {
                    throw VisionException(
                        "رمز الخطأ $code",
                        when (code) { 503 -> Failure.OVERLOADED; 504 -> Failure.TIMEOUT; 429 -> Failure.QUOTA; else -> Failure.OTHER }
                    )
                }
                chunkText(body, requireCandidates = true)
                throw VisionException("رمز الخطأ $code")
            }
            val full = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val text = chunkText(line.substring(5))
                    if (text.isNotEmpty()) { full.append(text); onDelta(text) }
                }
            }
            if (full.isBlank()) throw VisionException("وصل جواب فارغ من الخدمة")
            return full.toString()
        } finally {
            conn.disconnect()
        }
    }
}
