package com.example.subtitleplayer

import org.junit.Assert.*
import org.junit.Test

class LyricDocumentTest {
    private val utf8 = byteArrayOf(-17, -69, -65)
    private val encodings = listOf(
        Charsets.UTF_8 to byteArrayOf(), Charsets.UTF_8 to utf8,
        Charsets.UTF_16LE to byteArrayOf(-1, -2), Charsets.UTF_16BE to byteArrayOf(-2, -1),
        charset("GBK") to byteArrayOf(), charset("Shift_JIS") to byteArrayOf()
    )

    @Test fun repeatedCalibrationAndResetPreserveEveryBodyByte() {
        for ((cs, bom) in encodings) {
            val lyric = if (cs == charset("Shift_JIS")) "こんにちは" else "你好世界"
            val body = "\r\n \t[ti: $lyric ]\r[00:01.00]$lyric  \n\n[00:02] $lyric\t"
            fun raw(s: String) = bom + s.toByteArray(cs)
            val original = raw(body)
            assertEquals(body, LyricOffset.decodeLrcText(original))
            var data = original
            repeat(12) {
                data = LyricDocument.read(data).withOffset(100)
                assertArrayEquals(raw("[offset:100]\r\n$body"), data)
                data = LyricDocument.read(data).withOffset(-300)
                assertArrayEquals(raw("[offset:-200]\r\n$body"), data)
                data = LyricDocument.read(data).withOffset(200)
                assertArrayEquals(original, data)
            }
        }
    }

    @Test fun changeOnlyNumberAndRemoveDuplicateMetadata() {
        val original = "[ti:月亮]\r  [ OFFSET ： +100 ] \r\n\n[offset:500]\n[00:01] 月亮 \t"
        val expected = "[ti:月亮]\r  [ OFFSET ： -200 ] \r\n\n[00:01] 月亮 \t"
        assertArrayEquals(expected.toByteArray(), LyricDocument.read(original.toByteArray()).withOffset(-300))
    }

    @Test fun unsupportedFilesAndInlineOffsetAreNeverRewritten() {
        val line = "[00:01]abc"
        for (raw in listOf(
            "$line[offset:100]歌词", "[offset:oops]\n$line", "no time", "WEBVTT\n\n00:01.000 --> 00:03.000\n$line",
            "[offset:2147483647]\n$line", "$line\u0000", "$line\uFFFD"
        ).map { it.toByteArray() } + listOf(
            line.toByteArray(Charsets.UTF_16LE), utf8 + line.toByteArray() + byteArrayOf(-1),
            byteArrayOf(-1, -2) + line.toByteArray(Charsets.UTF_16LE) + byteArrayOf(1),
            byteArrayOf(-1, -2, 0, 0) + line.toByteArray()
        )) {
            assertThrows(IllegalStateException::class.java) { LyricDocument.read(raw).withOffset(100) }
        }
    }

    @Test fun editsRetainBomEncodingAndMixedLineEndings() {
        for ((cs, bom) in encodings.dropLast(1)) {
            val src = "[00:01]你好世界\r[00:02]a\r\n[00:03]b  \n"
            val doc = LyricDocument.read(bom + src.toByteArray(cs))
            assertArrayEquals(bom + src.replace("]a", "]月亮").toByteArray(cs), doc.editLine(1, "月亮"))
        }
    }

    @Test fun ambiguousOrUnencodableEditsFailClosed() {
        val jp = "[00:01]こんにちは".toByteArray(charset("Shift_JIS"))
        val doc = LyricDocument.read(jp)
        assertEquals("[00:01]こんにちは", doc.text)
        assertThrows(IllegalStateException::class.java) { doc.editLine(0, "変更") }
        val gbk = LyricDocument.read("[00:01]你好世界".toByteArray(charset("GBK")))
        assertThrows(IllegalStateException::class.java) { gbk.editLine(0, "🎵") }
    }
}
