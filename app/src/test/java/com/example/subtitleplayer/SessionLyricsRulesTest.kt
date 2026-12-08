package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下发给 MediaSession 的歌词文本（3.1.5）。
 *
 * 对应粉丝「月宫ルナ」的两条反馈：
 * - 「状态栏歌词不滚动，始终停留在第一句」
 * - 「HyperLyric 的字体封面动效取色没法触发」
 *
 * 第一条的修法就是这里：给系统带时间戳的 LRC，模块才能算出「现在第几行」。
 * 所以测试要钉死两件事：**时间戳必须真的写进去**、**无时间戳的行不能污染它**。
 */
class SessionLyricsRulesTest {

    private fun line(start: Int, text: String) = SubtitleLine(start, start + 1000, text)

    // ---- buildLrc ----

    @Test
    fun `生成带时间戳的 lrc`() {
        val lrc = SessionLyricsRules.buildLrc(
            listOf(line(0, "第一句"), line(12_340, "第二句"))
        )!!
        assertEquals("[00:00.00]第一句\n[00:12.34]第二句\n", lrc)
    }

    @Test
    fun `空歌词返回 null`() {
        assertNull(SessionLyricsRules.buildLrc(emptyList()))
    }

    @Test
    fun `全是无时间戳的行返回 null`() {
        // 纯文本歌词（startMs = -1）没有时间信息，塞给模块会全堆在 00:00，
        // 模块反而会永远停在第一句 —— 所以宁可什么都不发
        val lines = listOf(
            SubtitleLine(-1, Int.MAX_VALUE, "第一句"),
            SubtitleLine(-1, Int.MAX_VALUE, "第二句")
        )
        assertNull(SessionLyricsRules.buildLrc(lines))
    }

    @Test
    fun `无时间戳的行被跳过其余照常`() {
        val lrc = SessionLyricsRules.buildLrc(
            listOf(SubtitleLine(-1, Int.MAX_VALUE, "无时间"), line(5000, "有时间"))
        )!!
        assertTrue(lrc.contains("[00:05.00]有时间"))
        assertTrue(!lrc.contains("无时间"))
    }

    @Test
    fun `空文本行被跳过`() {
        val lrc = SessionLyricsRules.buildLrc(listOf(line(0, "  "), line(1000, "有字")))!!
        assertEquals("[00:01.00]有字\n", lrc)
    }

    @Test
    fun `有译文时同一时间戳两行`() {
        val lrc = SessionLyricsRules.buildLrc(
            listOf(line(0, "こんにちは")),
            mapOf(0 to "你好")
        )!!
        assertEquals("[00:00.00]こんにちは\n[00:00.00]你好\n", lrc)
    }

    @Test
    fun `译文与原文相同时不重复下发`() {
        val lrc = SessionLyricsRules.buildLrc(listOf(line(0, "你好")), mapOf(0 to "你好"))!!
        assertEquals("[00:00.00]你好\n", lrc)
    }

    @Test
    fun `超长歌词被截断而不是无限增长`() {
        // Binder 事务有约 1MB 上限，超了会崩在 system_server 调用里，极难定位
        val many = (0 until 5000).map { line(it * 1000, "这是一句长度正常的歌词内容第${it}行") }
        val lrc = SessionLyricsRules.buildLrc(many)!!
        assertTrue("必须截断", lrc.length <= SessionLyricsRules.MAX_CHARS)
        // 截断后仍是完整行（不能停在半个时间戳上）
        assertTrue(lrc.endsWith("\n"))
    }

    @Test
    fun `时间戳格式化补零正确`() {
        assertEquals("[00:00.00]", SessionLyricsRules.fmtTime(0))
        assertEquals("[00:01.05]", SessionLyricsRules.fmtTime(1050))
        assertEquals("[01:00.00]", SessionLyricsRules.fmtTime(60_000))
        assertEquals("[10:30.99]", SessionLyricsRules.fmtTime(630_990))
    }

    @Test
    fun `负数时间戳不崩`() {
        assertEquals("[00:00.00]", SessionLyricsRules.fmtTime(-123))
    }

    // ---- indexAt（「不滚动、停在第一句」）----

    @Test
    fun `进度在两句之间返回前一句`() {
        val lines = listOf(line(0, "a"), line(10_000, "b"), line(20_000, "c"))
        assertEquals(0, SessionLyricsRules.indexAt(lines, 5_000))
        assertEquals(1, SessionLyricsRules.indexAt(lines, 10_000))
        assertEquals(1, SessionLyricsRules.indexAt(lines, 19_999))
        assertEquals(2, SessionLyricsRules.indexAt(lines, 25_000))
    }

    @Test
    fun `还没到第一句返回 -1`() {
        // 前奏期间不应该显示第一句（否则就是粉丝说的「一直停在第一句」的观感之一）
        val lines = listOf(line(5_000, "a"))
        assertEquals(-1, SessionLyricsRules.indexAt(lines, 1_000))
    }

    @Test
    fun `空歌词返回 -1`() {
        assertEquals(-1, SessionLyricsRules.indexAt(emptyList(), 1_000))
    }

    @Test
    fun `无时间戳歌词不参与滚动`() {
        val lines = listOf(SubtitleLine(-1, Int.MAX_VALUE, "静态"))
        assertEquals(-1, SessionLyricsRules.indexAt(lines, 1_000))
    }
}
