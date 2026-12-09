package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** Id3LyricsParser 字节解析测试（构造 ID3v2 帧字节，纯 JVM）。 */
class Id3LyricsParserTest {

    // ID3v2.3 帧：id(4) + size(4 大端) + flags(2) + data
    private fun frame(id: String, data: ByteArray): ByteArray {
        val out = ByteArray(10 + data.size)
        val idBytes = id.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(idBytes, 0, out, 0, 4)
        out[4] = ((data.size shr 24) and 0xFF).toByte()
        out[5] = ((data.size shr 16) and 0xFF).toByte()
        out[6] = ((data.size shr 8) and 0xFF).toByte()
        out[7] = (data.size and 0xFF).toByte()
        System.arraycopy(data, 0, out, 10, data.size)
        return out
    }

    @Test
    fun `USLT 纯文本歌词解析`() {
        // encoding=3(UTF-8) + lang(3) + desc\0 + text
        val data = byteArrayOf(3, 'z'.code.toByte(), 'h'.code.toByte(), '0'.code.toByte(), 0) +
            "第一句\n第二句".toByteArray(Charsets.UTF_8)
        val lines = Id3LyricsParser.parseUslt(data)
        assertNotNull(lines)
        assertEquals(2, lines!!.size)
        assertEquals("第一句", lines[0])
    }

    @Test
    fun `SYLT 同步歌词带时间戳解析`() {
        // encoding=3(UTF-8) + lang(3) + format(1)=2 + type(1) + desc\0 + [text\0 + ts(4 大端)]
        val text1 = "第一句".toByteArray(Charsets.UTF_8)
        val text2 = "第二句".toByteArray(Charsets.UTF_8)
        val ts1 = 1000 // 大端 4 字节
        val ts2 = 3000
        val data = byteArrayOf(
            3, 'z'.code.toByte(), 'h'.code.toByte(), '0'.code.toByte(),
            2, 1, 0 // format=2, type=1, desc 结束
        ) + text1 + byteArrayOf(0,
            (ts1 shr 24).toByte(), (ts1 shr 16).toByte(), (ts1 shr 8).toByte(), ts1.toByte()
        ) + text2 + byteArrayOf(0,
            (ts2 shr 24).toByte(), (ts2 shr 16).toByte(), (ts2 shr 8).toByte(), ts2.toByte()
        )
        val lines = Id3LyricsParser.parseSylt(data)
        assertNotNull(lines)
        assertEquals(2, lines!!.size)
        assertEquals("第一句", lines[0].text)
        assertEquals(1000, lines[0].startMs)
        assertEquals(3000, lines[1].startMs)
        // 第一行 endMs 补齐为下一行 start-1
        assertEquals(2999, lines[0].endMs)
    }

    @Test
    fun `parseBody 只认歌词帧忽略其他帧`() {
        val txxx = frame("TIT2", byteArrayOf(0) + "标题".toByteArray(Charsets.UTF_8))
        val usltData = byteArrayOf(3, 'z'.code.toByte(), 'h'.code.toByte(), '0'.code.toByte(), 0) +
            "歌词内容".toByteArray(Charsets.UTF_8)
        val uslt = frame("USLT", usltData)
        val body = txxx + uslt
        val lines = Id3LyricsParser.parseBody(body, body.size, 3)
        assertNotNull(lines)
        assertEquals(1, lines!!.size)
        assertEquals("歌词内容", lines[0].text)
    }

    @Test
    fun `无歌词帧返回 null`() {
        val txxx = frame("TIT2", byteArrayOf(0) + "标题".toByteArray(Charsets.UTF_8))
        assertNull(Id3LyricsParser.parseBody(txxx, txxx.size, 3))
    }

    @Test
    fun `非 ID3 头返回 null`() {
        val junk = "not an mp3".toByteArray()
        val lines = Id3LyricsParser.parseStream(ByteArrayInputStream(junk))
        assertNull(lines)
    }

    // ================= 3.1.5 新修的三处 =================

