package com.example.subtitleplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 仅在独立测试设备指定 -e shiyinFixture true 并预置中、日模型时运行。 */
@RunWith(AndroidJUnit4::class)
class PlayerRcDeviceTest {
    private val type = MainActivity::class.java
    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun method(name: String, vararg args: Class<*>) =
        type.getDeclaredMethod(name, *args).apply { isAccessible = true }

    @Test fun chineseRecognitionWithTranslationInstalledAndPhotoLayout() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shiyinFixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val model = SpeechRecManager.dirFor(ctx, AsrModelSpecs.ZH)
        assertTrue(SpeechRecManager.isModelReady(ctx, AsrModelSpecs.ZH))
        assertTrue(MtModelManager.isModelReady(ctx))
        val wav = File.createTempFile("rc-audio-", ".wav", ctx.cacheDir)
        File(model, "0.wav").copyTo(wav, overwrite = true)
        val audio = Uri.fromFile(wav)
        val song = Song("拾音测试", audio, "中文")
        val prefs = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
        val keys = listOf("lib_layout", "cover_background", "asr_model_id", "trans_provider",
            "auto_translate", "immersion_enabled")
        val previous = prefs.all.filterKeys { it in keys }
        prefs.edit().putString("lib_layout","tree").putBoolean("cover_background",true)
            .putString("asr_model_id","zh").putString("trans_provider","local")
            .putBoolean("auto_translate",true).putBoolean("immersion_enabled",false).commit()
        fun capture(name: String): Bitmap {
            Thread.sleep(600)
            instrumentation.waitForIdleSync()
            val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            File(ctx.cacheDir,"$name.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            return image
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()
                Thread.sleep(600)
                var generation = -1L
                scenario.onActivity { activity ->
                    val songs = listOf(song, song.copy(folder="原声/Disc 1", uri=Uri.parse("content://test/2")))
                    field("library").set(activity, MusicLibrary(
                        songs.map { Playlist(it.folder, listOf(it)) }, songs, emptyMap()))
                    method("selectModule", String::class.java).invoke(activity,"library")
                    method("applyLibLayout").invoke(activity)
                }
                capture("tree")
                scenario.onActivity { activity ->
                    val cover = Bitmap.createBitmap(400,400,Bitmap.Config.ARGB_8888)
                    cover.eraseColor(Color.rgb(120,175,222))
                    field("currentCoverBmp").set(activity, cover)
                    field("lastSong").set(activity, song)
                    activity.findViewById<TextView>(R.id.txtPlayerTitle).text = song.title
                    method("applyPageBackground").invoke(activity)
                    activity.findViewById<View>(R.id.miniPlayer).performClick()
                    generation = field("translationGeneration").getLong(activity)
                }
                for (name in listOf("player","lyrics")) {
                    if (name == "lyrics") scenario.onActivity {
                        it.findViewById<View>(R.id.btnLyrics).performClick()
                    }
                    val image = capture(name)
                    scenario.onActivity { activity ->
                        val id = if (name == "player") R.id.btnBackSongs else R.id.btnBackLyrics
                        val xy = IntArray(2)
                        activity.findViewById<View>(id).getLocationOnScreen(xy)
                        val top = activity.window.decorView.rootWindowInsets.getInsets(
                            android.view.WindowInsets.Type.statusBars()).top
                        assertTrue("$name status height=$top buttonY="+xy[1], top > 0 && xy[1] >= top)
                        val x = image.width / 3
                        val bar = image.getPixel(x,top / 2)
                        val below = image.getPixel(x,top + 2)
                        assertTrue(Color.red(bar) < 100)
                        assertEquals(below,bar)
                    }
                }
                scenario.onActivity { activity ->
                    method("startAsrTranscribe", Uri::class.java, String::class.java)
                        .invoke(activity, audio, null)
                }
                val file = LyricStore(ctx,audio,emptyList()).files.current
                val limit = android.os.SystemClock.elapsedRealtime() + 60_000
                while (!file.exists() && android.os.SystemClock.elapsedRealtime() < limit) Thread.sleep(100)
                assertTrue(file.isFile)
                instrumentation.waitForIdleSync()
                val lines = SubtitleParser.parse(file.readText())
                assertTrue(lines.any { it.text.contains("介绍") })
                assertTrue(AsrTranslationPolicy.isChineseSource(ctx, audio.toString(), lines))
                scenario.onActivity { activity ->
                    assertEquals(generation, field("translationGeneration").getLong(activity))
                    assertEquals(0, field("asrTranslatedLineCount").getInt(activity))
                    assertFalse(field("translating").getBoolean(activity))
                }
                assertTrue(TranslationVault.open(ctx,audio.toString(),lines).view().isEmpty())
            }
        } finally {
            val edit = prefs.edit()
            keys.forEach { edit.remove(it) }
            for ((key, v) in previous) when (v) {
                is String -> edit.putString(key, v)
                is Boolean -> edit.putBoolean(key, v)
            }
            edit.commit()
            wav.delete()
        }
    }
}
