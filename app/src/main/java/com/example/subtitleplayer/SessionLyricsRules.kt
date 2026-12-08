package com.example.subtitleplayer

import java.util.Locale

/**
 * 交给系统 MediaSession 的歌词文本（3.1.5）。
 *
 * ## 为什么要把歌词塞进 MediaMetadata
 *
 * B 站粉丝「月宫ルナ」反馈（并附了第三方超级岛模块的日志）：
 *
 * - 「状态栏歌词不滚动，始终停留在第一句」
 * - 「HyperLyric 的字体封面动效取色没法触发」
 *
 * 模块日志里那两条是同一件事的两个面：
 * ```
 * HookIslandGlow   媒体岛光效颜色未准备: reason=no_native_cover_palette
 * IslandSlotStructureInjector 歌词结构未注入: reason=parent_missing
 * ```
 *
 * 模块只能从系统给它的东西里取数：封面位图和歌词文本。而拾音以前**两样都没下发** ——
 * `updateMediaSession()` 只放了 title / artist / duration 三个字段。
 * 于是模块拿不到封面（没法取色），也拿不到完整歌词（只有第一句，自然不滚动）。
 *
 * 这两条不是模块的 bug，是拾音没按播放器的通行做法把数据放出来。
 *
 * ## 为什么用 LRC 而不是裸文本
 *
 * `METADATA_KEY_LYRICS` 没有强制的格式规定，但 LRC 是**事实标准**：
 * 带时间戳，模块才能算出「现在是第几行」并滚动、高亮。
 * 裸文本只能是第一句，正是粉丝看到的现象。
 *
 * ## 大小上限
 *
 * MediaMetadata 走 Binder，整份 metadata 有约 1 MB 的事务缓冲上限，
 * 超了会抛 `TransactionTooLargeException`（崩在 system_server 调用里，很难查）。
 * 一首一小时的音声可能有上千行，双语更是翻倍 —— 所以这里必须**设上限并截断**，
 * 宁可让后半段没歌词，也不能让整个会话更新失败。
 */
object SessionLyricsRules {

    /**
     * 歌词文本字符数上限。
     *
     * 取 24000：UTF-8 中文约 3 字节/字，约 72 KB，离 Binder 上限有足够余量；
     * 而正常歌曲（3~6 分钟、几十行）远够用。只有超长音声/广播剧才会被截断。
     */
    const val MAX_CHARS = 24_000

    /** lrc 时间戳 `[mm:ss.cc]`（厘秒）。与 [LyricExportRules.fmtTime] 同口径。 */
    fun fmtTime(ms: Int): String {
        val safe = ms.coerceAtLeast(0)
        val total = safe / 1000
        val mm = total / 60
        val ss = total % 60
        val cs = (safe % 1000) / 10
        return String.format(Locale.US, "[%02d:%02d.%02d]", mm, ss, cs)
    }

    /**
     * 生成下发给系统的 LRC 文本；无可下发内容时返回 null。
     *
     * @param lines 歌词行。`startMs < 0` 的行（无时间戳的纯文本歌词）**跳过** ——
     *   它们没有时间信息，写进 lrc 会全堆在 00:00，模块反而会一直停在第一句。
     * @param trans 行号 → 译文（可为空）。有译文时同一时间戳下原文、译文各一行，
     *   与播放器里看到的一致。
     */
    fun buildLrc(lines: List<SubtitleLine>, trans: Map<Int, String> = emptyMap()): String? {
        if (lines.isEmpty()) return null
        val sb = StringBuilder()
        for ((idx, line) in lines.withIndex()) {
            if (line.startMs < 0) continue
            val original = line.text.trim()
            if (original.isEmpty()) continue
            val time = fmtTime(line.startMs)
            if (sb.length + time.length + original.length + 2 > MAX_CHARS) break
            sb.append(time).append(original).append('\n')
            // 译文：同一时间戳再打一行，多数播放器/模块会连着显示
            val t = trans[idx]?.trim().orEmpty()
            if (t.isNotEmpty() && t != original) {
                if (sb.length + time.length + t.length + 2 > MAX_CHARS) break
                sb.append(time).append(t).append('\n')
            }
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    /**
     * 当前进度所在的歌词行（模块/状态栏用）。
     *
     * 与 [MediaPlaybackService] 内部的高亮算法同口径：取最后一个 `startMs <= pos` 的行。
     * 抽出来是为了能单测 —— 「不滚动、停在第一句」这类问题必须靠测试钉住。
     *
     * @return 行号；无可用行（空歌词 / 全是无时间戳行 / 还没到第一句）返回 -1
     */
    fun indexAt(lines: List<SubtitleLine>, posMs: Int): Int {
        if (lines.isEmpty()) return -1
        // 无时间戳歌词不参与滚动（否则会一直卡在第 0 行）
        if (lines[0].startMs < 0) return -1
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].startMs <= posMs) idx = i else break
        }
        return idx
    }
}
