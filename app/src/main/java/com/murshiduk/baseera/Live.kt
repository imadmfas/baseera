package com.murshiduk.baseera

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** ما يحمله إطار واحد من الخادم في الوضع المباشر. */
data class LiveEvent(
    val setupComplete: Boolean = false,
    val audio: List<String> = emptyList(),
    val text: String = "",
    val turnComplete: Boolean = false,
    val goAway: Boolean = false,
    val error: String? = null,
)

/** بناء رسائل Gemini Live وتحليل ردوده. دوال خالصة ليسهل اختبارها. */
object LiveProtocol {
    const val URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val DEFAULT_MODEL = "gemini-3.8-live"

    fun setup(model: String, voice: String, system: String): JSONObject = JSONObject().put(
        "setup",
        JSONObject()
            .put("model", "models/$model")
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    // أعلى دقة للصورة، حتى لا تُصغَّر اللقطة إلى حد يضيع معه التفصيل.
                    .put("mediaResolution", "MEDIA_RESOLUTION_HIGH")
                    .put(
                        "speechConfig",
                        JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))
                    )
            )
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            // نص ما ينطقه النموذج، ليُعرض على الشاشة لضعاف البصر ويُحفظ للأسئلة اللاحقة.
            .put("outputAudioTranscription", JSONObject())
    )

    fun frame(jpegBase64: String): JSONObject = JSONObject().put(
        "realtimeInput", JSONObject().put("video", JSONObject().put("data", jpegBase64).put("mimeType", "image/jpeg"))
    )

    fun text(text: String): JSONObject = JSONObject().put("realtimeInput", JSONObject().put("text", text))

    fun parse(message: String): LiveEvent {
        val json = try { JSONObject(message) } catch (e: Exception) { return LiveEvent() }
        json.optJSONObject("error")?.let { return LiveEvent(error = it.optString("message", "خطأ من الخدمة")) }
        val content = json.optJSONObject("serverContent")
        val audio = mutableListOf<String>()
        val parts = content?.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) for (i in 0 until parts.length()) {
            val data = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
            if (data.optString("mimeType").startsWith("audio/")) data.optString("data").takeIf { it.isNotEmpty() }?.let { audio.add(it) }
        }
        return LiveEvent(
            setupComplete = json.has("setupComplete"),
            audio = audio,
            text = content?.optJSONObject("outputTranscription")?.optString("text").orEmpty(),
            turnComplete = content?.optBoolean("turnComplete", false) ?: false,
            goAway = json.has("goAway"),
        )
    }
}

/**
 * جلسة واحدة مع Gemini Live: اتصال مفتوح يستقبل صورة وسؤالًا ويعيد الجواب صوتًا مباشرة،
 * فيُختصر مسار «تحليل ثم توليد صوت» إلى خطوة واحدة.
 */
class LiveSession(private val apiKey: String, private val model: String, private val voice: String) {
    enum class State { CONNECTING, READY, CLOSED }

    @Volatile var state = State.CONNECTING; private set
    @Volatile var error: String? = null; private set
    @Volatile var onEvent: ((LiveEvent) -> Unit)? = null
    @Volatile var onFailure: ((String) -> Unit)? = null
    private var socket: WebSocket? = null

    fun connect() {
        // المفتاح في ترويسة الطلب لا في العنوان.
        val request = Request.Builder().url(LiveProtocol.URL).header("x-goog-api-key", apiKey).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(LiveProtocol.setup(model, voice, Prompts.LIVE_SYSTEM).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                fail(if (reason.isNotBlank()) "$code $reason" else "أُغلقت الجلسة ($code)")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                fail(response?.let { "HTTP ${it.code} ${it.message}" } ?: (t.javaClass.simpleName + ": " + (t.message ?: "")))
            }
        })
    }

    private fun handle(message: String) {
        val event = LiveProtocol.parse(message)
        if (event.error != null) { fail(event.error); return }
        if (event.setupComplete && state == State.CONNECTING) state = State.READY
        onEvent?.invoke(event)
    }

    private fun fail(reason: String) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        error = reason
        onFailure?.invoke(reason)
    }

    /** يرسل الصورة (إن وُجدت) ثم النص الذي يطلب الجواب. */
    fun ask(jpegBase64: String?, text: String): Boolean {
        val s = socket ?: return false
        if (state != State.READY) return false
        if (jpegBase64 != null && !s.send(LiveProtocol.frame(jpegBase64).toString())) return false
        return s.send(LiveProtocol.text(text).toString())
    }

    fun close() {
        state = State.CLOSED
        onEvent = null; onFailure = null
        try { socket?.close(1000, null) } catch (_: Exception) {}
    }

    companion object {
        private val client by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }
    }
}
