package com.example.subtitleplayer

import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.widget.EditText
import androidx.recyclerview.widget.RecyclerView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "zh-rCN-w360dp-h640dp-port-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackQueueTest {
    private val one = Song("Track 1", Uri.parse("content://music/1.mp3"), "A")
    private val two = Song("Track 2", Uri.parse("content://music/2.mp3"), "A")
    private val other = Song("Other", Uri.parse("content://music/3.mp3"), "B")
    private val a = Playlist("A", listOf(one, two))
    private val b = Playlist("B", listOf(other))
    private val library = MusicLibrary(listOf(a, b), a.songs + b.songs, emptyMap())
    private val type = MainActivity::class.java
    private lateinit var activity: MainActivity
    private lateinit var service: MediaPlaybackService

    @Before fun setup() {
        service = Robolectric.buildService(MediaPlaybackService::class.java).create().get()
        for (song in library.allSongs) {
            ShadowMediaPlayer.addMediaInfo(
                DataSource.toDataSource(service, song.uri), ShadowMediaPlayer.MediaInfo(60000, 10)
            )
        }
        activity = Robolectric.buildActivity(type).setup().get()
        field("library").set(activity, library)
    }

    @After fun tearDown() {
        service.setListener(null)
        service.onDestroy()
    }

    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun bind() {
        val connection = field("serviceConnection").get(activity) as ServiceConnection
        connection.onServiceConnected(null, service.onBind(null))
    }

    private fun open(playlist: Playlist) {
        type.getDeclaredMethod("openPlaylist", Playlist::class.java)
            .apply { isAccessible = true }.invoke(activity, playlist)
    }

    // 直接绑定真实行并触发点击，不依赖模拟器窗口焦点或异步布局。
    private fun RecyclerView.row(index: Int): SongAdapter.Holder {
        val songs = adapter as SongAdapter
        return songs.createViewHolder(this, 0).also { songs.bindViewHolder(it, index) }
    }

    private fun queue(): RecyclerView {
        activity.findViewById<View>(R.id.btnQueue).performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        return checkNotNull(dialog.findViewById<RecyclerView>(R.id.recyclerQueue))
    }

    @Test fun browsingAnotherFolderDoesNotChangeQueueCoverOrSelection() {
        bind()
        open(a)
        val browser = activity.findViewById<RecyclerView>(R.id.recyclerSongs)
        browser.row(0).itemView.performClick()
        open(b)
        activity.findViewById<View>(R.id.miniPlayer).performClick()
        activity.findViewById<View>(R.id.txtPlayerTitle).performLongClick()
        val menu = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(one.title, shadowOf(menu).title.toString())
        menu.dismiss()

        val list = queue()
        assertEquals(2, list.adapter!!.itemCount)
        assertEquals(one.title, list.row(0).title.text.toString())
        assertEquals(ThemeManager.accent(activity), list.row(0).title.currentTextColor)
        service.playNext()
        assertEquals(activity.getColor(R.color.text_primary), list.row(0).title.currentTextColor)
        assertEquals(ThemeManager.accent(activity), list.row(1).title.currentTextColor)
        list.row(0).itemView.performClick()
        assertEquals(one, service.currentSongSafe())
        assertEquals(other.title, browser.row(0).title.text.toString())
        assertEquals(a.songs, service.queueSnapshot())
    }

    @Test fun miniPlayerReturnsToLibrarySegmentEvenWhenQueueCameFromDiscover() {
        field("queueSourcePage").set(activity, Page.DISCOVER)
        type.getDeclaredMethod("selectModule", String::class.java)
            .apply { isAccessible = true }.invoke(activity, "library")
        activity.findViewById<View>(R.id.segArtists).performClick()
        activity.findViewById<View>(R.id.miniPlayer).performClick()
        activity.findViewById<View>(R.id.btnLyrics).performClick()
        activity.onBackPressed()
        assertEquals(Page.PLAYER, field("page").get(activity))
        activity.findViewById<View>(R.id.btnBackSongs).performClick()
        assertEquals(Page.LIBRARY, field("page").get(activity))
        assertEquals("library", field("currentModule").get(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.recyclerArtists).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.pageDiscover).visibility)
    }

    @Test fun lyricsDirectBackPreservesBrowsedFolderAndQueue() {
        bind()
        open(a)
        val browser = activity.findViewById<RecyclerView>(R.id.recyclerSongs)
        browser.row(0).itemView.performClick()
        activity.onBackPressed()
        open(b)
        activity.getSharedPreferences("player", Context.MODE_PRIVATE).edit().putInt("back_step", 1).apply()
        activity.findViewById<View>(R.id.miniPlayer).performClick()
        activity.findViewById<View>(R.id.btnLyrics).performClick()
        activity.findViewById<View>(R.id.btnBackLyrics).performClick()
        assertEquals(Page.PLAYLIST, field("page").get(activity))
        assertEquals(other.title, browser.row(0).title.text.toString())
        assertEquals(a.songs, service.queueSnapshot())
    }

    @Test fun coverZoomRequiresLongPress() {
        field("currentCoverBmp").set(activity, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        activity.findViewById<View>(R.id.miniPlayer).performClick()
        val cover = activity.findViewById<View>(R.id.imgCd)
        val previous = ShadowDialog.getLatestDialog()
        cover.performClick()
        assertSame(previous, ShadowDialog.getLatestDialog())
        assertTrue(cover.performLongClick())
        val zoom = checkNotNull(ShadowDialog.getLatestDialog())
        assertNotSame(previous, zoom)
        assertTrue(zoom.isShowing)
        assertEquals(android.graphics.Color.BLACK, zoom.window!!.statusBarColor)
        zoom.dismiss()
    }

    @Test fun customOrderAndRecentFolderSurvivePreviewMetadataRefresh() {
        bind()
        CustomPlaylistStore.create(activity, "Mix")
        CustomPlaylistStore.replaceSongs(activity, "Mix", listOf(two, other, one).map { it.uri.toString() })
        type.getDeclaredMethod("openCustomPlaylist", String::class.java)
            .apply { isAccessible = true }.invoke(activity, "Mix")
        activity.findViewById<RecyclerView>(R.id.recyclerSongs).row(0).itemView.performClick()
        val list = queue()
        val oldRow = list.row(1)
        val tagged = other.copy(title = "Final title")
        service.refreshQueueMetadata(library.copy(allSongs = listOf(one, tagged, two)))
        assertEquals(tagged.title, list.row(1).title.text.toString())
        oldRow.itemView.performClick()
        assertEquals(tagged, service.currentSongSafe())
        assertEquals(listOf(two, tagged, one), service.queueSnapshot())
        assertTrue(RecentPlaylist.load(activity).containsKey("B"))
        assertEquals(Page.PLAYLIST, field("queueSourcePage").get(activity))
        service.startPlaylist(a.songs, 0, emptyMap())
        oldRow.itemView.performClick()
        assertEquals(one, service.currentSongSafe())
        assertEquals(2, list.adapter!!.itemCount)
    }

    @Test fun searchQueueIsIndependentOfLaterSearchAndBrowsing() {
        bind()
        activity.findViewById<View>(R.id.searchEntryDiscover).performClick()
        val query = activity.findViewById<EditText>(R.id.etSearch)
        query.setText("Track")
        val results = activity.findViewById<RecyclerView>(R.id.recyclerSearch)
        val adapter = results.adapter as SearchAdapter
        val first = adapter.createViewHolder(results, adapter.getItemViewType(1))
        adapter.bindViewHolder(first, 1) // 第 0 行是文件夹分组
        first.itemView.performClick()
        query.setText("Other")
        val list = queue()
        list.row(1).itemView.performClick()
        assertEquals(two, service.currentSongSafe())
        assertEquals(Page.SEARCH, field("queueSourcePage").get(activity))
    }

    @Test fun previewSelectionSurvivesScanFinishingBeforeServiceBinds() {
        field("showingPreview").setBoolean(activity, true)
        open(a)
        activity.findViewById<RecyclerView>(R.id.recyclerSongs).row(1).itemView.performClick()
        val tagged = two.copy(title = "Track 2 final")
        val finalLibrary = MusicLibrary(
            listOf(b, Playlist("A", listOf(tagged, one))), listOf(other, tagged, one), emptyMap()
        )
        type.getDeclaredMethod("finishScan", MusicLibrary::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, finalLibrary, true)
        bind()
        assertEquals(listOf(one, tagged), service.queueSnapshot())
        assertEquals(tagged, service.currentSongSafe())
        assertEquals(tagged.title, queue().row(1).title.text.toString())
    }

    @Test
    @Config(qualifiers = "zh-rCN-w640dp-h360dp-land-mdpi")
    fun rebindAfterCacheLoadPreservesRunningQueueWithoutBrowserState() {
        val source = mutableListOf(two, other, one)
        service.startPlaylist(source, 1, emptyMap())
        source.clear()
        activity.getSharedPreferences("play_state", Context.MODE_PRIVATE).edit()
            .putString(MediaPlaybackService.KEY_LAST_URI, one.uri.toString()).apply()
        type.getDeclaredMethod("maybeResumeLastSong").apply { isAccessible = true }.invoke(activity)
        bind()
        val list = queue()
        assertEquals(listOf(two, other, one), service.queueSnapshot())
        assertEquals(ThemeManager.accent(activity), list.row(1).title.currentTextColor)
        assertNull(service.playQueueItem(-1, one.uri))
        assertNull(service.playQueueItem(3, one.uri))
        assertEquals(other, service.currentSongSafe())
    }
}
