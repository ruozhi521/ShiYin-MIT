package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BgCropTest {
    @Test
    fun `横图铺满竖屏 初始居中且缩放焦点跟随手指`() {
        val crop = BgCrop(400, 200, 100, 200)
        assertEquals(-150f, crop.x, 0.001f)
        assertEquals(0f, crop.y, 0.001f)
        crop.transform(2f, 30f, 60f, 10f, -5f)
        assertEquals(2f, crop.scale, 0.001f)
        assertEquals(40f, crop.x + 180f * crop.scale, 0.001f)
        assertEquals(55f, crop.y + 60f * crop.scale, 0.001f)
    }

    @Test
    fun `极端缩放和平移都不露白`() {
        val crop = BgCrop(100, 200, 200, 100)
        crop.transform(100f, 0f, 0f, -10000f, -10000f)
        assertEquals(10f, crop.scale, 0.001f)
        assertEquals(-800f, crop.x, 0.001f)
        assertEquals(-1900f, crop.y, 0.001f)
        crop.transform(0.001f, 0f, 0f, 10000f, 10000f)
        assertEquals(2f, crop.scale, 0.001f)
        assertEquals(0f, crop.x, 0.001f)
        assertEquals(0f, crop.y, 0.001f)
    }

    @Test
    fun `输出限制长边并保持页面比例`() {
        val crop = BgCrop(4000, 3000, 2160, 3840)
        assertEquals(1152, crop.width)
        assertEquals(2048, crop.height)
        assertTrue(crop.scale * 4000 >= crop.width)
        assertTrue(crop.scale * 3000 >= crop.height)
    }

    @Test
    fun `采样兼顾像素总量和全景长边且不会溢出`() {
        assertEquals(1, BgManager.sampleSize(1080, 2400))
        assertEquals(2, BgManager.sampleSize(4000, 3000))
        assertEquals(8, BgManager.sampleSize(24000, 240))
        assertEquals(8, BgManager.sampleSize(240, 24000))
        assertEquals(1048576, BgManager.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE))
    }
}
