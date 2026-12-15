package com.example.subtitleplayer

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.media.AudioFormat

class AsrWindowsTest {
    @Test fun endOfInputOnlyProcessesPreviouslyUnseenSamples() {
        for (n in 0..103) {
            val audio = FloatArray(n) { it.toFloat() }
            val windows = AsrWindows(12, 3)
            val received = mutableListOf<Int>()
            fun collect(offset: Long, data: FloatArray) {
                val pos = offset.toInt()
                assertEquals(received.size * 12, pos)
                assertTrue(pos == 0 || data.size > 3)
                assertArrayEquals(audio.copyOfRange(pos, minOf(n,pos+15)), data,0f)
                received.add(pos+data.size)
                data.fill(-100f)
            }
            var i = 0
            while(i < n) {
                val end = minOf(i + (i % 21) + 1, n)
                windows.push(audio.copyOfRange(i,end),::collect)
                i = end
            }
            windows.finish(::collect)
            assertEquals(n,received.lastOrNull() ?: 0)
        }
    }
    @Test fun consecutiveCharactersInOneWindowRemainIntact() {
        val st=AsrStitcher(1.5)
        st.add(0.0,listOf(0.1 to "あ",0.1 to "い",0.14 to "う",0.18 to "う"))
        assertEquals("あいうう",st.tokens.joinToString(""){it.second})
    }
    @Test fun sharedBoundaryTokensAppearOnlyOnce() {
        val st=AsrStitcher(1.5)
        st.add(0.0,listOf(5.8 to "ま",6.1 to "た",6.25 to "明",6.45 to "日"))
        st.add(6.0,listOf(6.14 to "た",6.21 to "明",6.47 to "日",6.6 to "ね"))
        assertEquals("また明日ね",st.tokens.joinToString(""){it.second})
        assertEquals(1,st.matchedSeams)
        assertTrue(st.tokens.zipWithNext().all {it.first.first<=it.second.first})
    }
    @Test fun emptyAndSparseWindowsDoNotEraseSpeechOrMoveTime() {
        val st=AsrStitcher(1.5)
        st.add(0.0, listOf(6.5 to "一",7.3 to "二"))
        st.add(6.0, listOf(6.49 to "一"))
        st.add(12.0,emptyList())
        st.add(18.0,listOf(19.0 to "三"))
        assertEquals(listOf("一","二","三"),st.tokens.map{it.second})
        assertEquals(19.0,st.tokens.last().first,0.0001)
    }
    @Test fun continuationDoesNotDuplicateEarlierSyllables() {
        val st = AsrStitcher(1.5)
        st.add(0.0, listOf(6.1 to "う",6.4 to "ん"))
        st.add(6.0, listOf(6.12 to "う",6.44 to "ん",6.7 to "う",6.95 to "ん"))
        assertEquals("うんうん",st.tokens.joinToString(""){it.second})
    }
    @Test fun pcmFloatAndInterleavedStereoRespectOffset() {
        val bb=ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0).putFloat(0.25f).putFloat(0.75f).putFloat(-1f).putFloat(-1f).flip()
        bb.position(4)
        val samples=ShortArray(2)
        assertEquals(2,SpeechRecManager.downmix(bb,2,samples,AudioFormat.ENCODING_PCM_FLOAT))
        assertEquals(16383.0,samples[0].toDouble(),1.0)
        assertEquals(-32767,samples[1].toInt())
    }
    @Test fun pcm16AndPacked24PreserveTailFrames() {
        val out=ShortArray(2)
        val a=ByteBuffer.wrap(byteArrayOf(1,0,0,1))
        assertEquals(2,SpeechRecManager.downmix(a,1,out,AudioFormat.ENCODING_PCM_16BIT))
        assertArrayEquals(shortArrayOf(1,256),out)
        val b=ByteBuffer.wrap(byteArrayOf(0,1,0,0,0,1))
        assertEquals(2,SpeechRecManager.downmix(b,1,out,21))
        assertArrayEquals(shortArrayOf(1,256),out)
    }
}
