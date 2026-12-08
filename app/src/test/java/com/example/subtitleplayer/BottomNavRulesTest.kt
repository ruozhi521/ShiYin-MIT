package com.example.subtitleplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 底部导航显隐判定（3.1.5）。
 *
 * 这是弱志实测 bug 的回归防线：「播放页切回桌面再回来，底部多出一层悬浮，
 * 还跟播放页的图标撞位置」。
 *
 * 根因不是玻璃渲染，而是判定散了两份 —— [MainActivity.exitImmersion] 里
 * 无条件把导航设成可见，绕过了 [MainActivity.showPage] 的规则。
 * 现在只有这一个函数说了算，所以这里要把它钉死：
 * **三个全屏页面必须隐藏，其余必须显示，一个都不能漏**。
 */
class BottomNavRulesTest {

    @Test
    fun `播放页不显示底部导航`() {
        // 就是这条漏了，才有「播放页上多出一层悬浮」
        assertFalse(BottomNavRules.shouldShow(Page.PLAYER))
    }

    @Test
    fun `歌词页不显示`() {
        assertFalse(BottomNavRules.shouldShow(Page.LYRICS))
    }

    @Test
    fun `视频页不显示`() {
        assertFalse(BottomNavRules.shouldShow(Page.VIDEO))
    }

    @Test
    fun `列表类页面都显示`() {
        // 这些页面需要导航栏切换，一个都不能少 —— 少一个用户就走不到那个页面
        for (p in listOf(
            Page.DISCOVER, Page.LIBRARY, Page.PLAYLIST, Page.SEARCH,
            Page.FAVORITES, Page.PLAYLISTS, Page.VIDEOS
        )) {
            assertTrue("$p 应该显示导航", BottomNavRules.shouldShow(p))
        }
    }

    @Test
    fun `所有页面都有明确结论`() {
        // 新增页面时如果枚举里漏判，这条会失败，提醒开发者确认它属于哪一类
        val fullScreen = setOf(Page.PLAYER, Page.LYRICS, Page.VIDEO)
        for (p in Page.values()) {
            val expected = p !in fullScreen
            assertTrue(
                "$p 的显隐与预期不符",
                BottomNavRules.shouldShow(p) == expected
            )
        }
    }
}
