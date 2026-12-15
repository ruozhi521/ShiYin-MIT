package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class ScanPipeTest {
    @Test fun artworkOnNonSeekableStreams() {
        // ID3v2.3，8192 字节 APIC 后面紧跟 TIT2。帧大小为大端，标签大小为 syncsafe。
        val body = "APIC".toByteArray() + byteArrayOf(0, 0, 32, 0, 0, 0) + ByteArray(8192) +
            "TIT2".toByteArray() + byteArrayOf(0, 0, 0, 2, 0, 0, 3, 65)
        val bytes = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 64, 22) + body
        var singles = 0
        var blocks = 0
        repeat(2100) {
            val stream = object : ByteArrayInputStream(bytes) {
                override fun skip(n: Long) = 0L
                override fun read(): Int {
                    singles++
                    return super.read()
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    blocks++
                    return super.read(b, off, len)
                }
            }
            assertEquals("A" to null, Id3TagReader.readStream(stream))
        }
        println("nonSeekable files=2100 singleReads=$singles blockReads=$blocks")
        assertEquals(0, singles)
        assertEquals(2100 * 5, blocks)
    }
}
