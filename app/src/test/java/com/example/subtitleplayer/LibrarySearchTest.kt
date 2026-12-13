package com.example.subtitleplayer

import android.net.Uri
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LibrarySearchTest {
    private fun song(title: String, stem: String, artist: String, folder: String) = Song(
        title, Uri.parse("content://p/document/" + Uri.encode("primary:$folder/$stem.mp3")),
        folder, artist, stem
    )

    @Test
    fun `完整匹配优先且各档稳定 同一首多字段命中不重复`() {
        val partial = song("Track010", "01", "甲", "Forest")
        val byFile = song("雨声", "Track01", "乙", "Ocean")
        val byArtist = song("风声", "02", "TRACK01", "Forest")
        val byTitle = song("track01", "03", "丙", "Ocean")
        val allFields = song("Track01", "Track01", "Track01", "Forest")
        val other = song("水声", "04", "小溪", "Ocean")
        val playlists = listOf(Playlist("Track010", emptyList()), Playlist("Track01", emptyList()))
        val songs = listOf(partial, byFile, byArtist, other, byTitle, allFields)
        val library = MusicLibrary(playlists, songs, emptyMap())

        val result = LibrarySearch.find(library, "  tRaCk01 ")
        assertEquals(listOf(byFile, byArtist, byTitle, allFields, partial), result.songs)
        assertEquals(4, result.exactSongs)
        assertEquals(playlists.reversed(), result.playlists)
        assertEquals(1, result.exactPlaylists)
        assertEquals(listOf(other), LibrarySearch.find(library, "溪").songs)
        assertTrue(LibrarySearch.find(library, "  ").songs.isEmpty())
    }

    @Test
    fun `旧缓存支持带扩展名和加号的文件名 不匹配路径`() {
        val old = song("海浪", "A+B.live", "甲", "Ocean").copy(fileStem = "")
        val current = song("海风", "A+B.live", "乙", "Forest")
        val library = MusicLibrary(emptyList(), listOf(old, current), emptyMap())
        assertEquals(2, LibrarySearch.find(library, "a+b.LIVE.mp3").exactSongs)
        assertEquals(2, LibrarySearch.find(library, "A+B.live").exactSongs)
        assertEquals(2, LibrarySearch.find(library, "+b").songs.size)
        assertTrue(LibrarySearch.find(library, "Ocean").songs.isEmpty())
    }

    @Test
    fun `同名重复项与交错目录按播放顺序点击 折叠不改变原下标`() {
        val a = song("雨声", "Track01", "甲", "Forest")
        val b = song("雨声", "Track01", "乙", "Ocean")
        val clicks = mutableListOf<Int>()
        val adapter = SearchAdapter({ false }, { clicks.add(-1) }, { clicks.add(it) })
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_SubtitlePlayer)
        val parent = FrameLayout(context)
        fun click(position: Int) {
            val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(position))
            adapter.onBindViewHolder(holder, position)
            holder.itemView.performClick()
        }
        adapter.submit(listOf(Playlist("雨声合集", emptyList())), listOf(a, b, a.copy()), 0, 2)
        // 文件夹 A、歌曲、文件夹 B、歌曲、部分匹配歌单、文件夹 A、歌曲
        assertEquals(7, adapter.itemCount)
        listOf(1, 3, 4, 6).forEach { click(it) }
        assertEquals(listOf(0, 1, -1, 2), clicks)
        click(0)
        assertEquals(6, adapter.itemCount)
        click(5)
        assertEquals(2, clicks.last())
    }

    @Test
    fun `大量结果按线性次数读取`() {
        val base = song("雨声", "Track01", "甲", "Forest")
        var reads = 0
        val songs = object : AbstractList<Song>() {
            override val size = 2000
            override fun get(index: Int): Song {
                check(++reads <= size * 4) { "重复遍历搜索结果" }
                return base.copy(title = index.toString())
            }
        }
        val adapter = SearchAdapter({ false }, {}, {})
        adapter.submit(emptyList(), songs)
        assertEquals(songs.size + 1, adapter.itemCount)
    }
}
