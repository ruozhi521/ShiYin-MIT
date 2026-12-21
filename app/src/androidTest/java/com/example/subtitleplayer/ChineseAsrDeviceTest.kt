package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 可选端到端测试。向独立模拟器推送配套模型和 test_wavs/0.wav 到 files/asr_model/zh/。 */
@RunWith(AndroidJUnit4::class)
class ChineseAsrDeviceTest {
    @Test fun transcribeToChineseLrc() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val spec = AsrModelSpecs.ZH
        val dir = SpeechRecManager.dirFor(context, spec)
        val audio = File(dir, "0.wav")
        assumeTrue(audio.isFile)
        assertTrue(SpeechRecManager.missingFiles(context, spec).toString(),
            SpeechRecManager.isModelReady(context, spec))
        for (part in spec.files.take(3)) {
            val file = part.candidates.map { File(dir, it) }.first { it.isFile }
            assertTrue(file.name, ChineseAsrFiles.matches(file.name, file))
        }
        val ja = File(SpeechRecManager.dirFor(context, AsrModelSpecs.JA), "tokens.txt")
        if (ja.isFile) {
            assertTrue(AsrVocabulary.matches("ja", ja.name, ja))
            assertFalse(AsrVocabulary.matches("zh", ja.name, ja))
        }
        val prefs = context.getSharedPreferences("player", Context.MODE_PRIVATE)
        val key = SpeechRecManager.KEY_ASR_MODEL_ID
        val prev = prefs.getString(key, null)
        val done = CountDownLatch(1)
        var error: String? = null
        var text = ""
        var draft: String? = null
        try {
            prefs.edit().putString(key, spec.id).commit()
            SpeechRecManager.transcribe(context, Uri.fromFile(audio), emptyList(), null,
                { _, _ -> }, { _, _, _ -> }, { false }) { ok, message, name, lines ->
                if (!ok) error = message ?: "识别失败"
                text = lines.orEmpty().joinToString("") { it.text }
                draft = name
                done.countDown()
            }
            assertTrue(done.await(90, TimeUnit.SECONDS))
            assertNull(error)
            android.util.Log.i("ShiYinZhTest", text)
            assertTrue(text, text.count { it in '一'..'龥' } >= 3)
            assertFalse(text, Regex("[ぁ-ヿ▁�]|<0x").containsMatchIn(text))
            val file = LyricStore(context, Uri.fromFile(audio), emptyList()).files.history()
                .first { it.name == draft }
            val lrc = file.readText()
            assertTrue(lrc.startsWith("["))
            assertEquals(text, SubtitleParser.parse(lrc).joinToString("") { it.text })
        } finally {
            prefs.edit().putString(key, prev).commit()
        }
    }
}
