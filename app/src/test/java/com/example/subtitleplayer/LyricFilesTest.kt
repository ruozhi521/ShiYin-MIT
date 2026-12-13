package com.example.subtitleplayer

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LyricFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun track(path: String = "Forest/Track01.mp3") =
        LyricFiles(tmp.root, "content://music/$path", path.substringAfterLast('/'))

    @Test fun sameStemTracksSurviveRestartAndEditing() {
        val paths = listOf("Forest/Track01.mp3", "Ocean/Track01.mp3", "Forest/Track01.flac")
        for (path in paths) {
            val f = track(path)
            f.save(f.current, path.toByteArray())
        }
        val first = track()
        first.save(first.current, "校对".toByteArray())
        assertEquals("校对", track().current.readText())
        for (path in paths.drop(1)) {
            val f = track(path)
            assertEquals(path, f.current.readText())
            assertEquals(listOf(f.uri, f.audioName), File(f.current.parentFile, "audio.txt").readLines())
        }
    }

    @Test fun cancelBeforeFirstWindowOrAfterPartialRecognitionKeepsOriginal() {
        val f = track()
        f.save(f.current, "原文".toByteArray())
        val draft = f.newVersion("draft")
        assertTrue(f.history().isEmpty())
        assertEquals("原文", f.current.readText())
        f.save(draft, "第一窗".toByteArray())
        f.save(draft, "第二窗".toByteArray())
        f.save(f.newVersion("draft"), "下次识别".toByteArray())
        assertEquals(setOf("第二窗", "下次识别"), track().history().map { it.readText() }.toSet())
        assertEquals("原文", track().current.readText())
    }

    @Test fun legacyRequiresUniqueOwnerEvenAfterHidingOrRemovingFolder() {
        val f = track()
        val old = tmp.newFile("Track01.lrc").apply { writeText("同名旧稿") }
        f.migrate(listOf(f.uri, track("Ocean/Track01.mp3").uri))
        f.migrate(listOf(f.uri))
        assertFalse(f.current.exists())
        assertEquals(old, f.history().single())
        assertEquals("同名旧稿", old.readText())
    }

    @Test fun migrationIsLosslessAndDoesNotOverwriteCurrent() {
        val f = track()
        val old = tmp.newFile("Track01.lrc").apply { writeText("旧稿") }
        f.migrate(emptyList())
        f.migrate(listOf("other"))
        assertTrue(old.exists())
        f.migrate(listOf(f.uri, f.uri))
        assertEquals("旧稿", f.current.readText())
        assertEquals("旧稿", f.history().single().readText())
        old.writeText("另一份")
        f.migrate(listOf(f.uri))
        assertEquals("旧稿", f.current.readText())
        assertEquals("另一份", old.readText())
    }

    @Test fun flushDetectsAliasesAndDifferentAudioFormats() {
        val f = track()
        assertTrue(f.sharesIndexWith("TRACK01.flac"))
        assertTrue(f.matchesSubtitle("track01.MP3.LRC"))
        assertTrue(f.matchesSubtitle("Track01.双语.lrc"))
        assertTrue(f.matchesSubtitle("Track01.vtt"))
        assertFalse(f.matchesSubtitle("track01_新稿_12345678.lrc"))
        assertFalse(f.sharesIndexWith("Track02.mp3"))
        assertTrue(track("Forest/Track01.live.mp3").sharesIndexWith("Track01.ogg"))
    }

    @Test fun noTrialWritesOnConflictEmptyResultOrBackupFailure() {
        val original = "原词".toByteArray()
        var writes = 0
        for (next in listOf(byteArrayOf(), "新词".toByteArray())) {
            assertThrows(IllegalStateException::class.java) {
                replaceLyric(original, next, { original }, { error("空间不足") }, { writes++ })
            }
        }
        assertThrows(IllegalStateException::class.java) {
            replaceLyric(original, byteArrayOf(1), { byteArrayOf(2) }, {}, { writes++ })
        }
        assertEquals(0, writes)
    }

    @Test fun truncatedWriteIsDetectedAndOriginalBytesAreRestored() {
        val original = byteArrayOf(-1, -2, 0, 32, 13, 10)
        var disk = original
        val f = track()
        val backup = f.newVersion("backup")
        assertThrows(IOException::class.java) {
            replaceLyric(original, "新词".toByteArray(), { disk }, { f.save(backup, it) }) {
                assertArrayEquals(original, backup.readBytes())
                disk = if (it.contentEquals(original)) it else it.copyOf(1)
            }
        }
        assertArrayEquals(original, disk)
        assertArrayEquals(original, backup.readBytes())
    }

    @Test fun successfulReplacementVerifiesBytesAfterBackup() {
        var disk = "旧稿".toByteArray()
        val events = mutableListOf<String>()
        replaceLyric(disk, "新稿".toByteArray(), { events.add("read"); disk },
            { events.add("backup") }, { events.add("write"); disk = it })
        assertEquals("新稿", disk.toString(Charsets.UTF_8))
        assertEquals(listOf("read", "backup", "read", "write", "read"), events)
    }
}
