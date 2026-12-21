package com.example.subtitleplayer

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.hypot

internal fun showBgCropDialog(
    activity: Activity,
    builder: AlertDialog.Builder,
    uri: Uri,
    page: View,
    onSaved: () -> Unit
) {
    val preview = BgCropView(page)
    val progress = ProgressBar(activity)
    val box = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = activity.dp(16f)
        setPadding(pad, pad, pad, 0)
        addView(FrameLayout(activity).apply {
            addView(preview)
            addView(progress, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }, LinearLayout.LayoutParams(-1, -2, 1f))
        addView(TextView(activity).apply {
            setText(R.string.bg_crop_hint)
            setTextColor(activity.getColor(R.color.text_hint))
            gravity = Gravity.CENTER
            setPadding(0, activity.dp(8f), 0, 0)
        })
    }
    val dialog = builder.setTitle(R.string.bg_crop_title)
        .setView(box)
        .setNeutralButton(R.string.bg_crop_reset, null)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.bg_crop_apply, null)
        .show()
    val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    val reset = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
    confirm.isEnabled = false
    reset.isEnabled = false
    reset.setOnClickListener { preview.reset() }
    val resize = View.OnLayoutChangeListener { _, left, top, right, bottom, oldL, oldT, oldR, oldB ->
        if (right - left != oldR - oldL || bottom - top != oldB - oldT) preview.reset()
    }
    page.addOnLayoutChangeListener(resize)
    dialog.setOnDismissListener { page.removeOnLayoutChangeListener(resize) }

    fun active() = !activity.isFinishing && !activity.isDestroyed && dialog.isShowing
    fun failed() {
        dialog.dismiss()
        activity.toast(activity.getString(R.string.bg_failed))
    }

    val context = activity.applicationContext
    Thread {
        val image = BgManager.decode(context, uri)
        activity.runOnUiThread {
            if (!active()) return@runOnUiThread
            if (image == null) return@runOnUiThread failed()
            preview.image = image
            preview.reset()
            progress.visibility = View.GONE
            confirm.isEnabled = true
            reset.isEnabled = true
        }
    }.start()

    confirm.setOnClickListener {
        val image = preview.image ?: return@setOnClickListener
        val crop = preview.crop ?: return@setOnClickListener
        dialog.setCancelable(false)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
        confirm.isEnabled = false
        reset.isEnabled = false
        preview.isEnabled = false
        progress.visibility = View.VISIBLE
        Thread {
            val saved = BgManager.saveCrop(context, image, crop)
            activity.runOnUiThread {
                if (!active()) return@runOnUiThread
                if (!saved) return@runOnUiThread failed()
                dialog.dismiss()
                onSaved()
            }
        }.start()
    }
}

private class BgCropView(private val page: View) : View(page.context) {
    var image: Bitmap? = null
    var crop: BgCrop? = null
        private set
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var zoom = 1f
    private var leftEdge = 0f
    private var topEdge = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f

    fun reset() {
        val bitmap = image ?: return
        val dm = resources.displayMetrics
        crop = BgCrop(bitmap.width, bitmap.height,
            page.width.takeIf { it > 0 } ?: dm.widthPixels,
            page.height.takeIf { it > 0 } ?: dm.heightPixels)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val dm = resources.displayMetrics
        setMeasuredDimension(resolveSize(dm.widthPixels, widthMeasureSpec),
            resolveSize((dm.heightPixels * 0.55f).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val frame = crop ?: return
        val bitmap = image ?: return
        zoom = minOf(width.toFloat() / frame.width, height.toFloat() / frame.height)
        leftEdge = (width - frame.width * zoom) / 2f
        topEdge = (height - frame.height * zoom) / 2f
        canvas.save()
        canvas.translate(leftEdge, topEdge)
        canvas.scale(zoom, zoom)
        frame.draw(canvas, bitmap, matrix, paint)
        canvas.restore()
    }

    // 增减手指时只更新基准点，避免从双指切回单指时画面跳动。
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val frame = crop ?: return false
        if (!isEnabled || zoom <= 0f) return false
        val action = event.actionMasked
        val up = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val first = if (up == 0) 1 else 0
        val second = if (up == 0 || up == 1) 2 else 1
        var x = event.getX(first)
        var y = event.getY(first)
        var span = 0f
        if (second < event.pointerCount) {
            val dx = event.getX(second) - x
            val dy = event.getY(second) - y
            span = hypot(dx, dy)
            x += dx / 2f
            y += dy / 2f
        }
        if (action == MotionEvent.ACTION_MOVE) {
            val factor = if (lastSpan > 1f && span > 1f) span / lastSpan else 1f
            frame.transform(factor, (lastX - leftEdge) / zoom, (lastY - topEdge) / zoom,
                (x - lastX) / zoom, (y - lastY) / zoom)
            invalidate()
        }
        lastX = x
        lastY = y
        lastSpan = span
        return true
    }
}
