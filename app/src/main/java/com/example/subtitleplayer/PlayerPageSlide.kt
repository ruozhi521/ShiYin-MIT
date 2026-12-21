package com.example.subtitleplayer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/** 两页共用一个位移，拖动、松手、反向切换时始终首尾相接。 */
internal class PlayerPageSlide(private val player: View, private val lyrics: View) {
    private var animator: ValueAnimator? = null

    private val width: Int get() = (player.parent as View).width

    private fun stopAnimation() {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
    }

    private fun prepare(): Float {
        stopAnimation()
        val x = if (player.visibility == View.VISIBLE) player.translationX else -width.toFloat()
        for (v in arrayOf(player, lyrics)) {
            v.animate().cancel()
            v.alpha = 1f
            v.visibility = View.VISIBLE
        }
        return x
    }

    private fun position(x: Float) {
        val offset = x.roundToInt().coerceIn(-width, 0)
        player.translationX = offset.toFloat()
        lyrics.translationX = (offset + width).toFloat()
    }

    fun drag(delta: Float) {
        val x = if (animator != null || player.visibility != View.VISIBLE ||
            lyrics.visibility != View.VISIBLE) prepare() else player.translationX
        position(x + delta)
    }

    fun settle(toLyrics: Boolean) {
        val from = prepare()
        val to = if (toLyrics) -width.toFloat() else 0f
        fun finish() {
            (if (toLyrics) player else lyrics).visibility = View.GONE
            player.translationX = 0f
            lyrics.translationX = 0f
            animator = null
        }
        if (width == 0 || from == to) {
            finish()
            return
        }
        position(from)
        animator = ValueAnimator.ofFloat(from, to).apply {
            duration = (260 * abs(to - from) / width).toLong().coerceIn(100L, 260L)
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { position(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finish()
            })
        }
        animator?.start()
    }

    fun reset() {
        stopAnimation()
        player.translationX = 0f
        lyrics.translationX = 0f
    }
}
