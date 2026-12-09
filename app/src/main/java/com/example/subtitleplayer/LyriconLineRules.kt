package com.example.subtitleplayer

import io.github.proify.lyricon.lyric.model.RichLyricLine

/**
 * 推给词幕（LyricOn）的歌词行时间轴修正（3.1.6）。
 *
 * ## 这个文件存在的唯一理由：`Int.MAX_VALUE` 不能出门
 *
 * B 站粉丝「月宫ルナ」反馈（附 HyperLyric 模块日志）：
 *
 * > vtt 正常刷新，内嵌歌词正常读取的情况下内嵌歌词和 lrc 都不刷新，
 * > 内嵌歌词不读取的情况下 .lrc 不刷新
 *
 * 这个规律把范围收得很窄 —— 三种歌词走的是**同一条加载路径**
 * （[MediaPlaybackService.parseLyric] → [LyriconBridge.syncSong]），
 * 差别只在解析结果的字段上：
 *
 * | 来源 | endMs |
 * |---|---|
 * | `.vtt` | 真实的结束时间 ✅ |
 * | `.lrc` | **`Int.MAX_VALUE`** ❌ |
 * | 内嵌 SYLT / USLT 里的 LRC | **`Int.MAX_VALUE`**（或 startMs = -1）❌ |
 *
 * 于是 `.vtt` 正常，另外两种都卡在第一句 —— 与她观察到的完全一致。
 *
 * ## 为什么 `Int.MAX_VALUE` 会毁掉滚动
 *
 * 词幕模块按「begin ≤ 当前播放位置 < end」判定该显示哪一行。
 * 第一行的 end 是 2147483647 毫秒（约 24.8 天），**它覆盖了整个时间轴**，
 * 模块于是认为永远还在第一行 —— 表现就是「歌词停留第一句」。
 *
 * ## 为什么在推送边界修，而不是改解析器
 *
 * `Int.MAX_VALUE` 在拾音内部是有意义的约定：「这一行一直持续到下一行出现」。
 * [MediaPlaybackService.lyricIndexAt]、[LyricExportRules]、歌词页高亮等等
 * 都依赖「只比 startMs」的语义。把解析器里的 endMs 改成真实值，
 * 会牵动一整片已经稳定的逻辑。
 *
 * 推给外部模块时才是**另一个语境**：那边必须拿到自洽的 begin/end 区间。
 * 所以修在这条边界上，语义各归各位。
 */
object LyriconLineRules {

    /**
     * 缺少结束时间时，一行默认持续多久（毫秒）。
     *
     * 取 5 秒：中文/日语歌词一行通常 2~6 秒，这个值偏长一点更安全 ——
     * 宁可让上一行多停留一会儿，也不要出现「歌词闪一下就空」。
     */
    const val DEFAULT_LINE_MS = 5000L

    /**
     * 视为「没有真实结束时间」的哨兵值。
     *
     * 只有 `Int.MAX_VALUE` 一种：`SubtitleParser.parseLrc` 和
     * `Id3LyricsParser.parseSylt` 都用它表示「延续到最后」。
     * 不能顺手把「endMs <= startMs」之外的值也当成无效 ——
     * 有些 vtt 的 end 确实等于 start（零时长行），那种保留原值更忠实。
     */
    private const val NO_END = Int.MAX_VALUE

    /**
     * 把拾音的歌词行转成词幕要的行，**保证每行都有自洽的 begin/end**。
     *
     * @param lines 解析出的歌词行
     * @param trans 行号 → 译文
     */
    fun toRichLines(
        lines: List<SubtitleLine>,
        trans: Map<Int, String>
    ): List<RichLyricLine> {
        if (lines.isEmpty()) return emptyList()

        // 静态歌词（startMs < 0，纯文本 USLT）没有时间轴。
        // 直接推 begin=-1 会让模块算出「当前行 = -1」而整份失效，
        // 所以按顺序编一条均匀的时间轴 —— 至少能逐行滚动，比一动不动强。
        val static = lines[0].startMs < 0

        val out = ArrayList<RichLyricLine>(lines.size)
        for ((idx, line) in lines.withIndex()) {
            val text = line.text.trim()
            if (text.isEmpty()) continue

            val begin: Long
            val end: Long
            if (static) {
                begin = idx * DEFAULT_LINE_MS
                end = begin + DEFAULT_LINE_MS
            } else {
                begin = line.startMs.toLong()
                // 下一个**有时间戳**的行的开始时间，作为本行的自然结束点
                val nextStart = lines.drop(idx + 1)
                    .firstOrNull { it.startMs >= 0 }
                    ?.startMs?.toLong()
                end = resolveEnd(begin, line.endMs.toLong(), nextStart)
            }

            val translation = trans[idx]?.takeIf { it.isNotBlank() }
            out.add(
                RichLyricLine(
                    begin = begin,
                    end = end,
                    text = text,
                    secondary = null,
                    translation = translation,
                    words = null
                )
            )
        }
        return out
    }

    /**
     * 算一行的结束时间。
     *
     * 优先级：
     * 1. **有真实 end**（不是哨兵值，且晚于 begin）→ 用它。VTT 走这条。
     * 2. 否则用**下一行的 begin**（LRC 最常见的情况）。
     * 3. 都没有（最后一行）→ `begin + DEFAULT_LINE_MS`。
     *
     * ⚠️ 第 1 步必须排除哨兵值：`Int.MAX_VALUE` 在数值上「大于 begin」，
     * 不排除的话就会原样推出去，正是这次 bug 的成因。
     *
     * @param nextStart 下一行的开始时间；没有下一行时为 null
     */
    fun resolveEnd(begin: Long, endMs: Long, nextStart: Long?): Long {
        // 真实结束时间：既不是哨兵，也确实晚于开始
        if (endMs != NO_END.toLong() && endMs > begin) return endMs
        // 延续到下一行
        if (nextStart != null && nextStart > begin) return nextStart
        // 最后一行 / 时间戳乱序：给一个默认时长
        return begin + DEFAULT_LINE_MS
    }
}
