package com.example.subtitleplayer

import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** 图片铺到状态栏后方，控件仍在安全区内。离开播放/歌词页后恢复主题和系统布局。 */
@Suppress("DEPRECATION")
internal class PlayerSystemBars(
    private val window: Window, private val host: View, player: View, lyrics: View
) {
    private val pages = listOf(player, lyrics).associateWith {
        Insets.of(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom)
    }
    private val originalStatusColor = window.statusBarColor
    private val originalContrast = Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced
    private var extended = false

    init {
        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
            if (extended) applyInsets(insets)
            insets
        }
    }

    private fun applyInsets(insets: WindowInsetsCompat?) {
        val safe = insets?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ) ?: Insets.NONE
        for ((page, base) in pages) {
            page.setPadding(base.left + safe.left, base.top + safe.top,
                base.right + safe.right, base.bottom + safe.bottom)
        }
    }

    fun update(page: Page, hasBackground: Boolean, night: Boolean) {
        val showImage = hasBackground && (page == Page.PLAYER || page == Page.LYRICS)
        if (extended != showImage) {
            extended = showImage
            WindowCompat.setDecorFitsSystemWindows(window, !showImage)
            if (Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = !showImage && originalContrast
            }
            window.statusBarColor = if (showImage) Color.TRANSPARENT else originalStatusColor
            applyInsets(if (showImage) ViewCompat.getRootWindowInsets(host) else null)
            ViewCompat.requestApplyInsets(host)
        }
        WindowCompat.getInsetsController(window, host).apply {
            isAppearanceLightStatusBars = !showImage && !night
            isAppearanceLightNavigationBars = !night
        }
    }
}