    /** ID3v2.2 帧：id(3) + size(3)，没有 flags。 */
    private fun frameV22(id: String, data: ByteArray): ByteArray {
        val out = ByteArray(6 + data.size)
        System.arraycopy(id.toByteArray(Charsets.ISO_8859_1), 0, out, 0, 3)
        out[3] = ((data.size shr 16) and 0xFF).toByte()
        out[4] = ((data.size shr 8) and 0xFF).toByte()
        out[5] = (data.size and 0xFF).toByte()
        System.arraycopy(data, 0, out, 6, data.size)
        return out
    }

    private fun usltData(text: String): ByteArray =
        byteArrayOf(3, 'z'.code.toByte(), 'h'.code.toByte(), '0'.code.toByte(), 0) +
            text.toByteArray(Charsets.UTF_8)

    /** 组装完整 ID3 标签（含 10 字节头），再交给 parseStream 走全流程。 */
    private fun id3Tag(major: Int, body: ByteArray, flags: Int = 0): ByteArray {
        val out = ByteArray(10 + body.size)
        out[0] = 'I'.code.toByte()
        out[1] = 'D'.code.toByte()
        out[2] = '3'.code.toByte()
        out[3] = major.toByte()
        out[4] = 0
        out[5] = flags.toByte()
        val size = body.size
        out[6] = ((size shr 21) and 0x7F).toByte()
        out[7] = ((size shr 14) and 0x7F).toByte()
        out[8] = ((size shr 7) and 0x7F).toByte()
        out[9] = (size and 0x7F).toByte()
        System.arraycopy(body, 0, out, 10, body.size)
        return out
    }

    @Test fun `封面超过2MiB仍能读取后续歌词`() {
        val body = frame("APIC", ByteArray(2 * 1024 * 1024 + 1)) + frame("USLT", usltData("有歌词"))
        assertEquals("有歌词", Id3LyricsParser.parseStream(id3Tag(3, body).inputStream())?.single()?.text)
    }

    @Test fun `跳过v23和v24扩展头`() {
        for (v in listOf(3, 4)) {
            val ext = if (v == 3) byteArrayOf(0,0,0,6,0,0,0,0,0,0) else byteArrayOf(0,0,0,6,1,0)
            val body = ext + frame("USLT", usltData("有歌词"))
            assertEquals("有歌词", Id3LyricsParser.parseStream(id3Tag(v, body, 0x40).inputStream())?.single()?.text)
        }
    }

    @Test fun `不把MPEG帧序号当作毫秒`() {
        assertNull(Id3LyricsParser.parseSylt(byteArrayOf(0,101,110,103,1,1,0,65,0,0,0,3,-24)))
    }

    // ---- ① ID3v2.2 ----

    @Test
    fun `v22 的 ULT 帧能读到歌词`() {
        // 之前 parseStream 只认 3/4，v2.2 文件在这里就被整个丢掉，
        // 于是「标题歌手都在、歌词一个字没有」
        val body = frameV22("ULT", usltData("v22 第一句\nv22 第二句"))
        val lines = Id3LyricsParser.parseStream(
            ByteArrayInputStream(id3Tag(2, body))
        )
        assertNotNull("v2.2 必须能解析", lines)
        assertEquals(2, lines!!.size)
        assertEquals("v22 第一句", lines[0].text)
    }

    @Test
    fun `v22 的其他帧不会打乱歌词帧`() {
        val title = frameV22("TT2", byteArrayOf(0) + "标题".toByteArray(Charsets.UTF_8))
        val body = title + frameV22("ULT", usltData("歌词内容"))
        val lines = Id3LyricsParser.parseBody(body, body.size, 2)
        assertNotNull(lines)
        assertEquals("歌词内容", lines!![0].text)
    }

    // ---- ② 坏帧不再吞掉后续内容 ----

    @Test
    fun `坏帧之后的歌词帧仍能读到`() {
        // 造一个大小越界的坏帧，后面再跟一个正常的 USLT。
        // 旧实现遇到越界直接 break → 后面的歌词全丢，这正是「歌词读出来不全」。
        val broken = ByteArray(10 + 4)
        System.arraycopy("TIT2".toByteArray(Charsets.ISO_8859_1), 0, broken, 0, 4)
        // 声明一个远超实际可用长度的大小
        broken[4] = 0x7F.toByte()
        broken[5] = 0xFF.toByte()
        broken[6] = 0xFF.toByte()
        broken[7] = 0xFF.toByte()

        val good = frame("USLT", usltData("坏帧之后的歌词"))
        val body = broken + good
        val lines = Id3LyricsParser.parseBody(body, body.size, 3)
        assertNotNull("坏帧不该让整份歌词消失", lines)
        assertEquals("坏帧之后的歌词", lines!![0].text)
    }

