package com.murshiduk.baseera

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** دور في المحادثة: سؤال المستخدم أو جواب النموذج. */
data class Turn(val fromUser: Boolean, val text: String)

/** نوع الخطأ يحدد التصرف: الازدحام يُعاد معه الطلب، وتجاوز الحصة ينتظر، والباقي يُعرض. */
enum class Failure { OVERLOADED, QUOTA, BAD_KEY, BAD_MODEL, BAD_REQUEST, OTHER }

class VisionException(message: String, val kind: Failure = Failure.OTHER) : Exception(message)

/**
 * عميل نموذج الرؤية (Gemini API).
 * نسخة الاختبار ترسل الطلب من الهاتف مباشرة بمفتاح يدخله صاحب الهاتف.
 * قبل النشر العام يُنقل النداء إلى خادم وسيط حتى يبقى المفتاح خارج التطبيق.
 */
object VisionClient {

    const val DEFAULT_MODEL = "gemini-3.6-flash"
    /** نموذج بديل يُجرَّب إذا بقي النموذج الأساسي مزدحمًا. */
    const val FALLBACK_MODEL = "gemini-3.5-flash"
    private val RETRY_DELAYS_MS = longArrayOf(1500, 3500)
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"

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

    /** يستخرج نص الجواب، أو يرمي خطأ برسالة مفهومة. */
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
            error.optInt("code") == 429 || status == "RESOURCE_EXHAUSTED" -> Failure.QUOTA
            error.optInt("code") == 404 || status == "NOT_FOUND" -> Failure.BAD_MODEL
            message.contains("API key", ignoreCase = true) || status == "PERMISSION_DENIED" || status == "UNAUTHENTICATED" -> Failure.BAD_KEY
            error.optInt("code") == 400 || status == "INVALID_ARGUMENT" -> Failure.BAD_REQUEST
            else -> Failure.OTHER
        }
    }

    /**
     * يعيد المحاولة عند ازدحام الخدمة، ثم ينتقل إلى النموذج البديل.
     * [once] ينفّذ نداءً واحدًا لنموذج معيّن، و[pause] ينتظر؛ فُصلا حتى يُختبر المنطق دون شبكة.
     */
    fun <T> withRetry(model: String, pause: (Long) -> Unit = { Thread.sleep(it) }, once: (String) -> T): T {
        var overloaded: VisionException? = null
        for (candidate in listOf(model, FALLBACK_MODEL).distinct()) {
            for (attempt in 0..RETRY_DELAYS_MS.size) {
                try {
                    return once(candidate)
                } catch (e: VisionException) {
                    when {
                        e.kind == Failure.OVERLOADED -> overloaded = e
                        // النموذج البديل غير متاح لهذا المفتاح: يبقى خطأ الازدحام هو المعروض.
                        overloaded != null && candidate != model -> throw overloaded
                        else -> throw e
                    }
                    if (attempt < RETRY_DELAYS_MS.size) pause(RETRY_DELAYS_MS[attempt])
                }
            }
        }
        throw overloaded ?: VisionException("تعذر الوصول إلى الخدمة")
    }

    /** يزيل رموز التنسيق التي يقرؤها محرك النطق حرفيًا. */
    fun cleanForSpeech(s: String): String =
        s.replace(Regex("[*#`_>|]"), "").replace(Regex("[ \\t]+"), " ").replace(Regex("\\n{3,}"), "\n\n").trim()

    /** نماذج رفضت إعداد التفكير الأدنى؛ تُطلب بعدها دونه. */
    private val noFastThinking = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * نداء شبكي حاجب يبثّ الجواب أجزاءً عبر [onDelta] فور وصولها، ويعيد النص الكامل.
     * يُستدعى من خيط خلفي.
     */
    @Throws(IOException::class, VisionException::class)
    fun ask(apiKey: String, model: String, imageBase64: String?, turns: List<Turn>, onDelta: (String) -> Unit = {}): String {
        var emitted = false
        val guarded: (String) -> Unit = { emitted = true; onDelta(it) }
        return withRetry(model) { m ->
            try {
                try {
                    askOnce(apiKey, m, imageBase64, turns, m !in noFastThinking, guarded)
                } catch (e: VisionException) {
                    if (e.kind != Failure.BAD_REQUEST || m in noFastThinking || emitted) throw e
                    noFastThinking.add(m)
                    askOnce(apiKey, m, imageBase64, turns, false, guarded)
                }
            } catch (e: VisionException) {
                // بعد بدء النطق لا تُعاد المحاولة، حتى لا يتكرر الكلام.
                if (emitted && e.kind == Failure.OVERLOADED) throw VisionException(e.message ?: "", Failure.OTHER) else throw e
            }
        }
    }

    private fun askOnce(
        apiKey: String, model: String, imageBase64: String?, turns: List<Turn>,
        fastThinking: Boolean, onDelta: (String) -> Unit,
    ): String {
        val conn = URL("$BASE$model:streamGenerateContent?alt=sse").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use {
                it.write(buildRequest(imageBase64, turns, fastThinking).toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (body.isEmpty()) {
                    throw VisionException("رمز الخطأ $code", if (code == 503) Failure.OVERLOADED else if (code == 429) Failure.QUOTA else Failure.OTHER)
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
