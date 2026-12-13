package com.example.subtitleplayer
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class TranslatedPlaybackTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun track(dir:String) = Song(dir, Uri.parse("content://example/tree/Music/document/Music%2F$dir%2FTrack01.mp3"),dir,fileStem="Track01")
    @Test fun updatedLyricsShouldNotReuseUnrelatedTranslation() {
        val a=org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val song=track("Forest")
        val type=MainActivity::class.java
        val listener=type.getDeclaredField("serviceListener").apply{isAccessible=true}.get(a) as MediaPlaybackService.Listener
        val render=type.getDeclaredMethod("buildNowLyricText",Int::class.javaPrimitiveType).apply{isAccessible=true}
        val morning=SubtitleLine(2000,Int.MAX_VALUE,"Good morning")
        val evening=SubtitleLine(1000,Int.MAX_VALUE,"Good evening")
        listener.onSongChanged(song,listOf(morning),"Track01.lrc")
        type.getDeclaredMethod("saveTranslatedLine",Song::class.java,Int::class.javaPrimitiveType,String::class.java).apply{isAccessible=true}.invoke(a,song,0,"早上好")
        val before=requireNotNull(render.invoke(a,0)).toString()
        assertTrue(before.contains("早上好"))
        listener.onSongChanged(song,listOf(evening,morning),"Track01.lrc")
        val after=requireNotNull(render.invoke(a,0)).toString()
        println("Before: $before; After: $after")
        assertFalse(after.contains("早上好"))
        assertTrue(requireNotNull(render.invoke(a,1)).toString().contains("早上好"))
    }

}


