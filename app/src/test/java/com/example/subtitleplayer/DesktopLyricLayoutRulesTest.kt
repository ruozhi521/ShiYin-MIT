package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌面浮动歌词的上下句取词规则（3.1.5）。
 *
 * 对应粉丝「邪恶西瓜猫」要的「桌面浮动歌词」，以及弱志对它的准确描述：
 * > 桌面浮动歌词应该是带有上下句且聚焦当前句子的那种吧？
 *
 * 边界条件是这里真正要钉死的东西 —— 前奏期、最后一句、静态歌词、空歌词。
 * 这些如果放到 UI 线程上用 Spannable 拼，几乎没法测。
 */
class DesktopLyricLayoutRulesTest {

    private fun line(start: Int, text: String) =
        SubtitleLine(start, start + 1000, text)

    private val three = listOf(
        line(0, "第一句"),
        line(10_000, "第二句"),
        line(20_000, "第三句")
    )

    // ---- 三句取词 ----

    @Test
    fun `中间的行三句都有`() {
        val b = DesktopLyricLayoutRules.bundleAt(three, emptyMap(), 12_000)
        assertEquals("第一句", b.previous)
        assertEquals("第二句", b.current)
        assertEquals("第三句", b.next)
    }

    @Test
    fun `第一行没有上一句`() {
        val b = DesktopLyricLayoutRules.bundleAt(three, emptyMap(), 500)
        assertNull(b.previous)
        assertEquals("第一句", b.current)
        assertEquals("第二句", b.next)
    }

    @Test
    fun `最后一行没有下一句`() {
        val b = DesktopLyricLayoutRules.bundleAt(three, emptyMap(), 25_000)
        assertEquals("第二句", b.previous)
        assertEquals("第三句", b.current)
        assertNull(b.next)
    }

    @Test
    fun `前奏期提前亮出第一句`() {
        // indexAt 在还没到第一句时返回 -1（那是对的）。
        // 但桌面小窗若在开唱瞬间才突然有内容，会忽大忽小地跳一次 ——
        // 所以这里把第一句放到 current，previous 留空。
        val lines = listOf(line(5_000, "第一句"), line(10_000, "第二句"))
        val b = DesktopLyricLayoutRules.bundleAt(lines, emptyMap(), 1_000)
        assertNull(b.previous)
        assertEquals("第一句", b.current)
        assertEquals("第二句", b.next)
    }

    @Test
    fun `空歌词三句全空`() {
        val b = DesktopLyricLayoutRules.bundleAt(emptyList(), emptyMap(), 1_000)
        assertTrue(b.isEmpty())
    }

    // ---- 译文 ----

    @Test
    fun `有译文时原文与译文一起显示`() {
        val lines = listOf(line(0, "こんにちは"))
        val b = DesktopLyricLayoutRules.bundleAt(lines, mapOf(0 to "你好"), 500)
        assertEquals("こんにちは\n你好", b.current)
    }

    @Test
    fun `译文与原文相同时不重复`() {
        val lines = listOf(line(0, "你好"))
        val b = DesktopLyricLayoutRules.bundleAt(lines, mapOf(0 to "你好"), 500)
        assertEquals("你好", b.current)
    }

    @Test
    fun `上下句也带译文`() {
        // 只给当前句配译文、上下句给原文，切换行时观感会「一半中文一半原文」
        val lines = listOf(line(0, "A"), line(1000, "B"), line(2000, "C"))
        val trans = mapOf(0 to "甲", 1 to "乙", 2 to "丙")
        val b = DesktopLyricLayoutRules.bundleAt(lines, trans, 1200)
        assertEquals("A\n甲", b.previous)
        assertEquals("B\n乙", b.current)
        assertEquals("C\n丙", b.next)
    }

    // ---- 静态歌词（无时间戳）----

    @Test
    fun `静态歌词从第一行起按顺序展示`() {
        // 纯文本歌词 startMs = -1，没有「第几行」的概念
        val lines = listOf(
            SubtitleLine(-1, Int.MAX_VALUE, "静态一"),
            SubtitleLine(-1, Int.MAX_VALUE, "静态二")
        )
        val b = DesktopLyricLayoutRules.bundleAt(lines, emptyMap(), 99_999)
        assertNull(b.previous)
        assertEquals("静态一", b.current)
        assertEquals("静态二", b.next)
    }

    // ---- 空行处理 ----

    @Test
    fun `空行不占一条位置`() {
        // 空字符串会让小窗多出一条看不见的空行，布局高度跳动
        val lines = listOf(line(0, "有字"), line(1000, "   "))
        assertNull(DesktopLyricLayoutRules.textAt(lines, emptyMap(), 1))
    }

    @Test
    fun `越界索引返回 null`() {
        assertNull(DesktopLyricLayoutRules.textAt(three, emptyMap(), -1))
        assertNull(DesktopLyricLayoutRules.textAt(three, emptyMap(), 3))
    }

    // ---- effectiveIndex ----

    @Test
    fun `effectiveIndex 前奏期给 0`() {
        assertEquals(0, DesktopLyricLayoutRules.effectiveIndex(three, 0))
    }

    @Test
    fun `effectiveIndex 正常区间给真实行号`() {
        assertEquals(1, DesktopLyricLayoutRules.effectiveIndex(three, 15_000))
    }

    @Test
    fun `effectiveIndex 空歌词给 -1`() {
        assertEquals(-1, DesktopLyricLayoutRules.effectiveIndex(emptyList(), 1_000))
    }
}
