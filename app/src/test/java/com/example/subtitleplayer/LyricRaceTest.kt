package com.example.subtitleplayer

import android.net.Uri
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class LyricRaceTest {
    @Test fun lateReadCannotReplaceNewSongOrNewerRefresh() {
        val service = Robolectric.buildService(MediaPlaybackService::class.java).get()
        fun field(name: String) = service.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val a = Song("A",Uri.parse("content://demo/A.mp3"),"disc",fileStem="A")
        val b = Song("B",Uri.parse("content://demo/B.mp3"),"disc",fileStem="B")
        field("songs").set(service,listOf(a,b))
        val index = field("index")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val main = Looper.getMainLooper().thread
        var worker: Thread? = null
        var seen = mutableListOf<String>()
        service.setListener(object:MediaPlaybackService.Listener {
            override fun onSongChanged(song:Song?,lines:List<SubtitleLine>,lyricName:String?) {
                assertSame(main,Thread.currentThread())
                seen.add(lines.first().text)
            }
            override fun onProgress(position:Int,duration:Int,lyricIndex:Int) {}
            override fun onPlayStateChanged(playing:Boolean) {}
        })
        val refs = listOf("a","b","new").associateWith { name ->
            val u=Uri.parse("content://demo/$name.lrc")
            shadowOf(service.contentResolver).registerInputStreamSupplier(u) {
                worker = Thread.currentThread()
                if(name=="a") {
                    entered.countDown()
                    release.await(5,TimeUnit.SECONDS)
                }
                ByteArrayInputStream("[00:00.00]$name".toByteArray())
            }
            LyricRef("$name.lrc",u,"disc")
        }
        try {
            index.setInt(service,0)
            service.refreshLyricMap(mapOf("disc/a" to refs.getValue("a")))
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            assertNotSame(main,worker)
            index.setInt(service,1)
            service.refreshLyricMap(mapOf("disc/b" to refs.getValue("b")))
            service.refreshLyricMap(mapOf("disc/b" to refs.getValue("new")))
            release.countDown()
            for (i in 0..150) {
                shadowOf(Looper.getMainLooper()).idle()
                if(!service.lyricsLoading()) break
                Thread.sleep(10)
            }
            assertEquals(listOf("new"),seen)
            assertEquals(b.uri.toString(),service.lyricPage?.uri)
        } finally {
            release.countDown()
            (field("lyricWorker").get(service) as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }
}
