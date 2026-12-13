package com.example.subtitleplayer

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class Id3StreamTest {
    private fun number(n: Int, bits: Int = 7, width: Int = 4) = ByteArray(width) { i ->
        ((n shr (bits * (width - i - 1))) and ((1 shl bits) - 1)).toByte()
    }

    private fun frame(id: String, bytes: ByteArray, version: Int = 3): ByteArray {
        val length = if (version == 2) number(bytes.size, 8, 3)
            else number(bytes.size, if (version == 4) 7 else 8) + ByteArray(2)
        return id.toByteArray() + length + bytes
    }

    private fun tag(version: Int, data: ByteArray, flags: Int = 0) =
        "ID3".toByteArray() + byteArrayOf(version.toByte(), 0, flags.toByte()) + number(data.size) + data

    @Test fun skipsArtworkAndStopsAfterBothFramesDespiteShortReads() {
        val art = ByteArray(512 * 1024)
        val bytes = tag(3, frame("APIC", art) +
            frame("TPE1", byteArrayOf(1) + "歌手".toByteArray(Charsets.UTF_16)) +
            frame("TIT2", byteArrayOf(3) + "标题".toByteArray()) +
            frame("APIC", art))
        val stream = object : ByteArrayInputStream(bytes) {
            var skipped = 0L
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertTrue("不能分配整张封面", b.size <= 64 * 1024)
                return super.read(b, off, minOf(2, len))
            }
            override fun skip(n: Long): Long = super.skip(n).also { skipped += it }
        }
        assertEquals("标题" to "歌手", Id3TagReader.readStream(stream))
        assertEquals(art.size.toLong(), stream.skipped)
        assertEquals(art.size + 10, stream.available())
    }

    @Test fun readsShortFrameIdsAndBothExtendedHeaderConventions() {
        val value = byteArrayOf(3) + "a".repeat(150).toByteArray()
        for (v in 2..4) {
            val ext = when (v) {
                3 -> number(6, 8) + ByteArray(6)
                4 -> number(6) + byteArrayOf(1, 0)
                else -> ByteArray(0)
            }
            val body = ext + frame(if (v == 2) "TT2" else "TIT2", value, v)
            val stream = tag(v, body, if (v == 2) 0 else 64).inputStream()
            assertEquals("a".repeat(150) to null, Id3TagReader.readStream(stream))
        }
    }

    @Test fun distinguishesNoMetadataFromTruncatedText() {
        assertEquals(null to null, Id3TagReader.readStream(ByteArray(10).inputStream()))
        val bytes = tag(3, frame("TIT2", byteArrayOf(3, 65, 66)))
        assertThrows(IOException::class.java) {
            Id3TagReader.readStream(bytes.copyOf(bytes.size - 1).inputStream())
        }
    }
}
