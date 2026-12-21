package com.example.subtitleplayer

import android.content.*
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract as DC
import android.provider.MediaStore
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class HybridScanTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val root = "primary:Music"
    private val auth = "com.android.externalstorage.documents"
    private val tree = DC.buildTreeDocumentUri(auth,root)
    private val dirs = linkedMapOf<String,MutableList<String>>()
    private val audio = linkedMapOf<String,Long>()
    private val stamps = hashMapOf<String,Long>()
    private var partial = false
    private var denied = false
    private val saf = mutableListOf<String>()
    private var mediaQueries = 0
    private val opens = AtomicInteger()
    private var fileTime = 10000L

    private abstract class Provider: ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, args: Array<out String>?) = 0
    }

    @Before fun prepare() {
        LibraryCache.clearAsync(ctx)
        LibraryCache.loadTags(ctx)
        fun register(name:String, p:Provider) {
            p.attachInfo(ctx,ProviderInfo().apply { authority = name })
            ShadowContentResolver.registerProviderInternal(name,p)
        }
        register(auth,object:Provider() {
            override fun query(uri:Uri,cols:Array<out String>?,s:String?,args:Array<out String>?,sort:String?): MatrixCursor {
                val parent=DC.getDocumentId(uri)
                saf.add(parent)
                return MatrixCursor(cols!!).apply {
                    if (partial) setExtras(Bundle().apply { putBoolean(DC.EXTRA_LOADING,true) })
                    for (name in dirs.getValue(parent)) {
                        val key="$parent/$name"
                        val mime=when {
                            key in dirs -> DC.Document.MIME_TYPE_DIR
                            name.endsWith(".mp3") -> "audio/mpeg"
                            else -> "application/octet-stream"
                        }
                        addRow(arrayOf<Any>(key,name,mime,1234L,if(name=="edit.mp3") fileTime else 10000L))
                        if (mime=="audio/mpeg") shadowOf(ctx.contentResolver)
                            .registerInputStreamSupplier(DC.buildDocumentUriUsingTree(tree,key)) {
                                opens.incrementAndGet();ByteArray(10).inputStream()
                            }
                    }
                }
            }
        })
        register("media",object:Provider() {
            override fun query(uri:Uri,cols:Array<out String>?,s:String?,args:Array<out String>?,sort:String?): MatrixCursor {
                mediaQueries++
                if(denied) throw SecurityException()
                assertEquals(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,uri)
                return MatrixCursor(cols!!).apply {
                    for ((key,time) in audio) {
                        val path=key.substringAfter(':')
                        val name=path.substringAfterLast('/')
                        addRow(cols.map {
                            when(it) {
                                "volume_name" -> "external_primary"
                                "relative_path" -> path.substringBeforeLast('/')+"/"
                                "_display_name" -> name
                                "_data" -> "/storage/emulated/0/$path"
                                "_size" -> 1234L
                                "date_modified" -> time/1000
                                "title" -> name.substringBeforeLast(".")
                                "artist" -> "Artist"
                                else -> error(it)
                            }
                        }.toTypedArray<Any>())
                    }
                }
            }
        })
        dirs[root]=mutableListOf()
    }

    private fun dir(name:String,vararg tracks:String) {
        dirs.getValue(root).add(name)
        dirs["$root/$name"]=tracks.toMutableList()
        tracks.filter {it.endsWith(".mp3")}.forEach {audio["$root/$name/$it"]=10000}
    }

    private fun scan(hybrid:Boolean=true,force:Boolean=false):MusicLibrary {
        saf.clear()
        opens.set(0)
        mediaQueries=0
        return LibraryScanner(ctx,ctx.contentResolver).apply {
            hybridRequested=hybrid
            forceRebuild=force
            stampReader={stamps[it] ?: 5000L}
        }.scan(tree)
    }

    // 只改动格式 1 的基准时间，重算校验和，模拟升级时或长期未使用后的真实索引。
    private fun ageSnapshot(file: File, days: Int) {
        val bytes = file.readBytes()
        val data = java.nio.ByteBuffer.wrap(bytes)
        data.int
        val headerEnd = 6 + (data.short.toInt() and 0xffff)
        data.putLong(headerEnd, System.currentTimeMillis() - days * 86_400_000L)
        val crc = java.util.zip.CRC32()
        crc.update(bytes, 0, bytes.size - 8)
        data.putLong(bytes.size - 8, crc.value)
        file.writeBytes(bytes)
    }

    @Test fun migrateOldCacheAndKeepIndexAfterMonthsAndCacheEviction() {
        repeat(64) { dir("Album$it", "track.mp3") }
        val original = scan()
        val file = File(ctx.noBackupFilesDir, "saf-directories.bin")
        val legacy = File(ctx.cacheDir, file.name)
        file.copyTo(legacy, overwrite = true)
        assertTrue(file.delete())
        ageSnapshot(legacy, 30)
        assertEquals(original, scan())
        assertTrue(saf.size <= 4)
        assertTrue(file.exists())
        assertFalse(legacy.exists())
        ageSnapshot(file, 365)
        dir("New", "new.mp3")
        assertEquals(65, scan().allSongs.size)
        assertTrue(saf.size <= 6)
        assertTrue("$root/New" in saf)
        val visited = mutableSetOf<String>()
        repeat(32) { scan(); visited.addAll(saf) }
        assertEquals(dirs.keys, visited)
    }

    @Test fun cancelledUpgradeKeepsLegacyAndClearingLibraryRemovesBoth() {
        dir("A", "track.mp3")
        scan()
        val file = File(ctx.noBackupFilesDir, "saf-directories.bin")
        val legacy = File(ctx.cacheDir, file.name)
        file.copyTo(legacy, overwrite = true)
        assertTrue(file.delete())
        val before = legacy.readBytes()
        partial = true
        assertThrows(LibraryScanner.IncompleteDirectory::class.java) { scan() }
        assertArrayEquals(before, legacy.readBytes())
        assertFalse(file.exists())
        file.writeBytes(before)
        LibraryCache.clearAsync(ctx)
        LibraryCache.loadTags(ctx)
        assertFalse(file.exists())
        assertFalse(legacy.exists())
    }

    @Test fun coldWarmAndOneAlbumOn2345TracksIn1174Folders() {
        repeat(1173) { i ->
            if (i<364) dir("Album$i",*(0 until (if(i<161)7 else 6)).map {"Track$it.mp3"}.toTypedArray())
            else dir("Other$i")
        }
        val cold=scan()
        println("baseline saf=${saf.size} audio=${cold.allSongs.size} opened=$opens")
        assertEquals(2345,cold.allSongs.size)
        assertEquals(1174,saf.size)
        assertEquals(0,opens.get())
        val warm=scan()
        println("repeat saf=${saf.size} audio=${warm.allSongs.size} opened=$opens")
        assertEquals(cold,warm)
        assertEquals(1,mediaQueries)
        assertTrue(saf.size<=40)
        assertEquals(0,opens.get())
        dir("Fresh","new.mp3","new.lrc","cover.jpg")
        val changed=scan()
        println("new album saf=${saf.size} audio=${changed.allSongs.size} opened=$opens")
        assertEquals(2346,changed.allSongs.size)
        assertTrue(saf.size<=41)
        val new=changed.allSongs.single {it.folder=="Fresh"}
        assertEquals("new.lrc",LibraryScanner.findLyric(new,changed.lyrics)?.displayName)
        assertTrue("Fresh" in changed.folderCovers)
        val stable = scan()
        assertEquals(changed,stable)
        assertFalse("$root/Fresh" in saf)
        assertEquals(DC.buildDocumentUriUsingTree(tree,"$root/Fresh/new.mp3"),new.uri)
    }

    @Test fun hiddenLibraryWithEmptyMediaStoreReusesStableFolders() {
        dirs.getValue(root).add(".nomedia")
        repeat(1173) { i ->
            if (i<364) dir("Album$i",*(0 until (if(i<161)7 else 6)).map {"Track$it.mp3"}.toTypedArray())
            else dir("Other$i")
        }
        audio.clear()
        val cold=scan()
        println("nomedia baseline saf=${saf.size} tracks=${cold.allSongs.size} playlists=${cold.playlists.size} opens=$opens")
        assertEquals(1174,saf.size)
        assertEquals(2345,cold.allSongs.size)
        assertEquals(364,cold.playlists.size)
        repeat(3) {
            val warm=scan()
            println("nomedia repeat $it saf=${saf.size} tracks=${warm.allSongs.size} opens=$opens")
            assertEquals(cold,warm)
            assertEquals(0,opens.get())
            assertTrue("queried ${saf.size} folders",saf.size<=40)
        }
        dirs.getValue("$root/Album99").apply { remove("Track1.mp3"); addAll(listOf("new.mp3","new.lrc","cover.jpg")) }
        stamps["$root/Album99"]=6000L
        val changed=scan()
        assertTrue("$root/Album99" in saf)
        assertTrue(saf.size<=42)
        assertNotNull(changed.lyrics["Album99/new"])
        assertTrue("Album99" in changed.folderCovers)
        assertEquals(1,opens.get())
        assertEquals(changed,scan(false))
        assertEquals(1174,saf.size)
    }

    @Test fun renameMoveDeleteAndNestedAdditionUseSaf() {
        dir("A","a.mp3","a.lrc")
        dir("B","b.mp3")
        scan()
        dirs["$root/A"]=mutableListOf("new","renamed.mp3","renamed.vtt")
        dirs["$root/A/new"]=mutableListOf("moved.mp3")
        dirs.remove("$root/B")
        dirs.getValue(root).remove("B")
        audio.clear()
        audio["$root/A/renamed.mp3"]=10000
        audio["$root/A/new/moved.mp3"]=10000
        audio["primary:Music2/leak.mp3"]=10000
        val result=scan()
        assertEquals(setOf("renamed","moved"),result.allSongs.map{it.title}.toSet())
        assertEquals(setOf("A","A/new"),result.playlists.map{it.name}.toSet())
        assertEquals(listOf("renamed.vtt"),result.lyrics.values.map{it.displayName}.distinct())
        assertFalse("$root/B" in saf)
    }

    @Test fun sidecarsStampAndHiddenAudioAndUnindexedTracks() {
        dir("Other","ok.mp3")
        dir("A","a.mp3")
        dir("Hidden",".nomedia","hidden.mp3")
        audio.remove("$root/Hidden/hidden.mp3")
        scan()
        dirs.getValue("$root/A").addAll(listOf("a.lrc","cover.png"))
        stamps["$root/A"]=6000L
        dirs.getValue("$root/Hidden").add("new.mp3")
        val lib=scan()
        assertEquals(4,lib.allSongs.size)
        assertEquals("a.lrc",lib.lyrics["A/a"]?.displayName)
        assertNotNull(lib.folderCovers["A"])
        assertTrue("$root/Hidden" in saf)
        dirs.getValue("$root/A").remove("a.lrc")
        assertNull(scan(false).lyrics["A/a"])
        assertNull(scan().lyrics["A/a"])
    }

    @Test fun missingPermissionsAndCorruptionFallBackAndPartialQueriesCannotCommit() {
        dir("A","a.mp3")
        dir("B","b.mp3")
        scan()
        val f=File(ctx.noBackupFilesDir,"saf-directories.bin")
        val previous=f.readBytes()
        partial=true
        assertThrows(LibraryScanner.IncompleteDirectory::class.java){scan()}
        assertArrayEquals(previous,f.readBytes())
        partial=false
        f.writeBytes(previous.copyOf(60))
        assertEquals(2,scan().allSongs.size)
        assertEquals(3,saf.size)
        denied=true
        assertEquals(2,scan().allSongs.size)
        assertEquals(3,saf.size)
        assertEquals(2,opens.get())
        denied=false
        scan(true,true)
        assertEquals(0,mediaQueries)
        assertEquals(2,opens.get())
        assertEquals(3,saf.size)
    }

    @Test fun staleIndexCannotReplaceOrInventAudio() {
        dir("A","edit.mp3")
        scan()
        audio["$root/A/edit.mp3"]=20000L
        audio["$root/A/phantom.mp3"]=10000L
        fileTime=30000L
        val lib=scan()
        assertEquals(1,lib.allSongs.size)
        assertEquals(30000L,lib.allSongs.single().lastModified)
        assertEquals(1,opens.get())
        assertEquals("A",lib.allSongs.single().artist)
    }

    @Test fun absentStampsStillRotateAndOrdinaryScanAlwaysReadsSidecars() {
        dir("A","a.mp3")
        dir("B","b.mp3")
        for (dir in dirs.keys) stamps[dir]=0L
        scan()
        dirs.getValue("$root/B").add("b.lrc")
        var found = false
        repeat(3) {
            val lib = scan()
            found = found || lib.lyrics["B/b"]?.displayName == "b.lrc"
        }
        assertTrue(found)
        dirs.getValue("$root/B").remove("b.lrc")
        assertTrue(scan(false).lyrics.isEmpty())
        assertEquals(dirs.keys.toSet(),saf.toSet())
    }

    @Test fun unindexedFoldersRecheckChildrenAndRetainFiles() {
        dir("Hidden",".nomedia","x.mp3")
        dirs.getValue("$root/Hidden").add("Nested")
        dirs["$root/Hidden/Nested"]=mutableListOf("z.mp3")
        audio.clear()
        val before=scan()
        assertEquals(2,before.allSongs.size)
        dirs.getValue("$root/Hidden/Nested").add("z.vtt")
        val after=scan()
        assertEquals(before.allSongs,after.allSongs)
        assertEquals("z.vtt",after.lyrics["Hidden/Nested/z"]?.displayName)
        assertEquals(3,saf.size)
    }

    @Test fun unreadableHiddenStampAndMissingVisibleTrackStillUseSaf() {
        dir(".first","one.mp3")
        dir(".noTime","two.mp3")
        dir(".stable","three.mp3")
        dir("Visible","four.mp3")
        audio.clear()
        stamps["$root/.noTime"]=0L
        scan()
        dirs.getValue("$root/.noTime").add("two.lrc")
        dirs.getValue("$root/Visible").clear()
        val result=scan()
        assertTrue("$root/.noTime" in saf)
        assertTrue("$root/Visible" in saf)
        assertFalse("$root/.stable" in saf)
        assertNotNull(result.lyrics[".noTime/two"])
        assertEquals(3,result.allSongs.size)
        stamps["$root/.stable"]=0L
        dirs.getValue("$root/.stable").clear()
        assertEquals(2,scan().allSongs.size)
        assertTrue("$root/.stable" in saf)
    }

    @Test fun addingOrRemovingMarkerRechecksEntireSubtreeEvenWithoutTimeChange() {
        dir("A","a.mp3")
        dir("B","b.mp3")
        dir("C","c.mp3")
        scan()
        dirs.getValue(root).add(".nomedia")
        dirs.getValue("$root/C").add("c.lrc")
        assertNotNull(scan().lyrics["C/c"])
        assertEquals(dirs.keys,saf.toSet())
        audio.clear()
        scan()
        assertFalse("$root/C" in saf)
        dirs.getValue(root).remove(".nomedia")
        dirs.getValue("$root/A").clear()
        for (album in listOf("B","C")) audio["$root/$album/${album.lowercase()}.mp3"]=10000
        // 模拟刚刚取消隐藏时仍滞后的系统记录。
        audio["$root/A/a.mp3"]=10000
        assertEquals(2,scan().allSongs.size)
        assertEquals(dirs.keys,saf.toSet())
    }

    @Test fun movedHiddenAlbumReconcilesBothParentsWithoutOpeningRemovedPaths() {
        dirs.getValue(root).add(".nomedia")
        dir("A","album")
        dirs["$root/A/album"]=mutableListOf("x.mp3","x.lrc")
        dir("B")
        dir("C","same.mp3")
        audio.clear()
        scan()
        dirs.getValue("$root/A").clear()
        dirs.getValue("$root/B").add("renamed")
        dirs["$root/B/renamed"]=dirs.remove("$root/A/album")!!
        stamps["$root/A/album"]=0L
        stamps["$root/B"]=7777L
        val result=scan()
        assertFalse("$root/A/album" in saf)
        assertTrue("$root/B/renamed" in saf)
        assertFalse("$root/C" in saf)
        assertNotNull(result.lyrics["B/renamed/x"])
        assertEquals(result,scan(false))
    }

    @Test fun hiddenRotationFindsInPlaceEditsAndForceBypassesBothCaches() {
        dirs.getValue(root).add(".nomedia")
        dir("A","a.mp3")
        dir("B","edit.mp3")
        dir("C","c.mp3")
        audio.clear()
        scan()
        fileTime=20000L
        scan()
        assertFalse("$root/B" in saf)
        val changed=scan()
        assertEquals(20000L,changed.allSongs.single { it.folder=="B" }.lastModified)
        assertEquals(1,opens.get())
        dirs.getValue("$root/A").add("a.lrc")
        val forced=scan(false,true)
        assertNotNull(forced.lyrics["A/a"])
        assertEquals(dirs.keys,saf.toSet())
        assertEquals(3,opens.get())
    }

    @Test fun summarySeparatesDirectoryAndLocalTagHits() {
        dirs.getValue(root).add(".nomedia")
        dir("A","a.mp3")
        dir("B","b.mp3")
        audio.clear()
        scan()
        val scanner=LibraryScanner(ctx,ctx.contentResolver).apply {
            hybridRequested=true
            stampReader={5000L}
        }
        scanner.scan(tree)
        assertEquals("复用目录 1/3 · 标签缓存 2/2",scanner.hybridResult)
    }

    @Test fun sameNamesOnDifferentVolumesNeverBorrowTags() {
        assertNotEquals(MediaHints.id("external_primary","Music/","a.mp3"),
            MediaHints.id("AAAA-BBBB","Music/","a.mp3"))
        dir("A","song.mp3")
        audio["primary:Music2/A/song.mp3"]=10000
        audio["primary:Music/A/ghost.mp3"]=10000
        val result=scan()
        assertEquals(listOf("song"),result.allSongs.map { it.title })
        assertEquals(2,MediaHints.read(ctx,setOf(root)){true}.size)
    }

    @Test fun removingAWholeTreeClearsTheSnapshotAndDoesNotReviveIt() {
        dir("A","a.mp3")
        scan()
        val file=File(ctx.noBackupFilesDir,"saf-directories.bin")
        assertTrue(file.exists())
        LibraryCache.clearAsync(ctx)
        LibraryCache.loadTags(ctx)
        assertFalse(file.exists())
        scan()
        assertEquals(2,saf.size)
    }

    @Test fun menuRetainsThreeExplicitChoices() {
        val activity=org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val prefs=ctx.getSharedPreferences("player",Context.MODE_PRIVATE)
        prefs.edit().putString("tree_uris",tree.toString()).apply()
        activity.findViewById<android.view.View>(R.id.btnSettings).performClick()
        val settings=checkNotNull(activity.settingsDialog)
        settings.findViewById<android.view.View>(R.id.rowGroup0)!!.performClick()
        settings.findViewById<android.view.View>(R.id.btnRescanNow)!!.performClick()
        val items=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().listView!!.adapter
        assertEquals(3,items.count)
        assertTrue(items.getItem(0).toString().contains("混合扫描"))
        assertTrue(items.getItem(1).toString().contains("快速扫描"))
        assertTrue(items.getItem(2).toString().contains("强制重建"))
    }

    @Test fun changedTrackKeepsItsDocumentUriAndPicksUpNewLyrics() {
        dir("Album","edit.mp3")
        val original = scan().allSongs.single()
        audio["$root/Album/edit.mp3"]=20000
        fileTime=20000
        dirs.getValue("$root/Album").add("edit.mp3.lrc")
        val result=scan()
        val track=result.allSongs.single()
        assertEquals(original.uri,track.uri)
        assertEquals(20000L,track.lastModified)
        assertEquals("edit.mp3.lrc",LibraryScanner.findLyric(track,result.lyrics)?.displayName)
        assertEquals(0,opens.get())
    }

    @Test fun interruptedResultNeverReplacesPreviousIndex() {
        dir("A","first.mp3")
        scan()
        val file=File(ctx.noBackupFilesDir,"saf-directories.bin")
        val before=file.readBytes()
        dir("B","added.mp3")
        var current=true
        val scanner=LibraryScanner(ctx,ctx.contentResolver).apply {
            hybridRequested=true
            isCurrent={current}
            onProgress={_,_->current=false}
        }
        assertThrows(java.util.concurrent.CancellationException::class.java){scanner.scan(tree)}
        assertArrayEquals(before,file.readBytes())
        assertEquals(2,scan().allSongs.size)
    }

    @Test fun rejectsOpaqueProvidersAndInvalidPaths() {
        assertNull(MediaHints.root(Uri.parse("content://cloud/tree/primary%3AMusic")))
        assertNull(MediaHints.id("external_primary","Music/../Other/","a.mp3"))
        assertNull(MediaHints.id("external_primary","Music/","../a.mp3"))
        assertEquals("a1b2-c3d4:Music/A+B.mp3",MediaHints.id("A1B2-C3D4","Music/","A+B.mp3"))
        assertNull(MediaHint(1,1,"Unknown","<unknown>").usableTags(1,1000,"mp3"))
    }
}
