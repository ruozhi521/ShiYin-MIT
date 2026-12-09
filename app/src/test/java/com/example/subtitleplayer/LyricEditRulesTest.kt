package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** LyricEditRules 单测：按文件行号替换正文，纯字符串逻辑。 */
class LyricEditRulesTest {

    private fun ok(r: LyricEditRules.Result): String {
        assertTrue("期望成功，实际 $r", r is LyricEditRules.Result.Ok)
        return (r as LyricEditRules.Result.Ok).text
    }

    @Test
    fun `替换指定行正文 其余行原样保留`() {
        val lrc = "[00:01.00]第一行\n[00:05.00]第二行\n[00:09.00]第三行"
        val out = ok(LyricEditRules.replaceLineAt(lrc, 1, "改过的第二行"))
        assertEquals("[00:01.00]第一行\n[00:05.00]改过的第二行\n[00:09.00]第三行", out)
    }

    @Test
    fun `保留时间标签的原始写法`() {
        // 全角冒号、三位毫秒都不该被重排成别的格式
        val out = ok(LyricEditRules.replaceLineAt("[00：12.340]旧正文", 0, "新正文"))
        assertEquals("[00：12.340]新正文", out)
    }

    @Test
    fun `同一行多个时间戳时标签全部保留`() {
        val out = ok(LyricEditRules.replaceLineAt("[00:12.34][00:15.00]副歌", 0, "新副歌"))
        assertEquals("[00:12.34][00:15.00]新副歌", out)
    }

    @Test
    fun `行号越界返回 NotALyricLine`() {
        val lrc = "[00:01.00]第一行"
        assertTrue(LyricEditRules.replaceLineAt(lrc, 5, "x") is LyricEditRules.Result.NotALyricLine)
        assertTrue(LyricEditRules.replaceLineAt(lrc, -1, "x") is LyricEditRules.Result.NotALyricLine)
    }

    @Test
    fun `改到元数据行或空行不生效`() {
        val lrc = "[ti:歌名]\n\n[00:01.00]正文"
        assertTrue(LyricEditRules.replaceLineAt(lrc, 0, "x") is LyricEditRules.Result.NotALyricLine)
        assertTrue(LyricEditRules.replaceLineAt(lrc, 1, "x") is LyricEditRules.Result.NotALyricLine)
        // 第三行才是歌词行
        assertEquals("[ti:歌名]\n\n[00:01.00]x", ok(LyricEditRules.replaceLineAt(lrc, 2, "x")))
    }

    @Test
    fun `空正文视为无效 不改文件`() {
        val lrc = "[00:01.00]第一行"
        assertTrue(LyricEditRules.replaceLineAt(lrc, 0, "   ") is LyricEditRules.Result.NotALyricLine)
    }

    @Test
    fun `正文里的换行被压成空格`() {
        val out = ok(LyricEditRules.replaceLineAt("[00:01.00]旧", 0, "上句\n下句"))
        assertEquals("[00:01.00]上句 下句", out)
        assertEquals("整份文本不能多出换行（lrc 一行一条）", 0, out.count { it == '\n' })
    }

    @Test
    fun `offset 标签行与元数据行原样保留`() {
        val lrc = "[ti:歌名]\n[offset:500]\n[00:01.00]旧"
        val out = ok(LyricEditRules.replaceLineAt(lrc, 2, "新"))
        assertEquals("[ti:歌名]\n[offset:500]\n[00:01.00]新", out)
    }

    @Test
    fun `保留 CRLF 换行风格`() {
        val lrc = "[00:01.00]旧\r\n[00:05.00]第二行\r\n"
        val out = ok(LyricEditRules.replaceLineAt(lrc, 0, "新"))
        assertEquals("[00:01.00]新\r\n[00:05.00]第二行\r\n", out)
    }

    @Test
    fun `时分秒四点式标签可识别`() {
        val out = ok(LyricEditRules.replaceLineAt("[00:01:12.34]旧", 0, "新"))
        assertEquals("[00:01:12.34]新", out)
    }

    @Test
    fun `全角方括号的行也能改 且保留全角写法`() {
        val out = ok(LyricEditRules.replaceLineAt("［00:12.34］旧", 0, "新"))
        assertEquals("［00:12.34］新", out)
    }