    @Test
    fun `坏帧之前的歌词也不会丢`() {
        val good = frame("USLT", usltData("好的那句"))
        val broken = ByteArray(10)
        System.arraycopy("TXXX".toByteArray(Charsets.ISO_8859_1), 0, broken, 0, 4)
        broken[4] = 0x7F.toByte()
        broken[5] = 0xFF.toByte()
        broken[6] = 0xFF.toByte()
        broken[7] = 0xFF.toByte()
        val body = good + broken
        val lines = Id3LyricsParser.parseBody(body, body.size, 3)
        assertNotNull(lines)
        assertEquals("好的那句", lines!![0].text)
    }

    // ---- ③ USLT 里塞的是 LRC ----

    @Test
    fun `USLT 里的 LRC 会转成带时间戳的行`() {
        // 粉丝：「时间戳也被当歌词内容读进去了，导致无法滚动」
        val lrc = "[00:01.00]第一句\n[00:05.50]第二句"
        val body = frame("USLT", usltData(lrc))
        val lines = Id3LyricsParser.parseBody(body, body.size, 3)
        assertNotNull(lines)
        assertEquals(2, lines!!.size)
        // 关键：必须有真实时间戳，而不是 -1
        assertEquals(1000, lines[0].startMs)
        assertEquals(5500, lines[1].startMs)
        assertEquals("第一句", lines[0].text)
        // 时间戳不能残留在正文里
        assertTrue(lines.none { it.text.contains("[00:") })
    }

    @Test
    fun `USLT 是纯文本时仍是静态行`() {
        val body = frame("USLT", usltData("没有时间的第一句\n没有时间的第二句"))
        val lines = Id3LyricsParser.parseBody(body, body.size, 3)
        assertNotNull(lines)
        // 纯文本歌词没有时间信息，保持 -1（界面按静态展示）
        assertEquals(-1, lines!![0].startMs)
        assertEquals("没有时间的第一句", lines[0].text)
    }

    @Test
    fun `USLT 里的 VTT 也能识别`() {
        val vtt = "WEBVTT\n\n00:00:02.000 --> 00:00:05.000\n字幕一句"
        val body = frame("USLT", usltData(vtt))
        val lines = Id3LyricsParser.parseBody(body, body.size, 3)
        assertNotNull(lines)
        assertEquals(2000, lines!![0].startMs)
    }

    // ---- unsynchronisation ----

    @Test
    fun `deUnsynchronise 去掉插入的 00`() {
        // 写入方把 FF 00 转成 FF 00 00 以示区分，读回要去掉多出的那个
        val data = byteArrayOf(0x41, 0xFF.toByte(), 0x00, 0x42)
        val (out, len) = Id3LyricsParser.deUnsynchronise(data, data.size)
        assertEquals(3, len)
        assertEquals(0x41, out[0].toInt())
        assertEquals(0xFF, out[1].toInt() and 0xFF)
        assertEquals(0x42, out[2].toInt())
    }

    @Test
    fun `deUnsynchronise 对没有 00 的数据原样返回`() {
        val data = byteArrayOf(1, 2, 3, 4)
        val (out, len) = Id3LyricsParser.deUnsynchronise(data, data.size)
        assertEquals(4, len)
        assertEquals(4, out[3].toInt())
    }

    @Test
    fun `开启 unsynchronisation 的标签也能读到歌词`() {
        val body = frame("USLT", usltData("带 unsync 的歌词"))
        // flags bit7 = 0x80，且正文里没有需要还原的 FF 00，内容应原样解析
        val lines = Id3LyricsParser.parseStream(
            ByteArrayInputStream(id3Tag(3, body, flags = 0x80))
        )
        assertNotNull(lines)
        assertEquals("带 unsync 的歌词", lines!![0].text)
    }
}
