package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ContainerLyricsTest {
    private fun be(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
    private fun le(n: Int) = be(n).reversedArray()
    private fun ascii(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    private fun comments(vararg fields: String) = ByteArrayOutputStream().apply {
        write(le(3))
        write(ascii("app"))
        write(le(fields.size))
        for (field in fields) {
            val bytes = field.toByteArray()
            write(le(bytes.size))
            write(bytes)
        }
    }.toByteArray()

    private fun flac(block: ByteArray) = ascii("fLaC") + be(34) + ByteArray(34) +
        be((0x84 shl 24) or block.size) + block

    // 模拟短读、无法 skip 和 available() 不可靠的内容提供方。
    private fun parse(bytes: ByteArray) = Id3LyricsParser.parseStream(object : ByteArrayInputStream(bytes) {
        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        override fun skip(n: Long) = 0L
        override fun available() = 0
    })

    @Test fun flacPlainLyricsKeepStaticTimes() {
        val lines = parse(flac(comments("TITLE=忽略", "unSyncedLyrics= 第一句 \r\n\n 第二=句\u0000")))
        assertEquals(listOf(
            SubtitleLine(-1, Int.MAX_VALUE, "第一句"),
            SubtitleLine(-1, Int.MAX_VALUE, "第二=句")
        ), lines)
    }

    @Test fun flacPrefersTimedLyricsAndUsesExistingLrcRules() {
        val data = comments("LYRICS=静态", "SyncedLyrics=\uFEFF[offset:10]\n[00:03][00:01.25]重复")
        assertEquals(listOf(1260, 3010), parse(flac(data))?.map { it.startMs })
    }

    @Test fun flacRejectsInvalidLengthsAndStopsAtLastBlock() {
        assertNull(parse(flac(le(-1) + le(0))))
        assertNull(parse(flac(le(0) + le(Int.MAX_VALUE))))
        assertNull(parse(flac(le(0) + le(1) + le(-1))))
        assertNull(parse(flac(comments("LYRICS=截断")).dropLast(1).toByteArray()))
        assertNull(parse(flac(comments("ARTIST=LYRICS=伪标签")) + flac(comments("LYRICS=越界"))))
        assertNull(parse(ascii("fLaC") + be(0x04ffffff) + byteArrayOf(0, 0)))
    }

    private fun page(index: Int, flags: Int, laces: ByteArray, body: ByteArray, stream: Int = 7): ByteArray {
        val header = ByteBuffer.allocate(27).order(ByteOrder.LITTLE_ENDIAN)
            .put(ascii("OggS")).put(0.toByte()).put(flags.toByte()).putLong(0L)
            .putInt(stream).putInt(index).putInt(0).put(laces.size.toByte())
        return header.array() + laces + body
    }

    @Test fun vorbisPacketSpansPagesAndSkipsOtherStreams() {
        val id = ascii("\u0001vorbis") + ByteArray(23)
        val tags = ascii("\u0003vorbis") + comments("TITLE=" + "a".repeat(220), "LYRICS=[01:02.3]尾声") + byteArrayOf(1)
        val first = page(0, 2, byteArrayOf(id.size.toByte()), id)
        val start = page(1, 0, byteArrayOf(-1), tags.copyOf(255))
        val other = page(0, 2, byteArrayOf(1), byteArrayOf(0), stream = 8)
        val rest = tags.copyOfRange(255, tags.size)
        fun tail(index: Int, flags: Int) = page(index, flags, byteArrayOf(rest.size.toByte()), rest)
        val lines = parse(first + start + other + tail(2, 1))
        assertEquals(SubtitleLine(62300, Int.MAX_VALUE, "尾声"), lines?.single())
        assertNull(parse(first + start + tail(2, 0)))
        assertNull(parse(first + start + tail(3, 1)))
        assertNull(parse(first + start))
    }

    @Test fun opusPacketsOnSamePageIgnoreTrailingAudio() {
        val id = ascii("OpusHead") + ByteArray(11)
        val tags = ascii("OpusTags") + comments("lyrics=第一行\n第二行")
        val laces = byteArrayOf(id.size.toByte(), tags.size.toByte(), 3)
        val lines = parse(page(0, 2, laces, id + tags + ascii("abc")))
        assertEquals(listOf("第一行", "第二行"), lines?.map { it.text })
        assertNull(parse(page(0, 2, laces, id + tags.copyOf(tags.size - 1))))
        assertNull(parse(page(0, 2, laces, id + ascii("FakeTags") + tags.copyOfRange(8, tags.size))))
    }

    private fun box(type: String, data: ByteArray) = be(data.size + 8) + ascii(type) + data
    private val ftyp = box("ftyp", ascii("M4A ") + be(0))
    private fun movie(data: ByteArray, type: Int = 1): ByteArray {
        val item = box("©lyr", box("data", be(type) + be(0) + data))
        val list = box("ilst", box("covr", byteArrayOf(1, 2)) + item)
        return box("moov", box("udta", box("meta", be(0) + list)))
    }

    @Test fun mp4SkipsLargeExtendedMdatWithoutReadingPayload() {
        val size = 5L * 1024 * 1024 * 1024
        val prefix = (ftyp + be(1) + ascii("mdat") + ByteBuffer.allocate(8).putLong(size + 16).array()).inputStream()
        val suffix = movie("[00:02.5]跳过音频".toByteArray()).inputStream()
        var remaining = size
        val stream = object : InputStream() {
            override fun read(): Int = error("不应逐字节读取")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (prefix.available() > 0) return prefix.read(b, off, len)
                check(remaining == 0L) { "读取了 mdat 正文" }
                return suffix.read(b, off, len)
            }
            override fun skip(n: Long): Long {
                if (prefix.available() > 0) return prefix.skip(n)
                if (remaining == 0L) return suffix.skip(n)
                val skipped = minOf(n, remaining, 1L shl 30)
                remaining -= skipped
                return skipped
            }
        }
        assertEquals(SubtitleLine(2500, Int.MAX_VALUE, "跳过音频"), Id3LyricsParser.parseStream(stream)?.single())
        assertEquals(0L, remaining)
    }

    @Test fun mp4DoesNotDrainLargeMdatOnSequentialStream() {
        val prefix = (ftyp + be(512 * 1024 * 1024) + ascii("mdat")).inputStream()
        val sequential = object : InputStream() {
            override fun read(): Int {
                check(prefix.available() > 0) { "顺序读取了大段音频" }
                return prefix.read()
            }
        }
        assertNull(Id3LyricsParser.parseStream(sequential))
    }

    @Test fun mp4HandlesUtf16AndDoesNotSearchAudioForTags() {
        val moov = movie("静态歌词".toByteArray(Charsets.UTF_16BE), 2)
        assertEquals(SubtitleLine(-1, Int.MAX_VALUE, "静态歌词"), parse(ftyp + moov)?.single())
        assertNull(parse(ftyp + box("mdat", moov)))
        assertNull(parse(ftyp + movie(ascii("image"), 13)))
    }

    @Test fun mp4RejectsOverflowTruncationAndEscapingChild() {
        assertNull(parse(ftyp + be(1) + ascii("mdat") + ByteBuffer.allocate(8).putLong(Long.MAX_VALUE).array()))
        assertNull(parse(ftyp + be(7) + ascii("moov")))
        val moov = movie(ascii("test"))
        assertNull(parse(ftyp + moov.copyOf(moov.size - 1)))
        assertNull(parse(ftyp + be(16) + moov.copyOfRange(4, moov.size)))
    }
}
