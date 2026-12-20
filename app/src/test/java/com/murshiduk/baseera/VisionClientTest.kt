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
    fun retriesWhenBusyThenSucceeds() {
        val calls = mutableListOf<String>(); val waits = mutableListOf<Long>()
        val r = VisionClient.withRetry("m", { waits.add(it) }) { model ->
            calls.add(model)
            if (calls.size < 3) throw VisionException("busy", Failure.OVERLOADED) else "ok"
        }
        assertEquals("ok", r)
        assertEquals(listOf("m", "m", "m"), calls)
        assertEquals(2, waits.size)
    }

    @Test
    fun fallsBackToSecondModelWhenFirstStaysBusy() {
        val calls = mutableListOf<String>()
        val r = VisionClient.withRetry("m", {}) { model ->
            calls.add(model)
            if (model == "m") throw VisionException("busy", Failure.OVERLOADED) else "ok"
        }
        assertEquals("ok", r)
        assertEquals(listOf("m", "m", "m", VisionClient.FALLBACK_MODEL), calls)
    }

    @Test
    fun reportsBusyWhenFallbackIsUnavailableAndNeverRetriesOtherErrors() {
        val e = assertThrows(VisionException::class.java) {
            VisionClient.withRetry("m", {}) { model ->
                if (model == "m") throw VisionException("busy", Failure.OVERLOADED)
                else throw VisionException("no model", Failure.BAD_MODEL)
            }
        }
        assertEquals(Failure.OVERLOADED, e.kind)
        var n = 0
        assertThrows(VisionException::class.java) {
            VisionClient.withRetry("m", {}) { n++; throw VisionException("key", Failure.BAD_KEY) }
        }
        assertEquals(1, n)
    }
}
