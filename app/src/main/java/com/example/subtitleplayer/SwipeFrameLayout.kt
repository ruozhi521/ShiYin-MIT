package com.example.subtitleplayer

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.abs

/** 播放页和歌词页。横滑时布局自身也会移动，用屏幕坐标计算手指位移。 */
class SwipeFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var isCurrentPage: () -> Boolean = { true }
    var allowSwipeAt: (Float) -> Boolean = { true }
    var swipeLeft = true
    var onDrag: ((Float) -> Unit)? = null
    var onRelease: ((Boolean) -> Unit)? = null
    var onVerticalSwipe: ((Int) -> Unit)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var tracking = false
    private var captured = false
    private var dragging = false

    private fun cancelChildren(ev: MotionEvent) {
        if (captured) return
        captured = true
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!isCurrentPage()) return false
            startX = ev.rawX
            startY = ev.rawY
            lastX = startX
            tracking = allowSwipeAt(ev.y)
            dragging = false
            captured = false
            super.dispatchTouchEvent(ev)
            return true
        }
        if (tracking && !isCurrentPage()) {
            cancelChildren(ev)
            tracking = false
        }
        if (tracking) {
            val dx = ev.rawX - startX
            val dy = ev.rawY - startY
            val distance = if (swipeLeft) -dx else dx
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && dx * dx + dy * dy > slop * slop) {
                        // 播放页一旦移出触摸容差就撤销子控件长按，包括斜滑和反向滑动。
                        if (onVerticalSwipe != null) cancelChildren(ev)
                        if (distance >= abs(dy) * 2 && distance > slop) {
                            cancelChildren(ev)
                            dragging = true
                        } else if (abs(dy) >= abs(dx) * 2) {
                            if (onVerticalSwipe == null) {
                                tracking = false // 歌词列表自行滚动
                            } else if (abs(dy) >= maxOf(60, slop * 2)) {
                                tracking = false
                                onVerticalSwipe?.invoke(if (dy < 0) 1 else -1)
                            }
                        }
                    }
                    if (dragging) {
                        onDrag?.invoke(ev.rawX - lastX)
                        lastX = ev.rawX
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    tracking = false
                    if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) cancelChildren(ev)
                    if (dragging) {
                        val threshold = minOf(width * 0.22f, 72 * resources.displayMetrics.density)
                        onRelease?.invoke(ev.actionMasked == MotionEvent.ACTION_UP && distance >= threshold)
                    }
                }
            }
        }
        return captured || super.dispatchTouchEvent(ev)
    }
}
