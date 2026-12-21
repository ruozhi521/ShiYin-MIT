package com.example.subtitleplayer

import android.content.Context

/** 播放和找回旧版译文必须使用相同的歌词来源、解码和解析顺序。仅在后台调用。 */
internal class PlaybackLyrics(private val context: Context) {
    fun load(song: Song, refs: Map<String, LyricRef>): Pair<List<SubtitleLine>, String>? {
        val manual = ManualLyrics(context)
        val linked = manual.get(song.uri)
        if (linked != null) {
            val lines = runCatching { manual.read(linked) }.getOrNull()
            if (!lines.isNullOrEmpty()) return lines to (ManualLyrics.PREFIX + linked.displayName)
        }
        val order = LyricSourceRules.order(
            context.getSharedPreferences("player", Context.MODE_PRIVATE)
                .getBoolean(LyricSourceRules.KEY_EMBEDDED_FIRST, false)
        )
        for (source in order) {
            val loaded = when (source) {
                LyricSourceRules.Source.EXTERNAL -> loadExternalLyric(song, refs, linked)
                LyricSourceRules.Source.ASR -> loadAsrLyric(song)
                LyricSourceRules.Source.EMBEDDED -> loadEmbeddedLyric(song)
            }
            if (loaded != null) return loaded
        }
        return null
    }

    /**
     * 来源一：外置 `.lrc` / `.vtt`（与播放同一匹配规则）。
     *
     * 读失败（文件被删/无权限/空）返回 null，交给下一个来源 ——
     * 不能因为一个坏文件就整首歌没歌词。
     */
    private fun loadExternalLyric(song: Song, refs: Map<String, LyricRef>, linked: LyricRef?): Pair<List<SubtitleLine>, String>? {
        val ref = LibraryScanner.findLyric(song, refs) ?: return null
        if (linked != null && ManualLyrics.sameDocument(linked.uri, ref.uri)) return null
        return try {
            val bytes = context.contentResolver.openInputStream(ref.uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) return null
            val parsed = SubtitleParser.parse(LyricOffset.decodeLrcText(bytes))
            if (parsed.isEmpty()) null else parsed to ref.displayName
        } catch (e: Exception) {
            // 外部歌词读取失败则交给下一个来源
            null
        }
    }

    /**
     * 来源二：应用内 asr_lrc（歌词识别的兜底保存位置，2.0）。
     *
     * 识别的歌如果没权限写回音乐文件夹，歌词保存在这里，同样参与显示与翻译。
     */
    private fun loadAsrLyric(song: Song): Pair<List<SubtitleLine>, String>? {
        return try {
            val store = LyricStore(context, song.uri, emptyList(), song)
            store.migrateIfNeeded()
            val f = store.files.current
            if (!f.exists()) return null
            val parsed = SubtitleParser.parse(LyricOffset.decodeLrcText(f.readBytes()))
            if (parsed.isEmpty()) null else parsed to "识别歌词"
        } catch (e: Exception) {
            // 识别歌词读取失败则交给下一个来源
            null
        }
    }

    /** 来源三：内嵌歌词（USLT / SYLT，含 3.1.5 新增的 v2.2 与 LRC-in-USLT）。 */
    private fun loadEmbeddedLyric(song: Song): Pair<List<SubtitleLine>, String>? {
        val embedded = try {
            Id3LyricsParser.parse(context, song.uri)
        } catch (e: Exception) {
            null
        }
        if (embedded == null || embedded.isEmpty()) return null
        return embedded to LyricSourceRules.EMBEDDED_LABEL
    }
}
