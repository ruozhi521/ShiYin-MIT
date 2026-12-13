package com.example.subtitleplayer

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class TranslationVaultTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val key = "content://test/" + UUID.randomUUID()
    private fun page(vararg text: String, shift: Int = 0, mode: String = "local/v4/1") =
        TranslationVault.open(ctx, key, text.mapIndexed { i,line ->
            SubtitleLine(i*1000 + shift, Int.MAX_VALUE, line)
        },mode)

    @Test fun insertedSentenceCannotBorrowPreviousTranslation() {
        val p = page("Morning","Noon")
        p.edit(0,"早上好")
        p.merge(mapOf(1 to "中午"))
        assertEquals(mapOf(1 to "早上好",2 to "中午"),page("Evening","Morning","Noon").view())
        assertEquals(mapOf(0 to "早上好"),page("Morning","Night",shift = 1000).view())
        assertEquals(mapOf(0 to "早上好"),page("Morning","Noon",mode = "local/v4/4").view())
        assertTrue(page("Morning","Noon",mode = "baidu").view().isEmpty())
    }
    @Test fun linkedRowsTravelTogether() {
        val p = page("If","then")
        p.pair(0,"合译","")
        assertEquals(mapOf(1 to "合译",2 to ""),page("Other","If","then").view())
        assertTrue(page("If","else").view().isEmpty())
        assertTrue(page("Other","then").view().isEmpty())
        p.pair(0,null,null)
        assertTrue(p.view().isEmpty())
    }
    @Test fun preserveRepeatedRefrainAndHumanCorrections() {
        val p = page("春","夜","夏","夜","秋")
        p.edit(1,"A")
        p.edit(3,"B")
        p.merge(mapOf(1 to "machine"))
        assertEquals(mapOf(1 to "A",3 to "B"),page("春","夜","夏","夜","秋",shift = 400).view())
        assertEquals(mapOf(2 to "A",4 to "B"),page("序","春","夜","夏","夜","秋").view())
        assertTrue(page("夜").view().isEmpty())
    }
    @Test fun pendingTranslationStaysWithItsSource() {
        val p = page("Original")
        val edited = page("Corrected")
        p.merge(mapOf(0 to "旧译"))
        assertTrue(edited.view().isEmpty())
        assertTrue(edited.history().any { it.contains("旧译") })
        edited.edit(0, "新译")
        assertEquals("新译",edited.view()[0])
        assertEquals("旧译",p.view()[0])
    }
    @Test fun serializedPageCanBeReopenedWithNewIndices() {
        val file = File(ctx.filesDir, "persist-$key".substringAfterLast('/'))
        val b = TranslationVault.Book(file)
        val lines = listOf(SubtitleLine(0,Int.MAX_VALUE,"A"),SubtitleLine(1,Int.MAX_VALUE,"B"))
        val p = TranslationVault.Page(b,key,"local/v4/1",lines)
        b.old = mapOf(1 to "原译")
        assertTrue(p.view().isEmpty())
        p.adoptPrevious()
        p.edit(0, "初稿")
        p.edit(0, "校对")
        TranslationVault.awaitWrites()
        val fresh = TranslationVault.Book(file)
        assertTrue(fresh.restore())
        assertEquals(mapOf(1 to "校对",0 to "原译"),
            TranslationVault.Page(fresh,key,"local/v4/1",lines.reversed()).view())
    }
}
