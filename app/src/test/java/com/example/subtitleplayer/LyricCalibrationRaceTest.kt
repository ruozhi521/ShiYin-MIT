package com.example.subtitleplayer

import android.net.Uri
import android.os.Looper
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class LyricCalibrationRaceTest {
    @Test fun localAdjustmentAndManualWriteCannotPublishStaleRead() {
        val service = Robolectric.buildService(MediaPlaybackService::class.java).get()
        fun field(name: String) = service.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val song = Song("A", Uri.parse("content://demo/A.mp3"), "disc", fileStem = "A")
        field("songs").set(service, listOf(song))
        field("index").setInt(service, 0)
        val store = LyricStore(service, song.uri, emptyList(), song)
        val original = byteArrayOf(-1, -2) + "[00:01]月亮\r\n".toByteArray(Charsets.UTF_16LE)
        store.files.save(store.files.current, original)
        val snapshot = store.source("识别歌词", null)!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // 让读取方持有提交前的快照，下一次打开才读到新字节。
        val uri = Uri.parse("content://demo/A.lrc")
        shadowOf(service.contentResolver).registerInputStreamSupplier(uri) {
            val bytes = store.files.current.readBytes()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            ByteArrayInputStream(bytes)
        }
        val seen = mutableListOf<SubtitleLine>()
        service.setListener(object : MediaPlaybackService.Listener {
            override fun onSongChanged(song: Song?, lines: List<SubtitleLine>, lyricName: String?) {
                seen.addAll(lines)
            }
            override fun onProgress(position: Int, duration: Int, lyricIndex: Int) {}
            override fun onPlayStateChanged(playing: Boolean) {}
        })
        try {
            field("lyricMap").set(service, mapOf("disc/a" to LyricRef("A.lrc", uri, "disc")))
            service.applyLyricOffset(300)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertArrayEquals(original, store.files.current.readBytes())
            assertThrows(IllegalStateException::class.java) { store.writeOffset(snapshot, 100) }
            assertEquals(300, LyricOffset.load(service, song.uri.toString()))
            store.writeOffset(snapshot, 300)
            assertEquals(0, LyricOffset.load(service, song.uri.toString()))
            assertArrayEquals(original, store.files.history().single().readBytes())
            release.countDown()
            for (i in 0..150) {
                shadowOf(Looper.getMainLooper()).idle()
                if (!service.lyricsLoading()) break
                Thread.sleep(10)
            }
            assertEquals(listOf(SubtitleLine(1300, Int.MAX_VALUE, "月亮")), seen)
        } finally {
            release.countDown()
            (field("lyricWorker").get(service) as ExecutorService).shutdownNow()
        }
    }
}
