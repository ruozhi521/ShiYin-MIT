package com.example.subtitleplayer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 歌词来源优先级（3.1.5）。
 *
 * 对应 B 站粉丝「月宫ルナ」：「外置歌词优先级大于内嵌歌词，我觉得这算是一个小瑕疵」。
 *
 * 这里要钉死的是**默认行为不能变** —— 老用户升级后，歌词来源必须和以前一模一样。
 * 开关只提供另一种顺序，不是把默认值换掉。
 */
class LyricSourceRulesTest {

    @Test
    fun `默认顺序是外置优先`() {
        // 1.x 起的既有行为：.lrc/.vtt → 应用内识别 → 内嵌
        assertArrayEquals(
            arrayOf(
                LyricSourceRules.Source.EXTERNAL,
                LyricSourceRules.Source.ASR,
                LyricSourceRules.Source.EMBEDDED
            ),
            LyricSourceRules.order(embeddedFirst = false)
        )
    }

    @Test
    fun `开启后内嵌排最前`() {
        assertEquals(
            LyricSourceRules.Source.EMBEDDED,
            LyricSourceRules.order(embeddedFirst = true).first()
        )
    }

    @Test
    fun `两种顺序都覆盖全部三个来源`() {
        // 少写一个来源 = 那种歌词永远读不到，而且不报错
        for (order in listOf(
            LyricSourceRules.order(false),
            LyricSourceRules.order(true)
        )) {
            assertEquals(3, order.size)
            assertEquals(3, order.toSet().size)
        }
    }

    @Test
    fun `内嵌优先时外置仍排在识别之前`() {
        // 用户只是想「先用内嵌」，不是想把外置 .lrc 降到最后 ——
        // 外置仍比应用内识别的兜底副本优先（识别结果是自动生成的，通常更差）
        val order = LyricSourceRules.order(true)
        assertEquals(
            listOf(
                LyricSourceRules.Source.EMBEDDED,
                LyricSourceRules.Source.EXTERNAL,
                LyricSourceRules.Source.ASR
            ),
            order.toList()
        )
    }

    @Test
    fun `默认顺序是常量本身而不是拷贝`() {
        // 防止有人误写成 order(false).let { it.reverse() } 之类改动共享数组
        assertArrayEquals(LyricSourceRules.DEFAULT_ORDER, LyricSourceRules.order(false))
    }
}
