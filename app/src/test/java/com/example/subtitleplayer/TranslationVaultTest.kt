package com.example.subtitleplayer

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
class TranslationVaultTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val key = "content://test/" + UUID.randomUUID()
    private val main get() = File(ctx.filesDir, "translations.json")
    private val mode = "local/v4/1"
    private fun split(uri: String = key): File {
        val hash = MessageDigest.getInstance("SHA-256").digest("local\n$uri".toByteArray())
        val name = Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
        return File(ctx.filesDir, "translations/$name.json")
    }

    @After fun finishWrites() = TranslationVault.awaitWrites()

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

    @Test fun legacyFormatSkipsInvalidValuesAndKeepsProviderBoundaries() {
        main.writeText("""{"empty":{},"$key":{"0":"旧译","1":null,"2":42,"3":{},"4":"  "}}""")
        assertEquals(setOf(key), TranslationVault.legacyUris(ctx, "openai"))
        assertTrue(TranslationVault.legacyUris(ctx, mode).isEmpty())
        val p = page("A", "B", "C", "D", "E", mode = "openai")
        assertEquals(mapOf(0 to "旧译"), p.previewPrevious())
        assertTrue(p.view().isEmpty())
        assertFalse(split().exists())
        assertTrue(page("A").previous().isEmpty())
    }

    @Test fun coldSplitIsDiscoverableWithoutMainAndWinsOverStaleMain() {
        val file = split()
        file.parentFile!!.mkdirs()
        file.writeText("""{"rows":[],"old":{"0":"分文件","1":"待核对"}}""")
        val library = listOf(key, key, "content://unrelated")
        assertEquals(setOf(key), TranslationVault.legacyUris(ctx, "local/v5/4", library))
        assertTrue(TranslationVault.legacyUris(ctx, "baidu", library).isEmpty())
        val p = page("A", "B")
        assertEquals(1, p.commitPrevious(mapOf(0 to "分文件")))
        main.writeText("""{"local":{"$key":{"0":"过时记录","1":"过时记录"}}}""")
        assertEquals(setOf(key), TranslationVault.legacyUris(ctx, mode))
        assertEquals(mapOf(1 to "待核对"), p.previewPrevious())
        p.adoptPrevious()
        assertTrue(TranslationVault.legacyUris(ctx, mode, library).isEmpty())
        assertEquals(mapOf(0 to "分文件", 1 to "待核对"), p.view())
        TranslationVault.awaitWrites()
        val fresh = TranslationVault.Book(file)
        assertTrue(fresh.restore())
        assertTrue(fresh.old.isEmpty())
    }

    @Test fun emptyClaimedAndBrokenSplitsNeverFallBackToMain() {
        val records = mapOf(
            key to """{"rows":[],"old":{}}""",
            "$key/claimed" to """{"rows":[["*|u:A","A","已认领"]]}""",
            "$key/broken" to """{"rows":[],"old":{"0":null}}""",
            "$key/trailing" to """{"rows":[],"old":{"0":"旧译"}}broken""",
            "$key/truncated" to """{"rows":["""
        )
        split().parentFile!!.mkdirs()
        val songs = JSONObject()
        for ((uri, json) in records) {
            songs.put(uri, JSONObject().put("0", "过时记录"))
            split(uri).writeText(json)
        }
        main.writeText(JSONObject().put("local", songs).toString())
        assertTrue(TranslationVault.legacyUris(ctx, mode).isEmpty())
        for ((uri, json) in records) {
            val p = TranslationVault.open(ctx, uri, listOf(SubtitleLine(0, 1, "A")), mode)
            assertTrue(p.previewPrevious().isEmpty())
            assertEquals(0, p.commitPrevious(mapOf(0 to "过时记录")))
            assertEquals(json, split(uri).readText())
        }
    }

    @Test fun commitRechecksValuesAndProtectsManualAutomaticAndLinkedRows() {
        val original = (0..9).associateWith { "旧$it" } + mapOf(-1 to "无效", 7 to " ")
        val b = TranslationVault.Book(split()).apply { old = original }
        val lines = listOf("A", "B", "C", "D", "E", "F", "G", "H", " ").map { SubtitleLine(0, 1, it) }
        val p = TranslationVault.Page(b, key, mode, lines)
        val expected = p.previewPrevious()
        assertEquals((0..6).toSet(), expected.keys)
        p.edit(0, "手校")
        p.merge(mapOf(1 to "机翻"))
        p.pair(2, "合译", "")
        TranslationVault.Page(b, key, "local/v4/4", lines).merge(mapOf(4 to "其他模式"))
        val changed = TranslationVault.Page(b, key, mode, lines.toMutableList().apply {
            set(3, SubtitleLine(0, 1, "changed"))
        })
        assertFalse(changed.previewPrevious().containsKey(2))
        assertEquals(1, p.commitPrevious(expected + (5 to "不一致")))
        assertEquals(mapOf(0 to "手校", 1 to "机翻", 2 to "合译", 3 to "", 6 to "旧6"), p.view())
        assertEquals(original - 6, p.previous())
        val fresh = TranslationVault.Book(b.file)
        assertTrue(fresh.restore())
        assertEquals(original - 6, fresh.old)
        assertEquals(p.view(), TranslationVault.Page(fresh, key, mode, lines).view())
        assertEquals(0, p.commitPrevious(mapOf(6 to "旧6")))
    }

    @Test fun clearAndSingleSongAdoptionInvalidatePendingBatchEvenAfterCacheEviction() {
        main.writeText("""{"local":{"$key":{"0":"旧译"}}}""")
        val p = page("A")
        val expected = p.previewPrevious()
        assertEquals(mapOf(0 to "旧译"), expected)
        repeat(16) { TranslationVault.open(ctx, "$key/$it", p.lines, mode) }
        val other = page("A")
        other.adoptPrevious()
        assertEquals(0, p.commitPrevious(expected))
        assertEquals(expected, p.view())
        other.clear()
        assertTrue(TranslationVault.legacyUris(ctx, mode).isEmpty())
        assertEquals(0, p.commitPrevious(expected))
        assertTrue(p.view().isEmpty())
        TranslationVault.awaitWrites()
        val fresh = TranslationVault.Book(split())
        assertTrue(fresh.restore())
        assertTrue(fresh.entries.isEmpty() && fresh.old.isEmpty())
    }

    @Test fun failedReplacementLeavesPreviewIntactAndCanBeRetried() {
        val file = split()
        val b = TranslationVault.Book(file).apply { old = mapOf(0 to "译文") }
        val p = TranslationVault.Page(b, key, mode, listOf(SubtitleLine(0, 1, "A")))
        val expected = p.previewPrevious()
        assertTrue(file.mkdirs())
        assertThrows(IOException::class.java) { p.commitPrevious(expected) }
        assertTrue(p.view().isEmpty())
        assertEquals(expected, p.previewPrevious())
        assertTrue(file.delete())
        assertEquals(1, p.commitPrevious(expected))
        val fresh = TranslationVault.Book(file)
        assertTrue(fresh.restore())
        assertEquals(expected, TranslationVault.Page(fresh, key, mode, p.lines).view())
    }

    @Test fun concurrentCommitsCountEachRowOnce() {
        main.writeText("""{"local":{"$key":{"0":"甲","1":"乙"}}}""")
        val p = page("A", "B")
        val expected = p.previewPrevious()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = List(2) { pool.submit<Int> { p.commitPrevious(expected) } }
            assertEquals(listOf(0, 2), jobs.map { it.get() }.sorted())
            assertEquals(expected, p.view())
            assertTrue(p.previous().isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun deletionAfterPreviewSurvivesReloadWithoutLosingTheOldDraft() {
        main.writeText("""{"local":{"$key":{"0":"旧稿"}}}""")
        val p = page("A")
        val expected = p.previewPrevious()
        p.edit(0, "校对")
        p.edit(0, "")
        assertEquals(0, p.commitPrevious(expected))
        TranslationVault.awaitWrites()
        val fresh = TranslationVault.Book(split())
        assertTrue(fresh.restore())
        val reloaded = TranslationVault.Page(fresh, key, mode, p.lines)
        assertEquals(mapOf(0 to "旧稿"), reloaded.previous())
        assertTrue(reloaded.previewPrevious().isEmpty())
        assertTrue(reloaded.view().isEmpty())
        reloaded.merge(mapOf(0 to "新译"))
        assertEquals("新译", reloaded.view()[0])
    }

    @Test fun splitAppearingAfterPreviewCannotBeOverwrittenByCachedMain() {
        main.writeText("""{"local":{"$key":{"0":"旧稿"}}}""")
        val p = page("A")
        val expected = p.previewPrevious()
        assertEquals(mapOf(0 to "旧稿"), expected)
        val file = split()
        file.parentFile!!.mkdirs()
        val replacement = """{"rows":[["*|u:A","A","已认领"]],"old":{}}"""
        file.writeText(replacement)
        assertThrows(IOException::class.java) { p.commitPrevious(expected) }
        assertEquals(replacement, file.readText())
        assertTrue(TranslationVault.legacyUris(ctx, mode).isEmpty())
        assertEquals("已认领", p.view()[0])
        assertEquals(0, p.commitPrevious(expected))
    }
}
