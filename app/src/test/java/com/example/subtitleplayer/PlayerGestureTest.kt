package com.example.subtitleplayer

import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerGestureTest {
    private val context = RuntimeEnvironment.getApplication()
    private val host = FrameLayout(context)
    private val player = SwipeFrameLayout(context)
    private val lyrics = SwipeFrameLayout(context)
    private val slide = PlayerPageSlide(player, lyrics)
    private val events = mutableListOf<Int>()
    private var commit: Boolean? = null

    init {
        host.addView(player)
        host.addView(lyrics)
        player.addView(View(context).apply {
            setOnTouchListener { _, event -> events.add(event.actionMasked); true }
        }, 360, 640)
        player.onVerticalSwipe = {}
        player.onDrag = slide::drag
        lyrics.swipeLeft = false
        lyrics.onDrag = slide::drag
        player.onRelease = { commit = it }
        lyrics.onRelease = { commit = it }
        host.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        host.layout(0, 0, 360, 640)
        lyrics.visibility = View.GONE
    }

    private fun SwipeFrameLayout.touch(action: Int, x: Float, y: Float = 100f) {
        val event = MotionEvent.obtain(0L, 10L, action, x, y, 0)
        dispatchTouchEvent(event)
        event.recycle()
    }

    @Test fun swipeCancelsCoverAndKeepsPagesAdjacentInBothDirections() {
        player.touch(MotionEvent.ACTION_DOWN, 300f)
        player.touch(MotionEvent.ACTION_MOVE, 180f)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), events)
        assertEquals(-120f, player.translationX, 0f)
        assertEquals(240f, lyrics.translationX, 0f)
        assertEquals(View.VISIBLE, lyrics.visibility)
        player.touch(MotionEvent.ACTION_UP, 180f)
        assertEquals(true, commit)
        slide.drag(-240f)
        slide.settle(toLyrics = true)
        assertEquals(View.GONE, player.visibility)
        lyrics.touch(MotionEvent.ACTION_DOWN, 50f)
        lyrics.touch(MotionEvent.ACTION_MOVE, 150f)
        assertEquals(100f, lyrics.translationX, 0f)
        assertEquals(-260f, player.translationX, 0f)
        lyrics.touch(MotionEvent.ACTION_CANCEL, 150f)
        assertEquals(false, commit)
    }

    @Test fun shortDragCancelsLongPressWithoutTurningPage() {
        player.touch(MotionEvent.ACTION_DOWN, 200f)
        player.touch(MotionEvent.ACTION_MOVE, 170f)
        player.touch(MotionEvent.ACTION_UP, 170f)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), events)
        assertEquals(false, commit)
    }

    @Test fun controlsReceiveTheWholeGesture() {
        player.allowSwipeAt = { it < 400 }
        player.touch(MotionEvent.ACTION_DOWN, 250f, 500f)
        player.touch(MotionEvent.ACTION_MOVE, 50f, 500f)
        player.touch(MotionEvent.ACTION_UP, 50f, 500f)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), events)
        assertNull(commit)
    }
}
