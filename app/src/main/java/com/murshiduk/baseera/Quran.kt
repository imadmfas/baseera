package com.murshiduk.baseera

import android.content.Context

/**
 * نص المصحف المضمَّن في التطبيق (Tanzil Quran Text, Simple, v1.1 — tanzil.net).
 * النموذج لا يكتب ألفاظ الآيات؛ يكتب وسمًا يحدد الموضع، والتطبيق يضع النص الموثّق مكانه.
 */
class QuranStore(private val context: Context) {
    private val verses: Map<Long, String> by lazy {
        val map = HashMap<Long, String>(8192)
        context.assets.open("quran-simple.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val a = line.indexOf('|'); val b = line.indexOf('|', a + 1)
                if (a < 0 || b < 0) continue
                val s = line.substring(0, a).toIntOrNull() ?: continue
                val v = line.substring(a + 1, b).toIntOrNull() ?: continue
                map[key(s, v)] = line.substring(b + 1)
            }
        }
        map
    }
    private val names: List<String> by lazy {
        context.assets.open("surah-names.txt").bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
    }

    private fun key(s: Int, v: Int) = s * 1000L + v
    fun verse(surah: Int, ayah: Int): String? = verses[key(surah, ayah)]
    fun name(surah: Int): String? = names.getOrNull(surah - 1)
}

/** نص للعرض على الشاشة ونص للنطق؛ قد يختلفان إذا اختار المستخدم ألا تُنطق الآيات بالصوت الآلي. */
data class Spoken(val display: String, val speech: String)

object QuranTags {
    private val TAG = Regex("""\[\[\s*Q\s+(\d{1,3})\s*:\s*(\d{1,3})(?:\s*-\s*(\d{1,3}))?\s*]]""")
    const val UNKNOWN = "آيات قرآنية لم أتمكن من تحديد موضعها"

    fun expand(
        answer: String,
        verse: (Int, Int) -> String?,
        name: (Int) -> String?,
        readAloud: Boolean,
    ): Spoken {
        val display = StringBuilder(); val speech = StringBuilder()
        var last = 0
        for (m in TAG.findAll(answer)) {
            val before = answer.substring(last, m.range.first)
            display.append(before); speech.append(before)
            last = m.range.last + 1
            val s = m.groupValues[1].toInt()
            val from = m.groupValues[2].toInt()
            val to = m.groupValues[3].toIntOrNull() ?: from
            val surah = name(s)
            val texts = if (surah != null && from in 1..to) (from..to).map { verse(s, it) } else listOf(null)
            if (surah == null || texts.any { it == null }) {
                display.append(UNKNOWN); speech.append(UNKNOWN)
                continue
            }
            val where = if (from == to) "سورة $surah، الآية $from." else "سورة $surah، من الآية $from إلى الآية $to."
            val body = texts.joinToString(" ۝ ")
            display.append(where).append('\n').append(body).append('\n')
            speech.append(where).append('\n')
            if (readAloud) speech.append(texts.joinToString(". ")).append('\n')
        }
        val tail = answer.substring(last)
        display.append(tail); speech.append(tail)
        return Spoken(display.toString().trim(), speech.toString().trim())
    }
}
