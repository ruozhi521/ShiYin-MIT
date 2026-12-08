package com.example.subtitleplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 桌面歌词悬浮窗：在其他应用上层显示歌词。
 *
 * ## 3.1.5：从「单句」扩成「上下句 + 当前句聚焦」
 *
 * 粉丝「邪恶西瓜猫」：「up 能加一个桌面浮动歌词的功能吗」。
 * 而拾音 1.32 起其实已经有桌面歌词，只是**只显示当前一句**。弱志的区分很准：
 *
 * > 我们目前只是桌面歌词，没有桌面浮动歌词，桌面浮动歌词应该是带有上下句
 * > 且聚焦当前句子的那种吧？
 *
 * 跟随演唱真正需要的正是这个：这一句还没唱完，眼睛已经能看到下一句。
 * 单句模式在换行瞬间会「跳一下」，句子长短差得多时尤其难读。
 *
 * 两种模式都保留：[KEY_THREE_LINES] 关掉就退回老的单句样式（老用户观感不变）。
 *
 * ## 视觉层级
 *
 * - 当前句：用户设定的字号、完整不透明、**加粗**
 * - 上下句：当前句的 [CONTEXT_SCALE] 倍字号、[CONTEXT_ALPHA] 透明度
 *
 * 只靠字号不够 —— 壁纸颜色深时小字天然更难看清，叠加透明度才拉开层次。
 *
 * 支持拖动（未锁定时）、字号、背景透明度、文字颜色、位置记忆。
 */
class DesktopLyricsOverlay(context: Context) {

    private val appContext = context.applicationContext
    private var wm: WindowManager? = null
    /** 外层容器（拖动监听挂在它上面，子 TextView 不各自处理触摸）。 */
    private var box: LinearLayout? = null
    private var tvPrev: TextView? = null
    private var tvCur: TextView? = null
    private var tvNext: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var visible = false

    /**
     * 上一次收到的歌词快照（3.1.5）。
     *
     * 用途只有一个：用户切换「显示上下句」时，能**立刻**按新模式重排当前内容。
     * 否则要等下一句歌词（5~10 秒后）才看到变化 —— 那时用户早以为开关没生效了。
     */
    private var lastLines: List<SubtitleLine> = emptyList()
    private var lastTrans: Map<Int, String> = emptyMap()
    private var lastPos: Int = 0

    private val prefs: SharedPreferences
        get() = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        const val PREFS_NAME = "player"
        const val KEY_LOCKED = "desktop_lyrics_locked"
        const val KEY_CENTER = "desktop_lyrics_center"
        const val KEY_SIZE = "desktop_lyrics_size"
        const val KEY_ALPHA = "desktop_lyrics_alpha"
        const val KEY_COLOR = "desktop_lyrics_color"
        const val KEY_X = "desktop_lyrics_x"
        const val KEY_Y = "desktop_lyrics_y"

        /**
         * 是否显示上下句（3.1.5，默认开）。
         *
         * 默认开是因为这本来就是他反馈里要的形态；关掉即退回 1.32 的单句样式，
         * 想省屏幕空间或嫌它高的用户可以关。
         */
        const val KEY_THREE_LINES = "desktop_lyrics_three_lines"

        /** 上下句相对当前句的字号比例。0.78 是在「看得出层级」与「仍然可读」之间的折中。 */
        private const val CONTEXT_SCALE = 0.78f

        /** 上下句透明度（0-255）。太淡会看不见，太实又抢当前句的注意力。 */
        private const val CONTEXT_ALPHA = 0x99

        /** 背景透明度档位对应的背景色（0 不透明 / 1 半透明 / 2 更透明 / 3 完全透明）。 */
        fun bgColor(alphaLevel: Int): Int = when (alphaLevel) {
            1 -> (0x99 shl 24) or 0x1E1E1E
            2 -> (0x66 shl 24) or 0x1E1E1E
            3 -> Color.TRANSPARENT
            else -> -0x00E1E1E2 // 0xFF1E1E1E
        }

        /** 文字颜色：-1 默认白色，其余为用户自选色值。 */
        fun textColor(saved: Int): Int = if (saved == -1) Color.WHITE else saved