    @Test
    fun `解析条目与文件行号一一对应`() {
        // 解析器给出的 lineIndex 必须能直接交给 replaceLineAt
        val lrc = "[ti:歌名]\n[00:01.00]第一行\n\n[00:05.00][00:09.00]副歌"
        val entries = SubtitleParser.lrcEntries(lrc)
        assertEquals(3, entries.size) // 副歌那条一行两时间戳 → 两条
        val idx = LyricEditRules.findEntry(entries, 5000, "副歌")
        assertTrue(idx >= 0)
        val lineIndex = entries[idx].lineIndex
        assertEquals(3, lineIndex)
        val out = ok(LyricEditRules.replaceLineAt(lrc, lineIndex, "新副歌"))
        assertEquals("[ti:歌名]\n[00:01.00]第一行\n\n[00:05.00][00:09.00]新副歌", out)
    }

    @Test
    fun `findEntry 同时比对时间与正文`() {
        val lrc = "[00:01.00]同样的话\n[00:05.00]同样的话\n[00:09.00]别的话"
        val entries = SubtitleParser.lrcEntries(lrc)
        assertEquals(1, LyricEditRules.findEntry(entries, 5000, "同样的话"))
        assertEquals(2, LyricEditRules.findEntry(entries, 9000, "别的话"))
        assertEquals(-1, LyricEditRules.findEntry(entries, 9999, "别的话"))
    }

    // ---------- 3.1.6：改不了原文的真实原因 ----------
    //
    // 粉丝「载着余晖的小船」：「为啥想修改原文就提示歌词来自内嵌标签不能修改。
    // 但明明根本就没台本也没有其他字幕文件，在音乐标签里查看该音频也没有内嵌歌词」
    //
    // 他没看错 —— 原来所有失败都弹同一句「来自内嵌标签」。以下用例钉住三种原因的分辨。

    @Test
    fun `内嵌歌词判定为 EMBEDDED`() {
        assertEquals(
            LyricEditRules.Reason.EMBEDDED,
            LyricEditRules.reasonOf(LyricSourceRules.EMBEDDED_LABEL)
        )
    }

    @Test
    fun `识别歌词可以改 不拦`() {
        // ASR 生成的歌词存在 filesDir/asr_lrc，是可写的
        assertNull(LyricEditRules.reasonOf("识别歌词"))
    }

    @Test
    fun `外置 lrc 可以改 不拦`() {
        assertNull(LyricEditRules.reasonOf("歌名.lrc"))
        // 大小写不敏感
        assertNull(LyricEditRules.reasonOf("歌名.LRC"))
    }

    @Test
    fun `vtt srt txt 都判定为 NOT_LRC`() {
        // 本编辑器只懂方括号时间戳，写回这些格式会坏文件。
        // 原来只拦 .vtt，.srt/.txt 的人能进编辑框、打完字才失败。
        assertEquals(LyricEditRules.Reason.NOT_LRC, LyricEditRules.reasonOf("歌名.vtt"))
        assertEquals(LyricEditRules.Reason.NOT_LRC, LyricEditRules.reasonOf("歌名.srt"))
        assertEquals(LyricEditRules.Reason.NOT_LRC, LyricEditRules.reasonOf("字幕.txt"))
    }

    @Test
    fun `来源未知时返回 null 交给读文件判定`() {
        // 不能因为「不知道」就误报成内嵌
        assertNull(LyricEditRules.reasonOf(null))
        assertNull(LyricEditRules.reasonOf(""))
        assertNull(LyricEditRules.reasonOf("   "))
        // 没有扩展名的外置文件名：当成可尝试
        assertNull(LyricEditRules.reasonOf("歌名"))
    }

    @Test
    fun `绝不会把非内嵌来源误判成内嵌`() {
        // 这条是本次 bug 的回归防线：EMBEDDED 只能由真正内嵌那一支产生
        val nonEmbedded = listOf(
            "识别歌词", "歌名.lrc", "歌名.vtt", "歌名.srt", "字幕.txt", null, ""
        )
        for (name in nonEmbedded) {
            assertTrue(
                "「$name」不该被判定为内嵌歌词",
                LyricEditRules.reasonOf(name) != LyricEditRules.Reason.EMBEDDED
            )
        }
    }
}
