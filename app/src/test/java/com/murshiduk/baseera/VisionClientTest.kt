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
}