        fun sizeSp(level: Int): Float = when (level) {
            1 -> 15f
            2 -> 22f
            else -> 18f
        }
    }

    fun isVisible(): Boolean = visible

    /** 是否启用上下句模式（每次读取，改设置后立即生效）。 */
    private fun threeLines(): Boolean = prefs.getBoolean(KEY_THREE_LINES, true)

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (visible) return
        if (!Settings.canDrawOverlays(appContext)) return
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // 外层竖直容器：三句叠着放。用容器而不是单个 TextView 的理由是
        // 每句要能独立控制字号/透明度/字重 —— 一个 TextView 里塞多行只能靠 Spannable，
        // 那会让「拖动时重新测量宽度」变得很难把握（Spannable 不参与 measure）。
        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        tvPrev = makeLine(container, isCurrent = false)
        tvCur = makeLine(container, isCurrent = true)
        tvNext = makeLine(container, isCurrent = false)

        // 初始占位：还没开始播时给一句引导，而不是一块空窗
        tvCur?.text = appContext.getString(R.string.desktop_lyrics_ready)
        tvPrev?.visibility = View.GONE
        tvNext?.visibility = View.GONE

        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        p.y = prefs.getInt(KEY_Y, 0)
        this.wm = wm
        this.box = container
        this.params = p
        applyStyle()
        applyCenterMode()
        applyLockFlags()
        container.setOnTouchListener(DragListener(container, p))
        wm.addView(container, p)
        visible = true
        clampIntoScreen()
    }

    /** 建一行 TextView 并加进容器。当前句稍后由 [applyStyle] 单独强调。 */
    private fun makeLine(parent: LinearLayout, isCurrent: Boolean): TextView {
        val tv = TextView(appContext).apply {
            gravity = Gravity.CENTER
            maxWidth = dp(640)
            setTextColor(Color.WHITE)
            includeFontPadding = false
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        // 上下句与当前句之间留一点呼吸，否则三行会糊成一段
        if (!isCurrent) lp.topMargin = dp(2)
        parent.addView(tv, lp)
        return tv
    }

    fun hide() {
        if (!visible) return
        try {
            wm?.removeView(box)
        } catch (e: Exception) {
            // view 可能已移除
        }
        wm = null
        box = null
        tvPrev = null
        tvCur = null
        tvNext = null
        params = null
        visible = false
    }

    /**
     * 单句模式的内容更新（保留给老调用点与 [updateLyrics] 的非三行分支）。
     */
    fun updateText(text: String) {
        if (!visible) return
        tvPrev?.visibility = View.GONE
        tvNext?.visibility = View.GONE
        // 走 showLine 而不是直接赋 text：它负责维护 tag，
        // 否则从单句切回三行时可能因 tag 与内容不一致而漏刷新一次。
        showLine(tvCur, text.ifEmpty { appContext.getString(R.string.desktop_lyrics_ready) })
    }

    /**
     * 按播放进度刷新内容（3.1.5）。
     *
     * 取词规则交给 [DesktopLyricLayoutRules]（纯函数、有单测）：
     * 前奏期提前亮第一句、静态歌词按顺序展示、最后一句没有下一句 ——
     * 这些边界条件放在这里写会变成一坨 if，且没法测。
     *
     * @param lines 歌词行
     * @param trans 行号 → 译文
     * @param posMs 当前播放位置
     */
    fun updateLyrics(lines: List<SubtitleLine>, trans: Map<Int, String>, posMs: Int) {
        if (!visible) return
        // 记住这一份，供 [refreshStyle] 在「切换上下句模式」后原地重排 ——
        // 否则用户勾选/取消勾选后要等下一句歌词才看到变化，看着像没生效。
        lastLines = lines
        lastTrans = trans
        lastPos = posMs
        render(force = false)
    }

    /** 按当前模式把 [lastLines] 铺到三行上。 */
    private fun render(force: Boolean) {
        if (!visible) return
        if (!threeLines()) {
            // 单句模式：与 1.32 完全一致（当前行 + 译文）
            tvPrev?.visibility = View.GONE
            tvNext?.visibility = View.GONE
            val idx = if (lastLines.isEmpty()) -1 else effectiveSingleIndex(lastLines, lastPos)
            val text = if (idx >= 0) {
                DesktopLyricLayoutRules.textAt(lastLines, lastTrans, idx)
            } else {
                null
            }
            if (text.isNullOrEmpty()) {
                showLine(tvCur, appContext.getString(R.string.desktop_lyrics_ready), force)
            } else {
                showLine(tvCur, text, force)
            }
            return
        }
        val b = DesktopLyricLayoutRules.bundleAt(lastLines, lastTrans, lastPos)
        if (b.isEmpty()) {
            // 没什么可显示：收起上下句，当前行给占位文案
            hideLine(tvPrev)
            hideLine(tvNext)
            showLine(tvCur, appContext.getString(R.string.desktop_lyrics_ready), force)
            return
        }
        showLine(tvPrev, b.previous, force)
        showLine(tvCur, b.current, force)
        showLine(tvNext, b.next, force)
    }

    /**
     * 单句模式下的行号。
     *
     * 与三行模式的区别：**前奏期不提前亮第一句**。
     * 单句窗只有一行，提前亮出会让人以为已经开始唱了 —— 那是 1.32 以来的既有行为，
     * 保持不动。
     */
    private fun effectiveSingleIndex(lines: List<SubtitleLine>, posMs: Int): Int {
        if (lines.isEmpty()) return -1
        if (lines[0].startMs < 0) return 0 // 静态歌词：显示第一句
        return SessionLyricsRules.indexAt(lines, posMs)
    }

    /** 收起一行（不占高度，窗口才不会忽高忽低）。 */
    private fun hideLine(tv: TextView?) {
        if (tv == null) return
        if (tv.tag == "" && tv.visibility == View.GONE) return
        tv.visibility = View.GONE
        tv.text = ""
        tv.tag = ""
    }

    /**
     * 设一行内容。
     *
     * @param force true = 忽略「内容没变」的短路，强制重刷（切模式时用）。
     */
    private fun showLine(tv: TextView?, text: String?, force: Boolean = false) {
        if (tv == null) return
        val incoming = text.orEmpty()
        if (incoming.isEmpty()) {
            hideLine(tv)
            return
        }
        // ⚠️ 内容没变就一个字都不动（3.1.5）。
        //
        // 进度回调每 200ms 触发一次，而歌词 5~10 秒才换一行。不做这个判断的话，
        // 每 200ms 都会把 alpha 归零再淡入 —— 用户看到的是整块歌词持续闪烁，
        // 而且每帧都在发动画，桌面歌词又跑在主线程上，代价不小。
        if (!force && tv.tag == incoming) return

        tv.text = incoming
        tv.visibility = View.VISIBLE
        tv.tag = incoming
        // 淡入到**该行的目标透明度**，不能一律 1f。
        //
        // 上下句本来就该是半透明的（[CONTEXT_ALPHA]）。若淡入到 1f，
        // 换行的瞬间三行全都变成不透明，「当前句更突出」的层次就被冲掉了 ——
        // 而且淡入结束后没人再把 alpha 拉回去（applyStyle 只在改设置时调用）。
        val target = lineAlpha(tv)
        if (force) {
            // 切模式/改样式：直接落位，不要动画（否则三行会一起闪一下）
            tv.alpha = target
        } else {
            tv.alpha = 0f
            tv.animate().alpha(target).setDuration(120).start()
        }
    }

    /** 这一行该有的最终透明度：当前句 1f，上下句 [CONTEXT_ALPHA]。 */
    private fun lineAlpha(tv: TextView): Float =
        if (tv === tvCur) 1f else CONTEXT_ALPHA / 255f


    /** 字号/透明度设置变更后刷新样式（悬浮窗已显示时）。 */
    fun refreshStyle() {
        applyStyle()
        applyCenterMode()
        applyLockFlags()
        // 3.1.5：按新模式原地重排。
        //
        // 切换「显示上下句」时字号/色调都变，光刷 applyStyle 不够 ——
        // 单句↔三行的行数与显隐完全不同，必须重走一遍 render。
        // force=true：同一句文字没变也要重刷，否则 tag 短路会让切换看起来没生效。
        if (visible) render(force = true)
    }

    private fun locked(): Boolean = prefs.getBoolean(KEY_LOCKED, false)

    private fun centered(): Boolean = prefs.getBoolean(KEY_CENTER, false)

    /**
     * 居中显示模式（1.32）：窗口水平居中于屏幕，歌词行宽变化时始终居中，
     * 拖动只改纵向位置；横竖屏切换都不会跑出屏幕（横屏 bug 的根源就是
     * 自由模式下记忆的 x 超出了旋转后的屏宽）。
     */
    private fun applyCenterMode() {
        val p = params ?: return
        val container = box ?: return
        val g = if (centered()) {
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        } else {
            Gravity.TOP or Gravity.START
        }
        val x = if (centered()) 0 else prefs.getInt(KEY_X, 0)
        if (p.gravity != g || p.x != x) {
            p.gravity = g
            p.x = x
            try {
                wm?.updateViewLayout(container, p)
            } catch (e: Exception) {
                // 窗口可能已移除
            }
        }
    }

    /**
     * 显示后把窗口夹回屏幕范围内（1.32 横屏 bug 修复）：
     * 竖屏记住的位置在横屏可能超出屏宽，反之亦然；居中模式无横向偏移不需要夹。
     */
    private fun clampIntoScreen() {
        val container = box ?: return
        container.post {
            if (!visible) return@post
            val p = params ?: return@post
            val dm = appContext.resources.displayMetrics
            var nx = p.x
            var ny = p.y
            if (centered()) {
                nx = 0
            } else if (container.width > 0) {
                nx = p.x.coerceIn(0, (dm.widthPixels - container.width).coerceAtLeast(0))
            }
            if (container.height > 0) {
                ny = p.y.coerceIn(0, (dm.heightPixels - container.height).coerceAtLeast(0))
            }
            if (nx != p.x || ny != p.y) {
                p.x = nx
                p.y = ny
                try {
                    wm?.updateViewLayout(container, p)
                } catch (e: Exception) {
                }
                prefs.edit().putInt(KEY_X, nx).putInt(KEY_Y, ny).apply()
            }
        }
    }

    /**
     * 锁定状态同步到窗口触摸属性（1.31）：
     * 锁定时加 FLAG_NOT_TOUCHABLE，手指点在歌词上直接穿透给下层应用；
     * 解锁后恢复可触摸，才能重新拖动定位。
     */
    private fun applyLockFlags() {
        val p = params ?: return
        val container = box ?: return
        val want = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            (if (locked()) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)
        if (p.flags != want) {
            p.flags = want
            try {
                wm?.updateViewLayout(container, p)
            } catch (e: Exception) {
                // 窗口可能已移除
            }
        }
    }

    /**
     * 应用字号/配色/层次。
     *
     * 当前句与上下句必须**分别**设，不能共用一套 —— 三行的层次感全靠
     * 字号差 + 透明度差 + 字重差三个信号叠加；少一个就会糊成一片。
     */
    private fun applyStyle() {
        val alphaLevel = prefs.getInt(KEY_ALPHA, 1)
        val size = sizeSp(prefs.getInt(KEY_SIZE, 0))
        val color = textColor(prefs.getInt(KEY_COLOR, -1))
        val bg = bgColor(alphaLevel)
        box?.setBackgroundColor(bg)

        // 当前句：完整字号、加粗、不透明
        tvCur?.let { tv ->
            tv.setTextSize(size)
            tv.setTextColor(color)
            tv.alpha = 1f
            tv.setTypeface(null, Typeface.BOLD)
            applyShadow(tv, alphaLevel, strong = true)
        }
        // 上下句：缩字号 + 降透明度 + 常规字重
        for (tv in listOfNotNull(tvPrev, tvNext)) {
            tv.setTextSize(size * CONTEXT_SCALE)
            tv.setTextColor(color)
            tv.alpha = CONTEXT_ALPHA / 255f
            tv.setTypeface(null, Typeface.NORMAL)
            applyShadow(tv, alphaLevel, strong = false)
        }
    }

    /**
     * 全透明背景时给文字加淡阴影，保证浅色壁纸上仍可读。
     *
     * 上下句的阴影要更淡：它们本来就半透明，阴影太实会让「次要」的那两行
     * 反而比当前句更扎眼。
     */
    private fun applyShadow(tv: TextView, alphaLevel: Int, strong: Boolean) {
        val d = appContext.resources.displayMetrics.density
        if (alphaLevel >= 3) {
            val radius = if (strong) 4 * d else 3 * d
            val color = if (strong) 0x66000000 else 0x40000000
            tv.setShadowLayer(radius, d, d, color)
        } else {
            // TextView 无 clearShadowLayer，用全零参数清除
            tv.setShadowLayer(0f, 0f, 0f, 0)
        }
    }

    private fun dp(v: Int): Int = (v * appContext.resources.displayMetrics.density).toInt()

    /**
     * 拖动监听：锁定开关关闭时可拖动，松手记忆位置。
     * 居中模式下只允许上下拖（横向始终居中），只记忆 y。
     *
     * 挂在**外层容器**上而不是各 TextView 上：三行模式下若每行各挂一个，
     * 手指从上一行滑到下一行会触发 ACTION_CANCEL，拖动中途断掉。
     */
    @SuppressLint("ClickableViewAccessibility")
    private inner class DragListener(
        private val target: LinearLayout,
        private val p: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (prefs.getBoolean(KEY_LOCKED, false)) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = p.x
                    startY = p.y
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true
                    if (moved) {
                        if (!centered()) p.x = startX + dx
                        p.y = startY + dy
                        wm?.updateViewLayout(target, p)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        prefs.edit()
                            .putInt(KEY_X, if (centered()) 0 else p.x)
                            .putInt(KEY_Y, p.y)
                            .apply()
                    }
                    moved = false
                    return true
                }
            }
            return false
        }
    }
}
