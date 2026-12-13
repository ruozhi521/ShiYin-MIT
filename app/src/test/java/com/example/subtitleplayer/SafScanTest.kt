package com.example.subtitleplayer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class SafScanTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private val extra = Uri.parse("content://sample.files/tree/Extra")
    private val day = DocumentsContract.buildDocumentUriUsingTree(extra, "Extra/Day.mp3")
    private val opens = AtomicInteger()
    private var size = 1000L
    private var modified = 10L
    private var loading = false
    private var bytes = ByteArray(10)

    @Before fun setUp() {
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, s: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, v: ContentValues?, s: String?, args: Array<out String>?) = 0
            override fun query(uri: Uri, cols: Array<out String>?, s: String?,
                               args: Array<out String>?, sort: String?): Cursor? {
                if (uri.lastPathSegment != "children") return null
                return MatrixCursor(cols!!).apply {
                    addRow(arrayOf<Any>("Extra/Day.mp3", "Day.mp3", "audio/mpeg", size, modified))
                    if (loading) setExtras(Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) })
                }
            }
        }
        provider.attachInfo(ctx, ProviderInfo().apply { authority = "sample.files" })
        ShadowContentResolver.registerProviderInternal("sample.files", provider)
        shadowOf(ctx.contentResolver).registerInputStreamSupplier(day) {
            opens.incrementAndGet()
            bytes.inputStream()
        }
    }

    private fun scanner() = LibraryScanner(ctx, ctx.contentResolver)

    @Test fun previewThenReusesRawTagsAcrossTitleSettingAndArtistGrouping() {
        fun frame(id: String, value: String) = id.toByteArray() +
            byteArrayOf(0, 0, 0, (value.length + 1).toByte(), 0, 0, 3) + value.toByteArray()
        val body = frame("TIT2", "Night") + frame("TPE1", "Voice")
        bytes = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, body.size.toByte()) + body
        prefs.edit().putBoolean("title_from_filename", true).apply()
        var preview: MusicLibrary? = null
        val first = scanner().apply {
            onPreview = { preview = it; assertEquals(0, opens.get()) }
        }.scan(extra)
        assertEquals("Day", preview!!.allSongs.single().title)
        assertEquals("Day", first.allSongs.single().title)
        prefs.edit().putBoolean("title_from_filename", false).apply()
        val second = scanner().scan(extra)
        assertEquals("Night", second.allSongs.single().title)
        assertEquals("Voice", ArtistLoader.groupArtists(second.allSongs).single().first)
        assertEquals(1, opens.get())
        scanner().apply { forceRebuild = true }.scan(extra)
        assertEquals(2, opens.get())
        modified++
        scanner().scan(extra)
        size++
        scanner().scan(extra)
        assertEquals(4, opens.get())
    }

    @Test fun cachesConfirmedAbsenceButRetriesErrorsAndUnknownAttributes() {
        repeat(2) { scanner().scan(extra) }
        assertEquals(1, opens.get())
        bytes = ByteArray(2)
        val retry = scanner().apply { forceRebuild = true }
        retry.scan(extra)
        assertEquals(1, retry.errors)
        bytes = ByteArray(10)
        scanner().scan(extra)
        assertEquals(3, opens.get())
        modified = 0
        repeat(2) { scanner().scan(extra) }
        modified = 10
        size = 0
        repeat(2) { scanner().scan(extra) }
        assertEquals(7, opens.get())
    }

    @Test fun partialProviderCannotPublishOrOverwriteTags() {
        scanner().scan(extra)
        val before = LibraryCache.loadTags(ctx)
        assertTrue(before.isNotEmpty())
        loading = true
        val scan = scanner().apply {
            forceRebuild = true
            onPreview = { fail("不能发布不完整目录") }
        }
        assertThrows(LibraryScanner.IncompleteDirectory::class.java) { scan.scan(extra) }
        assertEquals(before, LibraryCache.loadTags(ctx))
        assertEquals(1, opens.get())
    }

    private val music = Uri.parse("content://old.files/tree/Music")
    private val hidden = Song("Forest", DocumentsContract.buildDocumentUriUsingTree(music,
        "Music/Forest/Track01.mp3"), "Forest", fileStem = "Track01")
    private val original = MusicLibrary(listOf(Playlist("Forest", listOf(hidden))), listOf(hidden), emptyMap())
    private val type = MainActivity::class.java
    private fun field(a: MainActivity, name: String) =
        type.getDeclaredField(name).apply { isAccessible = true }.get(a)
    private fun awaitIdle(a: MainActivity, flag: String) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (field(a, flag) == false) return
            Thread.sleep(15)
        }
        fail("等待超时 $flag")
    }

    @Test fun addingRootPreservesHiddenTrackOnDiskAndAfterRestore() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        prefs.edit().putString("tree_uri", music.toString()).apply()
        HiddenStore.hideSong(ctx, hidden.uri.toString())
        type.getDeclaredMethod("finishScan", MusicLibrary::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(a, original, true)
        assertTrue((field(a, "library") as MusicLibrary).allSongs.isEmpty())
        type.getDeclaredMethod("addTreeUri", Uri::class.java).apply { isAccessible = true }.invoke(a, extra)
        assertEquals("$music,$extra", prefs.getString("tree_uris", null))
        type.getDeclaredMethod("scanLibraryIncremental", Uri::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(a, extra, true)
        awaitIdle(a, "scanning")
        assertEquals(day, (field(a, "library") as MusicLibrary).allSongs.single().uri)
        assertEquals(setOf(hidden.uri, day), LibraryCache.load(ctx)!!.allSongs.map { it.uri }.toSet())
        HiddenStore.restoreSong(ctx, hidden.uri.toString())
        type.getDeclaredMethod("reapplyHiddenAndRefresh").apply { isAccessible = true }.invoke(a)
        assertEquals(setOf(hidden.uri, day), (field(a, "library") as MusicLibrary).allSongs.map { it.uri }.toSet())
    }

    @Test fun loadRetainsEntirelyHiddenFolderAndClearOrdersAfterSave() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        prefs.edit().putString("tree_uris", music.toString()).apply()
        HiddenStore.hideFolder(ctx, "Forest")
        LibraryCache.save(ctx, original)
        type.getDeclaredMethod("loadCachedLibrary", Function0::class.java)
            .apply { isAccessible = true }.invoke(a, null as Any?)
        awaitIdle(a, "cacheLoading")
        assertTrue((field(a, "library") as MusicLibrary).allSongs.isEmpty())
        assertEquals(original.allSongs, (field(a, "fullLibrary") as MusicLibrary).allSongs)
        HiddenStore.restoreFolder(ctx, "Forest")
        type.getDeclaredMethod("reapplyHiddenAndRefresh").apply { isAccessible = true }.invoke(a)
        assertEquals(original.allSongs, (field(a, "library") as MusicLibrary).allSongs)
        LibraryCache.save(ctx, original)
        LibraryCache.clearAsync(ctx)
        assertNull(LibraryCache.load(ctx))
        LibraryCache.save(ctx, original)
        assertEquals(original.allSongs, LibraryCache.load(ctx)!!.allSongs)
        prefs.edit().putString("tree_uris", extra.toString()).apply()
        assertNull(LibraryCache.load(ctx))
    }
}
