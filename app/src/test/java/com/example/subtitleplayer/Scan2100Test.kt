package com.example.subtitleplayer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract as DC
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class Scan2100Test {
    @Test fun coldWarmAndOneEdit() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = Uri.parse("content://scan.large/tree/Music")
        val resolver = Shadows.shadowOf(ctx.contentResolver)
        val opens = AtomicInteger()
        val jsonOpens = AtomicInteger()
        var queries = 0
        var edited = false
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, s: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, v: ContentValues?, s: String?, args: Array<out String>?) = 0
            override fun query(uri: Uri, cols: Array<out String>?, s: String?,
                               args: Array<out String>?, sort: String?): MatrixCursor {
                queries++
                val parent = DC.getDocumentId(uri)
                return MatrixCursor(cols!!).apply {
                    fun row(name: String, mime: String, modified: Long = 1L): Uri {
                        val id = "$parent/$name"
                        addRow(arrayOf<Any>(id, name, mime, 9000000L, modified))
                        return DC.buildDocumentUriUsingTree(root, id)
                    }
                    if (parent == "Music") {
                        for (n in 20 downTo 0) row("F$n", DC.Document.MIME_TYPE_DIR)
                    } else {
                        val n = parent.substringAfterLast('F').toInt()
                        row("cover.png", "image/png")
                        resolver.registerInputStreamSupplier(row("entry.json", "application/json")) {
                            jsonOpens.incrementAndGet()
                            "{}".byteInputStream()
                        }
                        for (i in 99 downTo 0) {
                            val id = 100 * n + i
                            val audio = row("Track$id.mp3", "audio/mpeg", if (edited && id == 42) 2L else 1L)
                            resolver.registerInputStreamSupplier(audio) {
                                opens.incrementAndGet()
                                ByteArray(10).inputStream()
                            }
                            if (i % 2 == 0) row("Track$id.mp3.lrc", "text/plain")
                        }
                    }
                }
            }
        }
        provider.attachInfo(ctx, ProviderInfo().apply { authority = "scan.large" })
        ShadowContentResolver.registerProviderInternal("scan.large", provider)
        LibraryCache.clearAsync(ctx)
        PlaybackLog.attach(ctx)
        fun runScan(label: String, expectedReads: Int, expectedJobs: Int): MusicLibrary {
            queries = 0
            opens.set(0)
            jsonOpens.set(0)
            var previews = 0
            var done = 0
            var callbacks = 0
            val scanner = LibraryScanner(ctx, ctx.contentResolver).apply {
                onPreview = {
                    previews++
                    assertEquals(21, it.folderCovers.size)
                    assertEquals(0, opens.get())
                }
                onTags = { progress, total, hits, errors ->
                    assertTrue(progress >= done)
                    assertEquals(2100, total)
                    assertEquals(total - expectedReads, hits)
                    assertEquals(0, errors)
                    done = progress
                    callbacks++
                }
            }
            val start = System.nanoTime()
            val lib = scanner.scan(root)
            val elapsed = (System.nanoTime() - start) / 1_000_000
            val log = PlaybackLog.dump(ctx).lines()
            val scan = log.last { "scan: folders=" in it }
            println("2100 $label elapsedMs=$elapsed queries=$queries opens=$opens " +
                "baselineJobs=$expectedReads baselineEntryReads=21 $scan")
            println(log.last { "scan sort: " in it })
            assertEquals(22, queries)
            assertEquals(expectedReads, opens.get())
            assertEquals(0, jsonOpens.get())
            assertEquals(if (expectedReads > 0) 1 else 0, previews)
            assertEquals(2100, done)
            assertEquals(expectedJobs + 1, callbacks)
            assertTrue(scan.contains("jobs=$expectedJobs "))
            assertTrue(scan.contains("pool=3 "))
            assertTrue(scan.contains("coverPicks=1 "))
            assertEquals((0..20).map { "F$it" }, lib.playlists.map { it.name })
            assertEquals((0 until 2100).map { "Track$it" }, lib.allSongs.map { it.title })
            assertEquals(21, lib.folderCovers.size)
            return lib
        }

        val cold = runScan("cold", 2100, 525)
        assertEquals(cold, runScan("warm", 0, 0))
        edited = true
        val updated = runScan("edit", 1, 1)
        assertEquals(2L, updated.allSongs[42].lastModified)
        assertEquals(2100, LibraryCache.loadTags(ctx).size)
        for ((i, song) in updated.allSongs.withIndex()) {
            val expected = if (i % 2 == 0) "Track$i.mp3.lrc" else null
            assertEquals(expected, LibraryScanner.findLyric(song, updated.lyrics)?.displayName)
        }
        val renamed = updated.allSongs[42].copy(folder = "Root/F0")
        assertEquals("Track42.mp3.lrc", LibraryScanner.findLyric(renamed, updated.lyrics)?.displayName)
    }
}
