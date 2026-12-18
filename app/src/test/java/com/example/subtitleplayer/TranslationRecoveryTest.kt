package com.example.subtitleplayer

import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class TranslationRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val id = UUID.randomUUID()
    private fun song(name: String) = Song("同名", Uri.parse("content://music/$id/$name"), name)
    private val a = song("a")
    private val b = song("b")
    private val c = song("c")
    private val lib = MusicLibrary(emptyList(), listOf(b,a,a,c), emptyMap())
    private fun lines(s: String) = listOf(SubtitleLine(0, 1000, s), SubtitleLine(1000, 2000, "雨"))
    private val progress: (Int, Int) -> Boolean = { _, _ -> true }
    private fun seed() {
        val rows = JSONObject()
        listOf(a, b, c, song("outside")).forEach {
            rows.put(it.uri.toString(), JSONObject().put("0", it.folder).put("1", "下雨了"))
        }
        File(app.filesDir, "translations.json").writeText(JSONObject().put("openai", rows).toString())
    }

    @Test fun scanDoesNotWriteAndCommitChecksSourceAgain() {
        seed()
        var lyric = "海"
        val work = TranslationRecovery(app, lib, "openai") {
            if (it == c) emptyList() else lines(if (it == b) lyric else "空")
        }
        val scan = work.scan(progress)
        assertEquals(1, scan.missing)
        assertEquals(1, scan.unreadable)
        assertEquals(listOf(a,b), scan.items.map { it.song })
        assertEquals("第 1 行  空\na", work.details(scan.items.first())?.first())
        assertTrue(TranslationVault.open(app, a.uri.toString(), lines("空")).view().isEmpty())
        lyric = "山"
        assertNull(work.details(scan.items.last()))
        assertEquals(TranslationRecovery.Result(1,2,1,0,0), work.restore(scan.items, progress))
        assertEquals("a", TranslationVault.open(app, a.uri.toString(), lines("空")).view()[0])
        assertTrue(TranslationVault.open(app, b.uri.toString(), lines("山")).view().isEmpty())
        assertEquals(0, work.restore(scan.items, progress).lines)
        assertEquals(listOf(b), work.scan(progress).items.map { it.song })
    }

    @Test fun cancelBetweenTracksThenResumeWithoutOverwritingEdits() {
        seed()
        val work = TranslationRecovery(app, lib, "openai") { lines("空") }
        val items = work.scan(progress).items
        assertEquals(TranslationRecovery.Result(1,2,0,0,2), work.restore(items) { i, _ -> i < 1 })
        val page = TranslationVault.open(app, b.uri.toString(), lines("空"))
        page.edit(0, "保留我")
        assertEquals(1, work.restore(items.drop(1), progress).changed)
        val left = work.scan(progress).items.single()
        assertEquals(1, left.count)
        assertEquals(1, work.restore(listOf(left), progress).lines)
        assertEquals(mapOf(0 to "保留我", 1 to "下雨了"), page.view())
        assertTrue(work.scan(progress).items.isEmpty())
    }

    @Test fun switchingProviderDoesNotImportIntoAnotherService() {
        seed()
        val work = TranslationRecovery(app, lib, "openai") { lines("空") }
        val items = work.scan(progress).items
        val prefs = app.getSharedPreferences("player", 0)
        try {
            prefs.edit().putString("trans_provider", "baidu").commit()
            assertEquals(3, work.restore(items, progress).changed)
            assertTrue(TranslationRecovery(app, lib, "baidu") { lines("空") }.scan(progress).items.isEmpty())
        } finally { prefs.edit().remove("trans_provider").commit() }
    }
}
