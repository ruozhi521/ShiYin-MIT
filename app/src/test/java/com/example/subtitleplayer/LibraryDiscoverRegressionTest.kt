package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "zh-rCN-w360dp-h640dp-port-mdpi")
class LibraryDiscoverRegressionTest {
    private val prefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("player", Context.MODE_PRIVATE)
    private val songs = (1..12).map {
        Song("Song $it", Uri.parse("content://test/$it"), "Folder $it", lastModified = it.toLong())
    }

    private fun activity(): MainActivity {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val lib = MusicLibrary(songs.map { Playlist(it.folder, listOf(it)) }, songs, emptyMap())
        MainActivity::class.java.getDeclaredField("library").apply {
            isAccessible = true
            set(activity, lib)
        }
        return activity
    }

    private fun MainActivity.applyLayout() {
        MainActivity::class.java.getDeclaredMethod("applyLibLayout").apply {
            isAccessible = true
            invoke(this@applyLayout)
        }
    }

    private fun View.layoutAt(height: Int) {
        fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
        measure(exact(320), exact(height))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    @Test
    fun emptyLibraryButtonsAreReadyBeforeOpeningSettings() {
        val activity = activity()
        for (id in listOf(R.id.btnEmptyScan, R.id.btnEmptyAddFolder)) {
            assertTrue(activity.findViewById<View>(id).hasOnClickListeners())
        }
    }

    @Test
    fun `同排和跨行拖动保持各列边界且点击跟随当前卡片`() {
        val activity = activity()
        val grid = activity.findViewById<RecyclerView>(R.id.recyclerPlaylists)
        grid.itemAnimator = null
        fun card(i: Int) = checkNotNull(grid.findViewHolderForAdapterPosition(i)).itemView
        fun edges() = (0..11).map { card(it).let { v -> v.left to v.right } }
        for (cols in 2..4) {
            prefs.edit().putInt("playlist_columns", cols).apply()
            activity.applyLayout()
            grid.layoutAt(2400)
            val before = edges()
            assertFalse(activity.moveLibraryGridItem(1, 0))
            assertFalse(activity.moveLibraryGridItem(0, 1))
            for ((from, to) in listOf(cols to cols + 1, cols + 1 to 2 * cols)) {
                assertTrue(activity.moveLibraryGridItem(from, to))
                grid.layoutAt(2400)
                assertEquals(before, edges())
            }
            val moved = card(2 * cols)
            val title = moved.findViewById<TextView>(R.id.txtGridName).text
            moved.performClick()
            assertEquals(title, activity.findViewById<TextView>(R.id.txtPlaylistTitle).text)
            activity.onBackPressed()
        }
    }

    @Test
    fun `隐藏分段栏后仍能从树形音乐库打开已排序的全库并返回`() {
        prefs.edit().putString("lib_layout", "tree").putBoolean("lib_seg_row", false)
            .putString("song_sort_mode", SongSorter.MODIFIED).putBoolean("song_sort_desc", true).apply()
        val activity = activity()
        activity.applyLayout()
        activity.findViewById<View>(R.id.searchEntry).performClick()
        activity.onBackPressed()
        val list = activity.findViewById<RecyclerView>(R.id.recyclerPlaylists)
        list.layoutAt(1000)
        val entry = checkNotNull(list.findViewHolderForAdapterPosition(0)) as FolderTreeAdapter.Holder
        assertEquals(activity.getString(R.string.all_songs), entry.name.text)
        assertEquals(View.GONE, entry.dragHandle.visibility)
        entry.itemView.performClick()
        assertEquals(activity.getString(R.string.all_songs),
            activity.findViewById<TextView>(R.id.txtPlaylistTitle).text)
        val current = MainActivity::class.java.getDeclaredField("currentSongs").apply {
            isAccessible = true
        }
        assertEquals(songs.reversed(), current.get(activity))
        activity.onBackPressed()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pageLibrary).visibility)
    }

    @Test fun pinnedTreeEntryCannotMoveOrEnterPersistedFolderOrder() {
        prefs.edit().putString("lib_layout", "tree").apply()
        val activity = activity()
        TreeOrderStore.saveLevel(activity, "", listOf("Folder 4", "全部歌曲", "Folder 1"))
        val list = activity.findViewById<RecyclerView>(R.id.recyclerPlaylists)
        for (order in listOf("name", "recent", "random", "modified", "default")) {
            prefs.edit().putString("playlist_sort", order).apply()
            activity.applyLayout()
            val adapter = list.adapter as FolderTreeAdapter
            assertEquals(13, adapter.itemCount)
            val first = adapter.currentItems().first()
            assertEquals("", first.path)
            assertEquals(songs, first.playlist!!.songs)
            assertFalse(adapter.canDragItem!!.invoke(0))
            adapter.move(0, 3)
            adapter.move(3, 0)
            assertSame(first, adapter.currentItems().first())
        }
        val adapter = list.adapter as FolderTreeAdapter
        assertEquals("Folder 4", adapter.currentItems()[1].name)
        adapter.move(1, 2)
        MainActivity::class.java.getDeclaredMethod("saveTreeOrder").apply {
            isAccessible = true
            invoke(activity)
        }
        assertEquals(adapter.currentItems().drop(1).map { it.path }, TreeOrderStore.load(activity)[""])
        prefs.edit().putString("lib_layout", "grid").apply()
        activity.applyLayout()
        val grid = list.adapter as PlaylistGridAdapter
        assertEquals(13, grid.itemCount)
        assertEquals(songs, grid.itemAt(0)!!.songs)
    }

    @Test fun treeChildOnlyPinsItsOwnTracks() {
        prefs.edit().putString("lib_layout", "tree").apply()
        val activity = activity()
        val child = songs[1].copy(folder = "Folder 1/Disc")
        val lib = MusicLibrary(listOf(Playlist("Folder 1", listOf(songs[0])),
            Playlist(child.folder, listOf(child))), listOf(songs[0], child), emptyMap())
        MainActivity::class.java.getDeclaredField("library").apply {
            isAccessible = true
            set(activity, lib)
        }
        activity.applyLayout()
        val list = activity.findViewById<RecyclerView>(R.id.recyclerPlaylists)
        list.layoutAt(1000)
        val adapter = list.adapter as FolderTreeAdapter
        checkNotNull(list.findViewHolderForAdapterPosition(1)).itemView.performClick()
        assertEquals(2, adapter.itemCount)
        assertEquals(listOf(songs[0]), adapter.currentItems()[0].playlist!!.songs)
        assertFalse(adapter.canDragItem!!.invoke(0))
        assertEquals("Disc", adapter.currentItems()[1].name)
    }

    @Test
    fun `发现页封面等比缩小且回顶或刷新时复原`() {
        val activity = activity()
        val refresh = activity.findViewById<View>(R.id.btnRefreshDiscover)
        val scroll = activity.findViewById<View>(R.id.discoverScroll)
        val frame = activity.findViewById<View>(R.id.discoverCoverFrame)
        refresh.performClick()
        scroll.layoutAt(300)
        val list = activity.findViewById<RecyclerView>(R.id.recyclerDiscover)
        assertEquals(7, list.childCount)
        scroll.scrollTo(0, 100)
        assertTrue(frame.scaleX in 0.35f..0.99f)
        assertEquals(frame.scaleX, frame.scaleY, 0.001f)
        scroll.scrollTo(0, 0)
        assertEquals(1f, frame.scaleX, 0.001f)
        scroll.scrollTo(0, 140)
        refresh.performClick()
        assertEquals(0, scroll.scrollY)
        assertEquals(1f, frame.scaleY, 0.001f)
    }
}
