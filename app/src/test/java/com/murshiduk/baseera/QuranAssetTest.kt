package com.murshiduk.baseera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** يتحقق من سلامة ملف المصحف المضمَّن: العدد الكامل، وبقاء إشعار المصدر. */
class QuranAssetTest {
    private val lines = File("src/main/assets/quran-simple.txt").readLines(Charsets.UTF_8)

    @Test
    fun hasAllSurahsAndVerses() {
        val rows = lines.filter { it.isNotEmpty() && it[0] != '#' }.map { it.split('|', limit = 3) }
        assertEquals(6236, rows.size)
        val perSurah = rows.groupBy { it[0].toInt() }.mapValues { e -> e.value.maxOf { it[1].toInt() } }
        assertEquals(114, perSurah.size)
        assertEquals(listOf(7, 286, 129, 6), listOf(1, 2, 9, 114).map { perSurah[it] })
        assertTrue(rows.all { it[2].isNotBlank() })
        assertEquals(114, File("src/main/assets/surah-names.txt").readLines().count { it.isNotBlank() })
    }

    @Test
    fun keepsTanzilNotice() {
        assertTrue(lines.any { it.contains("Tanzil Quran Text") })
    }
}
