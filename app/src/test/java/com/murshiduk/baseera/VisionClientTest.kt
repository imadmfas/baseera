package com.murshiduk.baseera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionClientTest {

    @Test
    fun imageGoesOnlyWithFirstTurn() {
        val turns = listOf(Turn(true, "س1"), Turn(false, "ج1"), Turn(true, "س2"))
        val contents = VisionClient.buildRequest("QUJD", turns).getJSONArray("contents")
        assertEquals(3, contents.length())
        val first = contents.getJSONObject(0)
        assertEquals("user", first.getString("role"))
        assertEquals("QUJD", first.getJSONArray("parts").getJSONObject(0).getJSONObject("inline_data").getString("data"))
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        val last = contents.getJSONObject(2).getJSONArray("parts")
        assertEquals(1, last.length())
        assertEquals("س2", last.getJSONObject(0).getString("text"))
    }

    @Test
    fun requestCarriesSystemInstruction() {
        val req = VisionClient.buildRequest("QUJD", listOf(Turn(true, "س")))
        val sys = req.getJSONObject("system_instruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(sys.contains("بصيرة"))
        assertTrue(sys.contains("لا تقترح جرعة"))
    }

    @Test
    fun parsesAnswerAndStripsMarkup() {
        val body = """{"candidates":[{"content":{"parts":[{"text":"تفكير","thought":true},{"text":"**لافتة.** مكتوب عليها: عمادة الكلية"}]}}]}"""
        assertEquals("لافتة. مكتوب عليها: عمادة الكلية", VisionClient.parseResponse(body))
    }

    @Test
    fun surfacesServiceError() {
        val e = assertThrows(VisionException::class.java) {
            VisionClient.parseResponse("""{"error":{"code":400,"message":"API key not valid"}}""")
        }
        assertEquals("API key not valid", e.message)
    }

    @Test
    fun emptyOrBlockedAnswerIsAnError() {
        assertThrows(VisionException::class.java) { VisionClient.parseResponse("""{"candidates":[]}""") }
        assertThrows(VisionException::class.java) { VisionClient.parseResponse("not json") }
    }

    @Test
    fun userTextCarriesModeDateAndSpokenRequest() {
        val med = Prompts.userText(Mode.MEDICINE, null, "2026-12-20")
        assertTrue(med.contains("الدواء") && med.contains("2026-12-20"))
        val auto = Prompts.userText(Mode.AUTO, " شكد هاي الفلوس ", "2026-12-20")
        assertTrue(auto.endsWith("شكد هاي الفلوس"))
        assertFalse(Prompts.userText(Mode.READ, "  ", "2026-12-20").contains("طلب المستخدم"))
    }

    @Test
    fun textOnlyRequestHasNoImage() {
        val parts = VisionClient.buildRequest(null, listOf(Turn(true, "لخّص")))
            .getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals(1, parts.length())
        assertFalse(parts.getJSONObject(0).has("inline_data"))
    }

    private val verses = mapOf((112 to 1) to "آ1", (112 to 2) to "آ2", (112 to 3) to "آ3", (112 to 4) to "آ4")
    private fun expand(a: String, aloud: Boolean = true) =
        QuranTags.expand(a, { s, v -> verses[s to v] }, { if (it == 112) "الإخلاص" else null }, aloud)

    @Test
    fun quranTagIsReplacedByStoredText() {
        val r = expand("صفحة مصحف. [[Q 112:1-4]] رقم الصفحة 604.")
        assertTrue(r.display.contains("سورة الإخلاص، من الآية 1 إلى الآية 4."))
        assertTrue(r.display.contains("آ1 ۝ آ2 ۝ آ3 ۝ آ4"))
        assertTrue(r.speech.contains("آ1. آ2. آ3. آ4"))
        assertTrue(r.display.endsWith("رقم الصفحة 604."))
        assertFalse(r.display.contains("[["))
    }

    @Test
    fun quranTextStaysOnScreenOnlyWhenReadingAloudIsOff() {
        val r = expand("[[Q 112:2]]", aloud = false)
        assertTrue(r.display.contains("آ2"))
        assertFalse(r.speech.contains("آ2"))
        assertTrue(r.speech.contains("سورة الإخلاص، الآية 2."))
    }

    @Test
    fun invalidQuranReferenceNeverInventsText() {
        for (bad in listOf("[[Q 112:3-9]]", "[[Q 200:1]]", "[[Q 112:4-2]]", "[[Q 112:0]]")) {
            val r = expand(bad)
            assertEquals(QuranTags.UNKNOWN, r.display)
            assertEquals(QuranTags.UNKNOWN, r.speech)
        }
        assertEquals("نص عادي", expand("نص عادي").display)
    }

    @Test
    fun everyModeHasItsOwnRequestHead() {
        val heads = Mode.values().map { Prompts.userText(it, null, "2026-12-20").lineSequence().first() }
        assertEquals(heads.size, heads.toSet().size)
        assertTrue(BoardPrompt.summary(listOf("أ", "ب")).contains("اللقطة 2"))
    }

    private val busy = """{"error":{"code":503,"message":"This model is currently experiencing high demand.","status":"UNAVAILABLE"}}"""
    private fun kindOf(body: String) = assertThrows(VisionException::class.java) { VisionClient.parseResponse(body) }.kind

    @Test
    fun classifiesServiceErrors() {
        assertEquals(Failure.OVERLOADED, kindOf(busy))
        assertEquals(Failure.QUOTA, kindOf("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"quota"}}"""))
        assertEquals(Failure.BAD_MODEL, kindOf("""{"error":{"code":404,"status":"NOT_FOUND","message":"no model"}}"""))
        assertEquals(Failure.BAD_KEY, kindOf("""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"API key not valid"}}"""))
    }

    @Test
    fun movesToNextModelWhenPrimaryIsBusySlowOrOutOfQuota() {
        for (kind in listOf(Failure.OVERLOADED, Failure.TIMEOUT, Failure.QUOTA)) {
            val calls = mutableListOf<String>(); val trace = Trace()
            val r = VisionClient.tryModels(listOf("a", "b", "c"), trace) { m ->
                calls.add(m)
                if (m == "a") throw VisionException("x", kind) else "ok"
            }
            assertEquals("ok", r)
            assertEquals(listOf("a", "b"), calls)
            assertEquals("b", trace.model)
            assertEquals(1, trace.notes.size)
        }
    }

    @Test
    fun primaryErrorIsReportedWhenEveryFallbackFails() {
        val e = assertThrows(VisionException::class.java) {
            VisionClient.tryModels(listOf("a", "b", "c")) { m ->
                if (m == "a") throw VisionException("busy", Failure.OVERLOADED) else throw VisionException("no model", Failure.BAD_MODEL)
            }
        }
        assertEquals(Failure.OVERLOADED, e.kind)
    }

    @Test
    fun keyOrModelErrorOnPrimaryStopsAtOnce() {
        for (kind in listOf(Failure.BAD_KEY, Failure.BAD_MODEL, Failure.OTHER)) {
            var n = 0
            val e = assertThrows(VisionException::class.java) {
                VisionClient.tryModels(listOf("a", "b")) { n++; throw VisionException("x", kind) }
            }
            assertEquals(kind, e.kind)
            assertEquals(1, n)
        }
    }

    @Test
    fun modelOrderStartsWithConfiguredAndHasNoDuplicates() {
        val order = VisionClient.modelOrder("gemini-3.5-flash")
        assertEquals("gemini-3.5-flash", order.first())
        assertEquals(order.size, order.toSet().size)
        assertTrue(order.containsAll(VisionClient.FALLBACK_MODELS))
    }

    @Test
    fun fastThinkingIsOptIn() {
        val t = listOf(Turn(true, "س"))
        assertFalse(VisionClient.buildRequest(null, t).getJSONObject("generationConfig").has("thinkingConfig"))
        assertEquals(
            "minimal",
            VisionClient.buildRequest(null, t, true).getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )
    }

    @Test
    fun streamChunksYieldTextAndErrors() {
        assertEquals("جزء", VisionClient.chunkText("""{"candidates":[{"content":{"parts":[{"text":"جزء"}]}}]}"""))
        assertEquals("", VisionClient.chunkText("""{"usageMetadata":{}}"""))
        val e = assertThrows(VisionException::class.java) { VisionClient.chunkText("[" + busy + "]") }
        assertEquals(Failure.OVERLOADED, e.kind)
        assertEquals(Failure.BAD_REQUEST, kindOf("""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"Unknown name thinkingConfig"}}"""))
    }

    @Test
    fun sentenceBufferEmitsWholeSentencesEarly() {
        val b = SentenceBuffer(firstMin = 10, laterMin = 30)
        assertTrue(b.add("هذا دواء باراسيتامول").isEmpty())
        val first = b.add(" بتركيز 2.5 غرام. ثم ")
        assertEquals(listOf("هذا دواء باراسيتامول بتركيز 2.5 غرام."), first)
        assertTrue(b.add("تاريخ").isEmpty())
        assertEquals(listOf(" ثم تاريخ"), b.flush())
        assertTrue(b.flush().isEmpty())
    }

    @Test
    fun sentenceBufferNeverSplitsQuranTag() {
        val b = SentenceBuffer(firstMin = 5, laterMin = 5)
        val out = b.add("صفحة مصحف [[Q 2:255") + b.add("-257]] انتهى. بعده") + b.flush()
        assertEquals("صفحة مصحف [[Q 2:255-257]] انتهى. بعده", out.joinToString(""))
        assertTrue(out.none { it.contains("[[") && !it.contains("]]") })
    }

    @Test
    fun cloudVoiceRequestAndEvents() {
        val r = CloudVoice.buildRequest("مرحبا", "m-tts", "Kore")
        assertTrue(r.getBoolean("stream"))
        assertEquals("audio", r.getJSONObject("response_format").getString("type"))
        assertEquals("Kore", r.getJSONObject("generation_config").getJSONArray("speech_config").getJSONObject(0).getString("voice"))
        val c = r.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0)
        assertEquals("مرحبا", c.getString("text"))
        assertEquals("QUJD", CloudVoice.audioOf("""{"event_type":"step.delta","delta":{"type":"audio","data":"QUJD"}}"""))
        assertEquals(null, CloudVoice.audioOf("""{"event_type":"step.start"}"""))
        assertThrows(VisionException::class.java) { CloudVoice.audioOf("""{"error":{"message":"no access"}}""") }
        assertEquals("V0FW", CloudVoice.unaryAudioOf("""{"steps":[{"type":"model_output","content":[{"type":"audio","data":"V0FW"}]}]}"""))
    }

    @Test
    fun liveMessagesHaveTheDocumentedShape() {
        val setup = LiveProtocol.setup("gemini-3.8-live", "Kore", "sys").getJSONObject("setup")
        assertEquals("models/gemini-3.8-live", setup.getString("model"))
        val gen = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals("Kore", gen.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        assertTrue(setup.has("outputAudioTranscription"))
        val video = LiveProtocol.frame("QUJD").getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", video.getString("mimeType"))
        assertEquals("QUJD", video.getString("data"))
        assertEquals("س", LiveProtocol.text("س").getJSONObject("realtimeInput").getString("text"))
    }

    @Test
    fun liveServerFramesAreParsed() {
        assertTrue(LiveProtocol.parse("""{"setupComplete":{}}""").setupComplete)
        val ev = LiveProtocol.parse(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"QUJD"}}]},"outputTranscription":{"text":"هذه ورقة"}}}"""
        )
        assertEquals(listOf("QUJD"), ev.audio)
        assertEquals("هذه ورقة", ev.text)
        assertFalse(ev.turnComplete)
        assertTrue(LiveProtocol.parse("""{"serverContent":{"turnComplete":true}}""").turnComplete)
        assertTrue(LiveProtocol.parse("""{"goAway":{"timeLeft":"5s"}}""").goAway)
        assertEquals("bad", LiveProtocol.parse("""{"error":{"message":"bad"}}""").error)
        assertEquals(LiveEvent(), LiveProtocol.parse("not json"))
    }

    @Test
    fun liveSystemPromptNeverAsksForQuranTagsOrRecitation() {
        val live = Prompts.LIVE_SYSTEM
        assertFalse(live.contains("[[Q"))
        assertFalse(live.contains("الوسم"))
        assertTrue(live.contains("فلا تتلُ ألفاظ الآيات"))
        assertTrue(live.contains("لا تقترح جرعة"))
        assertTrue(Prompts.SYSTEM.contains("[[Q 2:255-257]]"))
    }
}
