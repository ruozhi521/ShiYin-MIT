package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 推给词幕的歌词时间轴修正（3.1.6）。
 *
 * 对应 B 站粉丝「月宫ルナ」的反馈（附 HyperLyric 模块日志）：
 *
 * > vtt 正常刷新，内嵌歌词正常读取的情况下内嵌歌词和 lrc 都不刷新，
 * > 内嵌歌词不读取的情况下 .lrc 不刷新
 *
 * 她把范围收得极准：三种歌词走同一条加载路径，唯一差别在 `endMs`。
 * 这里要钉死的正是「`Int.MAX_VALUE` 绝不能原样推出去」。
 */
class LyriconLineRulesTest {

    private fun lrc(startMs: Int, text: String) =
        SubtitleLine(startMs, Int.MAX_VALUE, text) // LRC 的典型形态

    private fun vtt(startMs: Int, endMs: Int, text: String) =
        SubtitleLine(startMs, endMs, text)

    // ---- 核心：哨兵值不能出门 ----

    @Test
    fun `LRC 的 Int MAX_VALUE 会被替换成下一行开始时间`() {
        // 这正是「歌词停第一句」的成因：第一行 end 若是 MAX_VALUE，
        // 模块认为整首歌都还在第一行
        val lines = listOf(
            lrc(0, "第一句"),
            lrc(5_000, "第二句"),
            lrc(10_000, "第三句")
        )
        val out = LyriconLineRules.toRichLines(lines, emptyMap())
        assertEquals(0L, out[0].begin)
        assertEquals(5_000L, out[0].end)   // 不能是 2147483647
        assertEquals(10_000L, out[1].end)
    }

    @Test
    fun `任何一行的 end 都不会是 Int MAX_VALUE`() {
        val lines = (0 until 20).map { lrc(it * 3000, "第${it}句") }
        val out = LyriconLineRules.toRichLines(lines, emptyMap())
        for (line in out) {
            assertTrue(
                "end 仍是哨兵值：${line.end}",
                line.end != Int.MAX_VALUE.toLong()
            )
            assertTrue("end 必须晚于 begin", line.end > line.begin)
        }
    }

    @Test
    fun `最后一行用默认时长兜底`() {
        // 没有下一行可参考
        val lines = listOf(lrc(0, "唯一一句"))
        val out = LyriconLineRules.toRichLines(lines, emptyMap())
        assertEquals(LyriconLineRules.DEFAULT_LINE_MS, out[0].end)
    }

    // ---- VTT：真实 end 要保留 ----

    @Test
    fun `VTT 的真实结束时间原样保留`() {
        // VTT 本来就能正常刷新，修这个 bug 时不能把它弄坏
        val lines = listOf(
            vtt(0, 2_500, "一"),
            vtt(3_000, 4_200, "二")
        )
        val out = LyriconLineRules.toRichLines(lines, emptyMap())
        assertEquals(2_500L, out[0].end)
        assertEquals(4_200L, out[1].end)
    }

    // ---- 静态歌词（无时间戳）----

    @Test
    fun `静态歌词被编成均匀时间轴`() {
        // startMs = -1 时模块算不出「当前行」，会整份失效；
        // 编一条时间轴至少能逐行滚动
        val lines = listOf(
            SubtitleLine(-1, Int.MAX_VALUE, "静态一"),
            SubtitleLine(-1, Int.MAX_VALUE, "静态二")
        )
        val out = LyriconLineRules.toRichLines(lines, emptyMap())
        assertEquals(0L, out[0].begin)
        assertEquals(LyriconLineRules.DEFAULT_LINE_MS, out[0].end)
        assertEquals(LyriconLineRules.DEFAULT_LINE_MS, out[1].begin)
        assertEquals(LyriconLineRules.DEFAULT_LINE_MS * 2, out[1].end)
    }

    // ---- 边界 ----

    @Test
    fun `空歌词返回空表`() {
        assertTrue(LyriconLineRules.toRichLines(emptyList(), emptyMap()).isEmpty())
    }

    @Test
    fun `空文本行被跳过`() {
        val lines = listOf(lrc(0, "有字"), lrc(1000, "   "), lrc(2000, "也有字"))
        val out = LyriconLineRules.toRichLines(lines, emptyMap())
        assertEquals(2, out.size)
        assertEquals("有字", out[0].text)
        assertEquals("也有字", out[1].text)
    }

    @Test
    fun `译文随行号正确带出`() {
        val lines = listOf(lrc(0, "こんにちは"), lrc(5000, "さようなら"))
        val out = LyriconLineRules.toRichLines(lines, mapOf(0 to "你好", 1 to "再见"))
        assertEquals("你好", out[0].translation)
        assertEquals("再见", out[1].translation)
    }

    @Test
    fun `空白译文不推出去`() {
        val lines = listOf(lrc(0, "原文"))
        val out = LyriconLineRules.toRichLines(lines, mapOf(0 to "  "))
        assertEquals(null, out[0].translation)
    }

    // ---- resolveEnd 单独钉 ----

    @Test
    fun `resolveEnd 优先用真实结束时间`() {
        assertEquals(3000L, LyriconLineRules.resolveEnd(1000L, 3000L, 9000L))
    }

    @Test
    fun `resolveEnd 拒绝哨兵值`() {
        assertEquals(9000L, LyriconLineRules.resolveEnd(1000L, Int.MAX_VALUE.toLong(), 9000L))
    }

    @Test
    fun `resolveEnd 结束时间早于开始时退到下一行`() {
        // 时间戳乱序的文件现实中存在
        assertEquals(9000L, LyriconLineRules.resolveEnd(5000L, 100L, 9000L))
    }

    @Test
    fun `resolveEnd 全都没有时用默认时长`() {
        assertEquals(
            5000L + LyriconLineRules.DEFAULT_LINE_MS,
            LyriconLineRules.resolveEnd(5000L, Int.MAX_VALUE.toLong(), null)
        )
    }

    @Test
    fun `下一行早于当前行时不采用它`() {
        // 乱序文件里「下一行」可能反而更早，采用会造成 end < begin
        val end = LyriconLineRules.resolveEnd(10_000L, Int.MAX_VALUE.toLong(), 3_000L)
        assertEquals(10_000L + LyriconLineRules.DEFAULT_LINE_MS, end)
        assertTrue(end > 10_000L)
    }
}
