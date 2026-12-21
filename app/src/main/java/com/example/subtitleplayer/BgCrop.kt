package com.example.subtitleplayer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.roundToInt

/** 手势换算到输出像素坐标，预览和保存共用同一构图。 */
internal class BgCrop(private val srcW: Int, private val srcH: Int, pageW: Int, pageH: Int) {
    private val ratio = minOf(1f, 2048f / maxOf(pageW, pageH))
    val width = (pageW * ratio).roundToInt().coerceAtLeast(1)
    val height = (pageH * ratio).roundToInt().coerceAtLeast(1)
    private val fit = BgManager.coverFitParams(srcW, srcH, width, height)
    var scale = fit[0]
        private set
    var x = fit[1]
        private set
    var y = fit[2]
        private set

    fun transform(factor: Float, focusX: Float, focusY: Float, dx: Float, dy: Float) {
        val next = (scale * factor).coerceIn(fit[0], fit[0] * 5f)
        val zoom = next / scale
        x = (focusX + (x - focusX) * zoom + dx).coerceIn(minOf(0f, width - srcW * next), 0f)
        y = (focusY + (y - focusY) * zoom + dy).coerceIn(minOf(0f, height - srcH * next), 0f)
        scale = next
    }

    fun draw(canvas: Canvas, bitmap: Bitmap, matrix: Matrix = Matrix(),
             paint: Paint = Paint(Paint.FILTER_BITMAP_FLAG)) {
        matrix.setScale(scale, scale)
        matrix.postTranslate(x, y)
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(bitmap, matrix, paint)
        canvas.restore()
    }
}
