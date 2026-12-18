package com.example.subtitleplayer

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.Looper
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class TranslationManagerDialogTest {
    private fun next(previous: AlertDialog): AlertDialog {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            if (dialog != previous && dialog.isShowing) return dialog
            Thread.sleep(10)
        }
        error("Timed out waiting for dialog")
    }

    @Test fun selectAllReviewAndRestoreExternalSubtitles() {
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        val id = UUID.randomUUID()
        val songs = listOf("a", "b").map { Song("track", Uri.parse("content://test/$id/$it.mp3"), it) }
        val data = JSONObject()
        val refs = songs.associate { song ->
            data.put(song.uri.toString(), JSONObject().put("0", "海浪"))
            val file = File(host.filesDir, song.folder + ".lrc")
            file.writeText("[00:01.00]波の音")
            song.folder + "/track" to LyricRef("track.lrc", Uri.fromFile(file), song.folder)
        }
        val old = File(host.filesDir, "translations.json")
        old.writeText(data.toString())
        var refreshed = false
        val dialog = TranslationManagerDialog(host, { AlertDialog.Builder(host) }) { refreshed = true }
        dialog.show(MusicLibrary(emptyList(), songs, refs), "AI")
        val picker = next(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(2, picker.listView.count)
        val submit = picker.getButton(AlertDialog.BUTTON_POSITIVE)
        val all = picker.getButton(AlertDialog.BUTTON_NEUTRAL)
        assertFalse(submit.isEnabled)
        all.performClick()
        assertEquals(2, picker.listView.checkedItemCount)
        all.performClick()
        assertFalse(submit.isEnabled)
        all.performClick()
        submit.performClick()
        val confirm = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals("确认补入", confirm.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertFalse(refreshed)
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        repeat(300) {
            if (!refreshed) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        assertTrue(refreshed)
        for (song in songs) {
            val lines = PlaybackLyrics(host).load(song, refs)!!.first
            assertEquals("海浪", TranslationVault.open(host, song.uri.toString(), lines).view()[0])
        }
        assertEquals(data.toString(), old.readText())
        dialog.close()
    }
}
