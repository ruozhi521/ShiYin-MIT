package com.example.subtitleplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.view.View
import java.io.File
import java.lang.ref.WeakReference

/** 自定义背景图及封面均按实际页面尺寸等比铺满，分别叠加 60% 和 70% 黑色遮罩。 */
object BgManager {

    // 两页的 Drawable 各自持有 bounds，共享位图。切换封面后允许回收。
    @Volatile private var cached: WeakReference<Bitmap>? = null

    private fun bgFile(c: Context): File = File(c.filesDir, "bg.jpg")

    fun bgUri(c: Context): Uri? {
        val f = bgFile(c)
        return if (f.exists()) Uri.fromFile(f) else null
    }

    /** 在工作线程生成独立副本。只在编码和关闭文件都成功后替换旧图。 */
    internal fun saveCrop(c: Context, src: Bitmap, crop: BgCrop): Boolean {
        var temp: File? = null
        return try {
            val file = File.createTempFile("bg-", ".tmp", c.filesDir)
            temp = file
            val result = Bitmap.createBitmap(crop.width, crop.height, Bitmap.Config.ARGB_8888)
            crop.draw(Canvas(result), src)
            file.outputStream().use { if (!result.compress(Bitmap.CompressFormat.JPEG, 95, it)) return false }
            if (!file.renameTo(bgFile(c))) return false
            cached = WeakReference(result)
            true
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        } finally {
            temp?.delete()
        }
    }

    fun clearBg(c: Context) {
        bgFile(c).delete()
        cached = null
    }

    fun apply(view: View, uri: Uri?) {
        if (uri == null) {
            view.background = null
            return
        }
        val bmp = cached?.get() ?: decode(view.context, uri)?.also { cached = WeakReference(it) }
        view.background = bmp?.let { CoverBackgroundDrawable(it, 0x99000000.toInt()) }
    }

    /** 封面背景遮罩透明度：70% 黑（深色底 + 浅色文字，任意封面上歌词都可读）。 */
    private const val COVER_DIM = 0xB3000000.toInt()

    /**
     * 生成封面背景 Drawable（2.12.1）：封面等比铺满裁剪 + 深色遮罩。
     * 与 [apply] 共用等比裁剪逻辑，封面使用更深的遮罩。
     * 裁剪矩阵在 Drawable 内部按实际 bounds 实时算：切页、旋转、软键盘
     * 引起的尺寸变化都不用重新生成 drawable，也不占额外位图内存。
     */
    fun coverDrawable(cover: Bitmap): Drawable = CoverBackgroundDrawable(cover)

    /**
     * 封面铺满裁剪参数（纯函数，便于 JVM 单测）。
     * @return FloatArray[scale, dx, dy]——先按 scale 等比缩放，再平移 (dx, dy)。
     *   scale 取 max 保证两个方向都盖满目标区（多余部分裁掉，绝不出现留白或拉伸变形）。
     */
    fun coverFitParams(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int
    ): FloatArray {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) {
            return floatArrayOf(1f, 0f, 0f)
        }
        val scale = maxOf(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        return floatArrayOf(
            scale,
            (dstW - srcW * scale) / 2f,
            (dstH - srcH * scale) / 2f
        )
    }

    private class CoverBackgroundDrawable(
        private val cover: Bitmap,
        private val dim: Int = COVER_DIM
    ) : Drawable() {

        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dimPaint = Paint().apply { color = dim }
        private val matrix = Matrix()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            if (cover.isRecycled || cover.width <= 0 || cover.height <= 0) return
            val p = coverFitParams(cover.width, cover.height, b.width(), b.height())
            matrix.setScale(p[0], p[0])
            matrix.postTranslate(b.left + p[1], b.top + p[2])
            canvas.save()
            canvas.clipRect(b)
            canvas.drawBitmap(cover, matrix, bitmapPaint)
            canvas.restore()
            canvas.drawRect(b, dimPaint)
        }

        override fun setAlpha(alpha: Int) {
            bitmapPaint.alpha = alpha
            dimPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bitmapPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    /** 限制总像素和长边，避免超宽图因短边达不到目标而按原尺寸解码。 */
    internal fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (true) {
            val w = (width - 1) / sample + 1
            val h = (height - 1) / sample + 1
            if (maxOf(w, h) <= 4096 && w.toLong() * h <= 4_194_304L) return sample
            sample *= 2
        }
    }

    internal fun decode(c: Context, uri: Uri): Bitmap? {
        return try {
            val resolver = c.contentResolver
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight)
            opts.inJustDecodeBounds = false
            opts.inPreferredConfig = Bitmap.Config.RGB_565
            val orientation = try {
                resolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }
            } catch (_: Exception) {
                null // 不含 EXIF 或系统无法解析的格式仍可作为普通图片读取
            }
            val image = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            val transform = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    transform.setRotate(90f)
                    transform.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    transform.setRotate(-90f)
                    transform.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(-90f)
                else -> return image
            }
            Bitmap.createBitmap(image, 0, 0, image.width, image.height, transform, true)
                .also { if (it !== image) image.recycle() }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}
