package com.example.subtitleplayer

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.example.subtitleplayer.AsrEnhance.VadSource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog

/**
 * 真机补测路径：设置 → 工具与数据 → 歌词识别 → 识别语言 → 音频增强。
 * 1. 关闭 VAD，导入有效 ONNX，确认成功提示、导入版当前、开关仍关。
 * 2. 下载默认版，确认仍选导入版。切到下载版，重启后确认标记，再导入坏文件或取消。
 *    选择与两份文件均应保留。重新导入有效模型，应自动切回导入版。
 * 3. 开启 VAD，识别长音频，期间从同一路径进入应提示忙；结束后切换并再次识别。
 *    设置 → 工具与数据 → 导出运行日志，两次 VAD selected 分别为 IMPORTED 和 DOWNLOADED。
 * 4. 删除全部增强模型，先取消再确认。两份 VAD 和降噪才一起消失，开关偏好不变。
 */
@RunWith(RobolectricTestRunner::class)
class VadSelectionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val player get() = app.getSharedPreferences("player", Context.MODE_PRIVATE)
    private val enhance get() = app.getSharedPreferences("asr_enhance", Context.MODE_PRIVATE)
    private val dir get() = AsrEnhance.enhanceDir(app)
    private val downloaded get() = File(dir, "silero_vad.onnx")
    private val imported get() = File(dir, "silero_vad_imported.onnx")
    private val dialog get() = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())

    @Before fun reset() {
        dir.deleteRecursively()
        enhance.edit().clear().apply()
        player.edit().putBoolean(SpeechRecManager.KEY_ASR_VAD, false).apply()
    }

    @Test fun fallbackIsPersistedAndRestoringAFileDoesNotSwitchBack() {
        imported.writeBytes(ByteArray(600000))
        downloaded.writeBytes(ByteArray(1000000))
        assertEquals(imported, AsrEnhance.vadModelFile(app))
        assertTrue(AsrEnhance.chooseVad(app, VadSource.DOWNLOADED))
        assertEquals("DOWNLOADED", enhance.getString("vad_source", null))
        assertEquals(downloaded, AsrEnhance.vadModelFile(app))
        downloaded.writeBytes(byteArrayOf(1))
        assertEquals(imported, AsrEnhance.vadModelFile(app))
        assertFalse(AsrEnhance.chooseVad(app, VadSource.DOWNLOADED))
        assertEquals("IMPORTED", enhance.getString("vad_source", null))
        downloaded.writeBytes(ByteArray(1000000))
        assertEquals(imported, AsrEnhance.vadModelFile(app))
        assertTrue(imported.delete())
        assertEquals(downloaded, AsrEnhance.vadModelFile(app))
        assertTrue(downloaded.delete())
        assertNull(AsrEnhance.vadModelFile(app))
        assertFalse(enhance.contains("vad_source"))
    }

    @Test fun failedImportPreservesBothFilesAndSelection() {
        val original = ByteArray(600000) { 7 }
        imported.writeBytes(original)
        downloaded.writeBytes(ByteArray(1000000))
        assertTrue(AsrEnhance.chooseVad(app, VadSource.DOWNLOADED))
        val invalid = File(app.cacheDir, "bad-vad.onnx").apply { writeBytes(byteArrayOf(1)) }
        val done = CountDownLatch(1)
        var error: String? = null
        AsrEnhance.importVad(app, Uri.fromFile(invalid)) {
            error = it
            done.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNotNull(error)
        assertArrayEquals(original, imported.readBytes())
        assertEquals(downloaded, AsrEnhance.vadModelFile(app))
        assertFalse(player.getBoolean(SpeechRecManager.KEY_ASR_VAD, true))
    }

    private fun labels(): List<String> {
        val adapter = checkNotNull(dialog.listView).adapter
        return List(adapter.count) { adapter.getItem(it).toString() }
    }

    private fun clickRow(text: String) {
        val i = labels().indexOfFirst { it.contains(text) }
        assertTrue("找不到 $text，菜单为 ${labels()}", i >= 0)
        val list = checkNotNull(dialog.listView)
        list.performItemClick(TextView(list.context), i, list.adapter.getItemId(i))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openMenu(activity: MainActivity) {
        activity.findViewById<View>(R.id.btnSettings).performClick()
        val settings = checkNotNull(activity.settingsDialog)
        checkNotNull(settings.findViewById<View>(R.id.rowGroup5)).performClick()
        checkNotNull(settings.findViewById<View>(R.id.btnAsrEntry)).performClick()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        clickRow("音频增强")
    }

    @Test fun menuSwitchesBothWaysWithoutChangingSwitchOrDeletingFiles() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        imported.writeBytes(ByteArray(600000))
        openMenu(activity)
        assertTrue(labels().any { it.contains("导入版（当前）") })
        assertTrue(labels().contains("下载默认版 Silero VAD"))
        dialog.dismiss()
        downloaded.writeBytes(ByteArray(1000000))
        openMenu(activity)
        clickRow("下载版")
        assertTrue(labels().single { it.contains("当前") }.contains("下载版"))
        assertEquals(downloaded, AsrEnhance.vadModelFile(app))
        assertFalse(player.getBoolean(SpeechRecManager.KEY_ASR_VAD, true))
        clickRow("跳过纯音乐段")
        clickRow("导入版")
        assertTrue(labels().single { it.contains("当前") }.contains("导入版"))
        assertTrue(player.getBoolean(SpeechRecManager.KEY_ASR_VAD, false))
        clickRow("删除全部增强模型")
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(downloaded.isFile && imported.isFile)
        assertEquals(imported, AsrEnhance.vadModelFile(app))
        val denoise = File(dir, "gtcrn_simple.onnx").apply { writeBytes(ByteArray(200000)) }
        openMenu(activity)
        clickRow("删除全部增强模型")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(downloaded.exists() || imported.exists() || denoise.exists())
        assertFalse(enhance.contains("vad_source"))
        assertTrue(player.getBoolean(SpeechRecManager.KEY_ASR_VAD, false))
    }

    @Test fun singleDownloadOffersImportAndStaleMenuCannotSwitchDuringRecognition() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        downloaded.writeBytes(ByteArray(1000000))
        openMenu(activity)
        assertTrue(labels().contains("导入 Silero VAD"))
        assertTrue(labels().any { it.contains("下载版（当前）") })
        dialog.dismiss()
        imported.writeBytes(ByteArray(600000))
        openMenu(activity)
        val busy = MainActivity::class.java.getDeclaredField("asrRunning").apply { isAccessible = true }
        busy.setBoolean(activity, true)
        try {
            clickRow("导入版")
            assertEquals(downloaded, AsrEnhance.vadModelFile(app))
        } finally {
            busy.setBoolean(activity, false)
        }
    }
}
