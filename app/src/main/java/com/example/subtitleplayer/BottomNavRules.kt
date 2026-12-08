package com.example.subtitleplayer

/**
 * 底部导航栏（发现 / 音乐库 / 歌单 / 视频）的显隐判定（3.1.5）。
 *
 * ## 为什么必须抽成单一判定点
 *
 * 弱志实测的 bug：**播放页切回桌面、过一会儿切回来，底部会多出一层「悬浮」**，
 * 而且那一层里糊着播放页自己的按钮（截图里能认出「返回」「词」「收藏」），
 * 和播放页的控件位置撞在一起。
 *
 * 根因不是玻璃效果，是**判定散落在两处**：
 *
 * - [MainActivity.showPage] 里有一份：`hideNav = VIDEO || PLAYER || LYRICS`
 * - [MainActivity.exitImmersion] 里**没有判定**，直接 `bottomNav.visibility = VISIBLE`
 *
 * 于是「播放页 → 点一下屏幕/点封面退出沉浸」这条路径会把本该隐藏的导航**强行放回来**。
 * 而导航是玻璃背景，它会把下层 `pageContainer`（也就是播放页）画进自己的背景里 ——
 * 看起来就是「多出了一个悬浮图标，还跟播放页的图标撞位置」。
 *
 * 「切后台再回来」更容易撞上：`enterImmersion()` 用
 * `animate().withEndAction { ... GONE }`，Activity 不可见时这个回调可能不执行，
 * 导航就停在「VISIBLE 但 alpha=0」的半吊子状态；再回前台随便点一下就翻回可见。
 *
 * 修法不是打补丁，而是**让判定只有一处**：谁想知道该不该显示，都问这里。
 * 这和 2.13 把迷你播放条收进 [MiniPlayerRules] 是同一个教训 ——
 * 那次也是两份副本，视频页只加进了其中一份。
 */
internal object BottomNavRules {

    /**
     * 该页面是否显示底部导航。
     *
     * 视频页 / 播放页 / 歌词页**都不显示**：它们各自是全屏内容，
     * 导航条挂在上面既占地方，又会和页面自己的控件抢位置。
     *
     * @param page 当前页面
     */
    fun shouldShow(page: Page): Boolean =
        page != Page.VIDEO && page != Page.PLAYER && page != Page.LYRICS
}
