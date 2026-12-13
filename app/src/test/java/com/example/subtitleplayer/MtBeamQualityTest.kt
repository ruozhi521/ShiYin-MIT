package com.example.subtitleplayer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

class MtBeamQualityTest {
    private val pad = MarianBpe.PAD_ID
    private val eos = MarianBpe.EOS_ID
    private val off = Float.NEGATIVE_INFINITY

    @Test fun stopBeforeExpandingBeamsThatCannotCatchUp() {
        var calls = 0
        val ids = MtDecode.beamSearch(pad, 4, 200, eos) { seq ->
            calls++
            if (seq.size == 1) floatArrayOf(off, 12f, 1f, 0f)
            else floatArrayOf(12f, 0f, 1f, 0f)
        }
        assertArrayEquals(intArrayOf(1), ids)
        assertEquals(2, calls)
    }

    @Test fun slightLengthCompensationCanStillWinAfterShorterBeamFinishes() {
        // 短句累计概率略高，长句归一化后反超。只比较当前累计概率会错误早停。
        val ids = MtDecode.beamSearch(pad, 2, 3, eos) { seq ->
            when {
                seq.size == 1 -> floatArrayOf(off, 0f, -0.01f)
                seq.size == 2 && seq[1] == 2 -> floatArrayOf(off, off, off, 0f)
                else -> floatArrayOf(0f)
            }
        }
        assertArrayEquals(intArrayOf(2, 3), ids)
    }

    @Test fun noRepeatAppliesToEveryBeamWithoutGivingItsAlternativesExtraProbability() {
        val ids = MtDecode.beamSearch(pad, 2, 20, eos) { floatArrayOf(0f, 10f) }
        assertArrayEquals(intArrayOf(1, 1, 1), ids)
        val row = floatArrayOf(0f, 10f, -1f)
        val unmasked = MtDecode.logSoftmaxTopK(row, 3, pad)
        val masked = MtDecode.logSoftmaxTopK(row, 2, pad, intArrayOf(1))
        assertEquals(unmasked.drop(1), masked)
        assertTrue(row.contentEquals(floatArrayOf(0f, 10f, -1f)))
    }

    @Test fun maskedValuesAndNonFiniteValuesCannotBecomeCandidates() {
        val row = floatArrayOf(off, Float.NaN, Float.POSITIVE_INFINITY, 1e30f, 1e30f)
        val top = MtDecode.logSoftmaxTopK(row, 8, pad)
        assertEquals(listOf(3, 4), top.map { it.first })
        assertEquals(-ln(2.0), top.first().second, 1e-12)
        assertEquals(3, MtDecode.argmax(row, pad))
        assertEquals(-1, MtDecode.argmax(row, pad, intArrayOf(3, 4)))
        assertTrue(MtDecode.logSoftmaxTopK(row, 4, pad, intArrayOf(3, 4)).isEmpty())
    }

    @Test fun atTokenLimitUseCompleteOutputOrFallBackWhenEosWasNeverAvailable() {
        val complete = MtDecode.beamSearch(pad, 2, 2, eos) { seq ->
            if (seq.size == 1) floatArrayOf(off, 1f)
            else floatArrayOf(0f, off, 1f)
        }
        assertArrayEquals(intArrayOf(1), complete)
        val partial = MtDecode.beamSearch(pad, 2, 2, eos) { floatArrayOf(off, 1f) }
        assertArrayEquals(intArrayOf(1, 1), partial)
    }
}
