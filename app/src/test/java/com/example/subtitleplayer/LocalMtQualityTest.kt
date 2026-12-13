package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMtQualityTest {
    private val lines = listOf(
        SubtitleLine(0, Int.MAX_VALUE, "明日になったら、"),
        SubtitleLine(3000, Int.MAX_VALUE, "また会えるかな。")
    )
    private val rows = mapOf(0 to "等到明天", 1 to "还能见面吗？", 2 to "明天还能再见吗？")

    private fun pair(
        lyrics: List<SubtitleLine> = lines, previous: Map<Int, String> = emptyMap()
    ) = LocalMtPair.suggest("song", "a.lrc", 0, lyrics, previous)

    @Test fun fragmentsDoNotInventTheMainClause() {
        assertEquals("等到明天，", LocalMtPhrases.lookup("明日になったら、"))
        assertEquals("等到冬天，", LocalMtPhrases.lookup("冬になったら"))
        assertNull(LocalMtPhrases.lookup("明日になったら、また会えるかな。"))
    }

    @Test fun exactPhrasesPreserveEndingAndPolarity() {
        assertEquals("我出门了", LocalMtPhrases.lookup("いってきます"))
        assertEquals("路上小心！", LocalMtPhrases.lookup("行ってらっしゃい！"))
        assertEquals("我回来了。", LocalMtPhrases.lookup("　ただいま。 "))
        assertEquals("别勉强自己哦", LocalMtPhrases.lookup("無理しないでね"))
        assertEquals("也不是不困哦。", LocalMtPhrases.lookup("眠くないわけじゃないよ。"))
        for (raw in listOf("", "ただいま準備中です", "ただいま、", "ただいま？", "「ただいま」",
            "いってきますと言った", "無理 しないでね", "眠くない", "痛くなかったらすぐに言ってね")) {
            assertNull(raw, LocalMtPhrases.lookup(raw))
        }
    }

    @Test fun previewKeepsBothOriginalsAndJoinsOnlyContinuations() {
        assertEquals(listOf(0 to lines[0].text, 1 to lines[1].text, 2 to "明日になったら、また会えるかな。"),
            pair()!!.inputs())
        fun suggest(a: String, b: String) = pair(listOf(lines[0].copy(text = a), lines[1].copy(text = b)))
        assertNotNull(suggest("嫌いになった", "わけじゃない。"))
        assertNotNull(suggest("窓を閉めなくても", "いいよ。"))
        assertNotNull(suggest("君に会えて", "本当によかった。"))
        assertNull(suggest("嫌いになった。", "わけじゃない。"))
        assertNull(suggest("ただいま", "おかえり"))
        assertNull(suggest("おはよう、", "おはようございます。"))
        assertNull(suggest("また明日、", "「おはよう」"))
        assertNull(suggest("明日になったら、", "明天再见"))
        assertNull(suggest("明日になったら、", ""))
        assertNull(suggest("あ".repeat(40) + "、", "また会えるかな。"))
        assertNull(pair(lines.take(1)))
        assertNull(pair(listOf(lines[0], lines[1].copy(startMs = 0))))
        assertNull(pair(listOf(lines[0], lines[1].copy(startMs = 9000))))
        assertNull(pair(listOf(lines[0].copy(endMs = 1000), lines[1])))
    }

    @Test fun noOverlappingPairsOrOverwritingChangedTranslations() {
        for (i in 0..2) assertNull(pair(previous = mapOf(i to "")))
        val prior = rows.filterKeys { it < 2 }
        val request = pair(previous = prior)!!
        assertTrue(request.matches(lines, prior))
        assertFalse(request.matches(lines, prior + (1 to "新校对")))
        assertFalse(request.matches(lines, prior + (2 to "")))
        assertFalse(request.matches(listOf(lines[0], lines[1].copy(startMs = 3500)), prior))
        assertNull(request.warning(rows))
        assertNotNull(request.warning(rows - 0))
        assertNotNull(pair(previous = mapOf(0 to "手改上行"))!!.warning(rows))
        assertNotNull(pair(previous = mapOf(1 to "手改下行"))!!.warning(rows))
    }

    @Test fun rejectUnusableCombinedTextWithoutFillingEitherLine() {
        val request = pair()!!
        assertNull(request.warning(rows))
        assertNotNull(request.warning(rows - 2))
        for (bad in listOf(" ", "如果你睡不休み,再打电话给我。", "明天ｶﾅ", "明天明天明天", "???")) {
            assertNotNull(bad, request.warning(rows + (2 to bad)))
        }
    }

    @Test fun previewIndicesAreIndependentOfSongPositions() {
        val lyrics = listOf(SubtitleLine(0, 1000, "おはよう")) +
            lines.map { it.copy(startMs = it.startMs + 1000) }
        val previous = mapOf(0 to "早上好", 1 to rows.getValue(0), 2 to rows.getValue(1))
        val request = LocalMtPair.suggest("other", null, 1, lyrics, previous)!!
        assertEquals(1, request.pos)
        assertNull(request.warning(rows))
        assertEquals(pair()!!.inputs(), request.inputs())
        val combined = rows.getValue(2)
        val applied = previous + mapOf(1 to combined, 2 to "")
        LocalMtPairUndo.remember(request, combined)
        try {
            assertNull(LocalMtPairUndo.find("other", null, 0, lyrics, applied))
            assertEquals(request, LocalMtPairUndo.find("other", null, 2, lyrics, applied))
            assertNull(LocalMtPairUndo.find("other", null, 1, lyrics, applied + (2 to "新译文")))
        } finally {
            LocalMtPairUndo.forget(request)
        }
    }

    @Test fun undoFromEitherRowRestoresMissingValuesAndNeverOverwritesLaterEdits() {
        val request = pair(previous = mapOf(0 to rows.getValue(0)))!!
        val applied = mapOf(0 to rows.getValue(2), 1 to "")
        fun undo(pos: Int, values: Map<Int, String> = applied) =
            LocalMtPairUndo.find("song", "a.lrc", pos, lines, values)
        LocalMtPairUndo.remember(request, rows.getValue(2))
        try {
            assertNull(LocalMtPairUndo.find("other", "a.lrc", 0, lines, applied))
            assertEquals(request, undo(0))
            assertEquals(rows[0], undo(1)!!.oldFirst)
            assertNull(undo(1)!!.oldSecond)
            assertNull(undo(0, applied + (0 to "后来校对的译文")))
            assertNull(undo(1))
            LocalMtPairUndo.remember(request, rows.getValue(2))
            assertNull(LocalMtPairUndo.find("song", "b.lrc", 1, lines, applied))
            LocalMtPairUndo.remember(request, rows.getValue(2))
            val changed = listOf(lines[0], lines[1].copy(text = "また明日。"))
            assertNull(LocalMtPairUndo.find("song", "a.lrc", 0, changed, applied))
        } finally {
            LocalMtPairUndo.forget(request)
        }
        assertNull(undo(0))
    }
}
