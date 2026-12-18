package com.example.subtitleplayer

import android.content.Context
import java.security.MessageDigest

/** 预览只保留摘要和一个样例。整库长音声的字幕不能常驻内存。 */
internal class TranslationRecovery(
    private val app: Context,
    private val library: MusicLibrary,
    private val mode: String,
    private val read: (Song) -> List<SubtitleLine> = {
        PlaybackLyrics(app).load(it, library.lyrics)?.first.orEmpty()
    }
) {
    data class Item(val song: Song, val count: Int, val example: String, val signature: String)
    data class Scan(val items: List<Item>, val missing: Int, val unreadable: Int, val skipped: Int) {
        fun summary() = listOfNotNull(
            if (missing > 0) "曲库未匹配 ${missing} 首" else null,
            if (unreadable > 0) "无可读歌词 ${unreadable} 首" else null,
            if (skipped > 0) "已有译文或行号无效 ${skipped} 首" else null
        ).joinToString(" · ")
    }

    private class Preview(val page: TranslationVault.Page, val rows: Map<Int, String>) {
        fun row(i: Int) = "第 ${i + 1} 行  " + page.lines[i].text + "\n" + rows.getValue(i)
        // 长度前缀保留空行、重复行及字段边界，校准时间轴不影响匹配。
        fun signature(): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(s: String) {
                hash.update(("${s.length}:").toByteArray())
                hash.update(s.toByteArray())
            }
            add(page.lines.size.toString())
            page.lines.forEach { add(it.text) }
            rows.forEach { (i, t) -> add(i.toString()); add(t) }
            return android.util.Base64.encodeToString(hash.digest(), android.util.Base64.NO_WRAP)
        }
    }

    private fun load(song: Song): Preview? {
        val lines = read(song)
        if (lines.isEmpty()) return null
        val page = TranslationVault.open(app, song.uri.toString(), lines, mode)
        return Preview(page, page.previewPrevious().toSortedMap())
    }

    fun scan(progress: (Int, Int) -> Boolean): Scan {
        val songs = library.allSongs.associateBy { it.uri.toString() }
        val uris = TranslationVault.legacyUris(app, mode, songs.keys)
        val items = mutableListOf<Item>()
        var missing = 0
        var unreadable = 0
        var skipped = 0
        for ((index, uri) in uris.withIndex()) {
            if (!progress(index, uris.size)) break
            val song = songs[uri]
            if (song == null) { missing++; continue }
            val preview = try { load(song) } catch (_: Exception) { null }
            if (preview == null) { unreadable++; continue }
            val i = preview.rows.keys.firstOrNull()
            if (i == null) { skipped++; continue }
            items += Item(song, preview.rows.size, preview.row(i).take(160), preview.signature())
        }
        return Scan(items.sortedWith(compareBy({ it.song.folder }, { it.song.title })), missing, unreadable, skipped)
    }

    fun details(item: Item): List<String>? {
        val data = load(item.song) ?: return null
        if (item.signature != data.signature()) return null
        return data.rows.keys.map(data::row)
    }

    data class Result(val songs: Int, val lines: Int, val changed: Int, val errors: Int, val remaining: Int)
    fun restore(selected: List<Item>, progress: (Int, Int) -> Boolean): Result {
        var songs = 0
        var lines = 0
        var changed = 0
        var errors = 0
        for ((index, item) in selected.withIndex()) {
            if (!progress(index, selected.size)) break
            try {
                val data = load(item.song)
                if (data == null || data.signature() != item.signature || TranslationVault.mode(app) != mode) {
                    changed++
                    continue
                }
                val written = data.page.commitPrevious(data.rows)
                if (written == 0) changed++ else {
                    songs++
                    lines += written
                }
            } catch (_: Exception) { errors++ }
        }
        return Result(songs, lines, changed, errors, selected.size - songs - changed - errors)
    }
}
