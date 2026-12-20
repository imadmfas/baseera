package com.murshiduk.baseera

import org.json.JSONArray
import org.json.JSONObject

/**
 * يجمع أجزاء الجواب المبثوثة ويخرجها مقاطع تامة الجمل، حتى يبدأ النطق قبل اكتمال الجواب.
 * أول مقطع قصير ليبدأ الصوت سريعًا، وما بعده أطول ليقلّ عدد طلبات توليد الصوت.
 * وسم الآيات [[Q ...]] لا يُقطع أبدًا.
 */
class SentenceBuffer(private val firstMin: Int = 25, private val laterMin: Int = 140) {
    private val sb = StringBuilder()
    private var emittedAny = false

    fun add(delta: String): List<String> {
        sb.append(delta)
        val out = mutableListOf<String>()
        while (true) {
            val cut = cutPoint() ?: break
            out.add(sb.substring(0, cut)); sb.delete(0, cut); emittedAny = true
        }
        return out
    }

    fun flush(): List<String> {
        val rest = sb.toString(); sb.clear()
        return if (rest.isBlank()) emptyList() else listOf(rest)
    }

    private fun cutPoint(): Int? {
        val min = if (emittedAny) laterMin else firstMin
        var i = min
        while (i < sb.length) {
            val c = sb[i]
            if ((c == '.' || c == '؟' || c == '!' || c == '\n' || c == '؛') && i + 1 < sb.length) {
                // النقطة بين رقمين جزء من عدد، مثل 2.5
                val decimal = c == '.' && i > 0 && sb[i - 1].isDigit() && sb[i + 1].isDigit()
                val head = sb.substring(0, i + 1)
                val openTag = head.lastIndexOf("[[") > head.lastIndexOf("]]")
                if (!decimal && !openTag) return i + 1
            }
            i++
        }
        return null
    }
}

/** طلب الصوت الطبيعي من Gemini TTS (واجهة Interactions) وتحليل بثّه. */
object CloudVoice {
    const val URL = "https://generativelanguage.googleapis.com/v1beta/interactions"
    const val DEFAULT_MODEL = "gemini-3.8-flash-lite-tts"
    const val DEFAULT_VOICE = "Kore"
    const val SAMPLE_RATE = 24000
    private const val STYLE = "Natural, warm, clear Arabic narration at a conversational pace, like a helpful companion."

    fun buildRequest(text: String, model: String, voice: String): JSONObject {
        val content = JSONObject().put("type", "text").put("text", text)
            .put("annotations", JSONArray().put(JSONObject().put("type", "speech_metadata").put("style", STYLE)))
        return JSONObject()
            .put("model", model)
            .put("input", JSONArray().put(JSONObject().put("type", "user_input").put("content", JSONArray().put(content))))
            .put("response_format", JSONObject().put("type", "audio"))
            .put("generation_config", JSONObject().put("speech_config", JSONArray().put(JSONObject().put("voice", voice))))
            .put("stream", true)
    }

    /** يعيد الصوت (base64) من حدث بثّ واحد، أو null إن لم يحمل صوتًا. يرمي عند حدث خطأ. */
    fun audioOf(eventJson: String): String? {
        val json = try { JSONObject(eventJson.trim()) } catch (e: Exception) { return null }
        json.optJSONObject("error")?.let { throw VisionException(it.optString("message", "خطأ في توليد الصوت")) }
        val delta = json.optJSONObject("delta") ?: return null
        if (delta.optString("type") != "audio") return null
        return delta.optString("data").ifEmpty { null }
    }

    /** الرد غير المبثوث: آخر مقطع صوتي في خطوات model_output (WAV بترويسة). */
    fun unaryAudioOf(body: String): String? {
        val json = try { JSONObject(body.trim()) } catch (e: Exception) { return null }
        json.optJSONObject("error")?.let { throw VisionException(it.optString("message", "خطأ في توليد الصوت")) }
        val steps = json.optJSONArray("steps") ?: return null
        var found: String? = null
        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            if (step.optString("type") != "model_output") continue
            val content = step.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val c = content.getJSONObject(j)
                if (c.optString("type") == "audio") found = c.optString("data").ifEmpty { found }
            }
        }
        return found
    }
}
