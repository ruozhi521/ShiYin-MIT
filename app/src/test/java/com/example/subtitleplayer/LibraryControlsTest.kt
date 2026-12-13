package com.example.subtitleplayer

import android.app.AlertDialog
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "zh-rCN-w360dp-h640dp-port-mdpi")
class LibraryControlsTest {
    private val prefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("player", Context.MODE_PRIVATE)
    private val forest = "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FForest"
    private val ocean = "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOcean"

    private fun openSettings(activity: MainActivity): AlertDialog {
        activity.findViewById<View>(R.id.btnSettings).performClick()
        val settings = checkNotNull(activity.settingsDialog)
        checkNotNull(settings.findViewById<View>(R.id.rowGroup0)).performClick()
        return settings
    }

    private fun answer(which: Int) {
        ShadowAlertDialog.getLatestAlertDialog().getButton(which).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `两处排序入口均显示上次选择且触控区足够大`() {
        prefs.edit().putString("playlist_sort", "modified").putBoolean("lib_seg_row", false).apply()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        for (id in listOf(R.id.btnPlaylistSort, R.id.btnSortInline)) {
            val button = activity.findViewById<TextView>(id)
            assertTrue(button.text.contains(activity.getString(R.string.sort_modified)))
            val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            button.measure(free, free)
            assertTrue(button.measuredWidth >= 48 && button.measuredHeight >= 48)
            assertTrue(button.hasOnClickListeners())
        }
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnSortInline).visibility)
    }

    @Test
    fun `长按不清库 全部移除可取消 确认后清理新旧目录记录`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val roots = "$forest,$ocean"
        prefs.edit().putString("tree_uris", roots).putString("tree_uri", forest).apply()
        val settings = openSettings(activity)
        checkNotNull(settings.findViewById<View>(R.id.btnChangeFolder)).performLongClick()
        val manager = ShadowAlertDialog.getLatestAlertDialog()
        val clear = manager.getButton(AlertDialog.BUTTON_NEUTRAL)
        clear.performClick()
        assertEquals(roots, prefs.getString("tree_uris", null))
        answer(AlertDialog.BUTTON_NEGATIVE)
        assertEquals(roots, prefs.getString("tree_uris", null))
        assertTrue(manager.isShowing)
        clear.performClick()
        answer(AlertDialog.BUTTON_POSITIVE)
        assertFalse(prefs.contains("tree_uris"))
        assertFalse(prefs.contains("tree_uri"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.libraryEmptyGuide).visibility)
    }

    @Test
    fun `管理入口可逐项移除且保留其他目录`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        prefs.edit().putString("tree_uris", "$forest,$ocean").apply()
        checkNotNull(openSettings(activity).findViewById<View>(R.id.btnManageFolders)).performClick()
        val manager = ShadowAlertDialog.getLatestAlertDialog()
        val path = checkNotNull(manager.findViewById<TextView>(R.id.txtScanFolderPath))
        assertTrue(path.text.contains("Music/Forest"))
        checkNotNull(manager.findViewById<View>(R.id.btnRemoveScanFolder)).performClick()
        answer(AlertDialog.BUTTON_POSITIVE)
        assertEquals(ocean, prefs.getString("tree_uris", null))
    }

    @Test
    fun `确认时扫描或缓存加载已开始则保留目录`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        prefs.edit().putString("tree_uri", forest).apply()
        checkNotNull(openSettings(activity).findViewById<View>(R.id.btnManageFolders)).performClick()
        val manager = ShadowAlertDialog.getLatestAlertDialog()
        for (name in listOf("scanning", "cacheLoading", "artistLoading")) {
            manager.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            val busy = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
            busy.setBoolean(activity, true)
            answer(AlertDialog.BUTTON_POSITIVE)
            assertEquals(forest, prefs.getString("tree_uri", null))
            assertTrue(manager.isShowing)
            busy.setBoolean(activity, false)
        }
    }
}
