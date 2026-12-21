package com.example.subtitleplayer

import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class ManualLyricsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val id = UUID.randomUUID()
    private val song = Song("track", Uri.parse("content://audio/$id/track.mp3"), "disc", fileStem = "track")
    private val other = song.copy(uri = Uri.parse("content://audio/$id/other/track.mp3"))
    private val manual get() = ManualLyrics(app)
    private val vtt = "WEBVTT\n\n00:01.500 --> 00:03.000\n海浪"

    private fun document(name: String, text: String): Uri {
        val uri = Uri.parse("content://subs/document/$id-$name")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(text.toByteArray()) }
        return uri
    }

    private fun automatic() = mapOf("disc/track" to
        LyricRef("track.lrc", document("track.lrc", "[00:00]自动"), "disc"))

    @Test fun manualWinsAcrossReloadsThenFallsBackAndCanRecover() {
        val refs = automatic()
        val uri = document("chinese.VTT", vtt)
        manual.link(song.uri, uri)
        assertEquals(uri, manual.get(song.uri)?.uri)
        assertNull(manual.get(other.uri))
        fun load() = PlaybackLyrics(app).load(song, refs)!!.first.single()
        for (embeddedFirst in listOf(false, true)) {
            app.getSharedPreferences("player", 0).edit()
                .putBoolean(LyricSourceRules.KEY_EMBEDDED_FIRST, embeddedFirst).apply()
            assertEquals(SubtitleLine(1500, 3000, "海浪"), load())
        }
        assertEquals("自动", PlaybackLyrics(app).load(other, refs)!!.first.single().text)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { throw SecurityException() }
        assertEquals("自动", load().text)
        document("chinese.VTT", "WEBVTT\n\n")
        assertEquals("自动", load().text)
        document("chinese.VTT", vtt)
        assertEquals("海浪", load().text)
        manual.unlink(song.uri)
        assertNull(manual.get(song.uri))
        assertEquals("自动", load().text)
    }

    @Test fun invalidReplacementPreservesPreviousLinkAndOnlyOwnedReadGrantsAreReleased() {
        val srt = document("zh.srt", "1\n00:00:01,000 --> 00:00:02,000\n译文")
        manual.link(song.uri, srt)
        manual.link(other.uri, srt)
        for (bad in listOf(document("wrong.mp3", vtt), document("blank.lrc", " "),
            document("bad.vtt", "WEBVTT\nbroken"), document("bad.srt", "1\n"))) {
            assertThrows(IllegalStateException::class.java) { manual.link(song.uri, bad) }
        }
        assertEquals("译文", PlaybackLyrics(app).load(song, emptyMap())!!.first.single().text)
        fun grant() = app.contentResolver.persistedUriPermissions.firstOrNull { it.uri == srt }
        manual.unlink(other.uri)
        assertTrue(grant()!!.isReadPermission)
        assertFalse(grant()!!.isWritePermission)
        val txt = document("script.txt", "台本")
        app.contentResolver.takePersistableUriPermission(txt, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        manual.link(song.uri, txt)
        assertNull(grant())
        assertEquals("台本", PlaybackLyrics(app).load(song, emptyMap())!!.first.single().text)
        manual.unlink(song.uri)
        assertTrue(app.contentResolver.persistedUriPermissions.any { it.uri == txt })
    }

    @Test fun linkedLrcBlocksStaleWritesAndSharedTreeAliases() {
        val store = LyricStore(app, song.uri, emptyList(), song)
        val bytes = "[00:01]原文".toByteArray()
        store.files.save(store.files.current, bytes)
        val before = store.source("识别歌词", null)!!
        val uri = document("different.lrc", "[00:01]关联")
        manual.link(song.uri, uri)
        assertTrue(manual.protects(Uri.parse("content://subs/tree/root/document/$id-different.lrc")))
        assertNull(store.source("识别歌词", null))
        assertNull(store.plan(null).existing)
        assertNotNull(store.plan(null).conflict)
        assertThrows(IllegalStateException::class.java) { store.replace(before, "new".toByteArray()) }
        LyricOffset.save(app, song.uri.toString(), 100)
        assertThrows(IllegalStateException::class.java) { store.writeOffset(before, 100) }
        assertEquals(100, LyricOffset.load(app, song.uri.toString()))
        assertFalse(store.flush())
        assertArrayEquals(bytes, store.files.current.readBytes())
        assertEquals("关联", PlaybackLyrics(app).load(song, emptyMap())!!.first.single().text)
    }

    @Test fun recoveryUsesManualTextAndRechecksItBeforeCommit() {
        val data = JSONObject().put(song.uri.toString(), JSONObject().put("0", "波の音"))
        File(app.filesDir, "translations.json").writeText(JSONObject().put("openai", data).toString())
        val library = MusicLibrary(emptyList(), listOf(song), automatic())
        val work = TranslationRecovery(app, library, "openai")
        val progress: (Int, Int) -> Boolean = { _, _ -> true }
        manual.link(song.uri, document("zh.vtt", vtt))
        val items = work.scan(progress).items
        assertTrue(items.single().example.contains("海浪"))
        manual.unlink(song.uri)
        assertNull(work.details(items.single()))
        assertEquals(1, work.restore(items, progress).changed)
        manual.link(song.uri, document("zh.vtt", vtt))
        assertEquals(1, work.restore(items, progress).lines)
        fun visible() = TranslationVault.open(app, song.uri.toString(),
            PlaybackLyrics(app).load(song, library.lyrics)!!.first).view()
        assertEquals("波の音", visible()[0])
        manual.unlink(song.uri)
        assertTrue(visible().isEmpty())
    }
}
