package com.example.subtitleplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Rc2RegressionTest {
    @Test fun chineseSkipsLiveAndFinalTranslationAndKeepsManualHistory() {
        val ctx = RuntimeEnvironment.getApplication()
        val uri = "content://music/1"
        val lines = listOf(SubtitleLine(0, 3000, "OK 123"))
        assertFalse(AsrTranslationPolicy.allowAutomatic(AsrModelSpecs.ZH))
        assertTrue(AsrTranslationPolicy.allowAutomatic(AsrModelSpecs.JA))
        assertTrue(AsrTranslationPolicy.allowAutomatic(AsrModelSpecs.KO))
        val sheet = TranslationVault.open(ctx, uri, lines)
        sheet.edit(0, "手动校对")
        val draft = listOf(LrcLine(0.0, 3.0, "OK 123"))
        AsrTranslationPolicy.saved(ctx, uri, AsrModelSpecs.ZH, draft)
        assertFalse(LyricTranslator.isChinesePrimarily(lines))
        assertTrue(AsrTranslationPolicy.isChineseSource(ctx, uri, lines))
        assertTrue(AsrTranslationPolicy.isChineseSource(ctx, uri, listOf(lines.first().copy(startMs = 500))))
        assertFalse(AsrTranslationPolicy.isChineseSource(ctx, uri + "2", lines))
        assertFalse(AsrTranslationPolicy.isChineseSource(ctx, uri, listOf(lines.first().copy(text = "こんにちは"))))
        assertEquals("手动校对", sheet.view()[0])
        AsrTranslationPolicy.saved(ctx, uri, AsrModelSpecs.JA, draft)
        assertFalse(AsrTranslationPolicy.isChineseSource(ctx, uri, lines))
    }

    @Suppress("DEPRECATION")
    @Test fun statusBarFollowsPhotoOnBothPagesAndRestoresOnReturn() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val host = activity.findViewById<View>(R.id.pageContainer)
        val player = activity.findViewById<View>(R.id.pagePlayer)
        val lyrics = activity.findViewById<View>(R.id.pageLyrics)
        val old = activity.window.statusBarColor
        val top = player.paddingTop
        val lyricTop = lyrics.paddingTop
        val bottom = player.paddingBottom
        activity.getSharedPreferences("player", Context.MODE_PRIVATE).edit().putBoolean("cover_background",true).apply()
        activity.findViewById<View>(R.id.miniPlayer).performClick()
        assertEquals(old, activity.window.statusBarColor)
        val type = MainActivity::class.java
        type.getDeclaredField("currentCoverBmp").apply {
            isAccessible = true
            set(activity, Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888))
        }
        type.getDeclaredMethod("applyPageBackground").apply { isAccessible = true; invoke(activity) }
        assertEquals(Color.TRANSPARENT, activity.window.statusBarColor)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 36, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 52))
            .build()
        repeat(2) { ViewCompat.dispatchApplyWindowInsets(host, insets) }
        assertEquals(top + 36, player.paddingTop)
        assertEquals(bottom + 52, player.paddingBottom)
        activity.findViewById<View>(R.id.btnLyrics).performClick()
        assertEquals(Color.TRANSPARENT, activity.window.statusBarColor)
        assertEquals(lyricTop + 36, lyrics.paddingTop)
        activity.onBackPressed()
        activity.onBackPressed()
        assertEquals(old, activity.window.statusBarColor)
        assertEquals(top, player.paddingTop)
        assertEquals(lyricTop, lyrics.paddingTop)
        assertEquals(bottom, player.paddingBottom)
    }
}
