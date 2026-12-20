package com.murshiduk.baseera

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** دور في المحادثة: سؤال المستخدم أو جواب النموذج. */
data class Turn(val fromUser: Boolean, val text: String)

class VisionException(message: String) : Exception(message)

/**
 * عميل نموذج الرؤية (Gemini API).
 * نسخة الاختبار ترسل الطلب من الهاتف مباشرة بمفتاح يدخله صاحب الهاتف.
 * قبل النشر العام يُنقل النداء إلى خادم وسيط حتى يبقى المفتاح خارج التطبيق.
 */
object VisionClient {

    const val DEFAULT_MODEL = "gemini-3.6-flash"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"

    /** يبني جسم الطلب. الصورة ترافق أول دور للمستخدم فقط، وتغيب في الطلبات النصية كتلخيص المحاضرة. */
    fun buildRequest(imageBase64: String?, turns: List<Turn>): JSONObject {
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
            .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 4096))
    }

    /** يستخرج نص الجواب، أو يرمي خطأ برسالة مفهومة. */
    fun parseResponse(body: String): String {
        val json = try { JSONObject(body) } catch (e: Exception) { throw VisionException("رد غير مفهوم من الخدمة") }
        json.optJSONObject("error")?.let { throw VisionException(it.optString("message", "خطأ من الخدمة")) }
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val reason = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw VisionException(if (reason.isNotEmpty()) "رفضت الخدمة الطلب: $reason" else "لم يصل جواب من الخدمة")
        }
        val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (!p.optBoolean("thought", false)) sb.append(p.optString("text"))
        }
        val text = cleanForSpeech(sb.toString())
        if (text.isEmpty()) throw VisionException("وصل جواب فارغ من الخدمة")
        return text
    }

    /** يزيل رموز التنسيق التي يقرؤها محرك النطق حرفيًا. */
    fun cleanForSpeech(s: String): String =
        s.replace(Regex("[*#`_>|]"), "").replace(Regex("[ \\t]+"), " ").replace(Regex("\\n{3,}"), "\n\n").trim()

    /** نداء شبكي حاجب؛ يُستدعى من خيط خلفي. */
    @Throws(IOException::class, VisionException::class)
    fun ask(apiKey: String, model: String, imageBase64: String?, turns: List<Turn>): String {
        val conn = URL("$BASE$model:generateContent").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(buildRequest(imageBase64, turns).toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && body.isEmpty()) throw VisionException("رمز الخطأ $code")
            return parseResponse(body)
        } finally {
            conn.disconnect()
        }
    }
}
