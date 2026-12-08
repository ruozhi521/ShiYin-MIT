package com.example.subtitleplayer

/**
 * 桌面浮动歌词的「上下句」取词规则（3.1.5）。
 *
 * ## 背景
 *
 * 粉丝「邪恶西瓜猫」：「up 能加一个桌面浮动歌词的功能吗」。
 *
 * 拾音 1.32 起其实已经有桌面歌词（[DesktopLyricsOverlay]），但它**只显示当前一句**。
 * 弱志的区分很准：
 * > 我们目前只是桌面歌词，没有桌面浮动歌词，桌面浮动歌词应该是带有上下句
 * > 且聚焦当前句子的那种吧？
 *
 * 也就是说：浮动歌词 = 上句 + 当前句（高亮）+ 下句。这样即使这一句还没唱完，
 * 眼睛也能提前扫到下一句 —— 这是所有「跟着唱」的场景真正需要的东西。
 *
 * ## 为什么规则要单独放一层
 *
 * 「第几行」的边界条件比看上去多：前奏期（还没到第一句）、最后一句（没有下一句）、
 * 静态歌词（无时间戳，全部 startMs = -1）、空歌词。
 * 这些都在 UI 线程上用 Spannable 拼字符串的话极难测试 —— 抽成纯函数就能逐条钉死。
 */
object DesktopLyricLayoutRules {

    /**
     * 一次要显示的三句。
     *
     * 任何一项都可能为 null（开头没有上一句、结尾没有下一句）。
     * [current] 在「有歌词」时**不会**为 null —— 见 [bundleAt] 的说明。
     */
    data class Bundle(
        val previous: String?,
        val current: String?,
        val next: String?
    ) {
        /** 三句全空 = 没什么可显示，界面应回落到占位文案。 */
        fun isEmpty(): Boolean = previous == null && current == null && next == null
    }

    /**
     * 取 [posMs] 处应显示的三句。
     *
     * ## 前奏期为什么把第一句当成「当前句」
     *
     * [SessionLyricsRules.indexAt] 在「还没唱到第一句」时返回 -1（那是对的：
     * 不该假装第一句正在唱）。但**桌面歌词是一块常驻的小窗** ——
     * 若前奏几十秒里 `current` 为 null，那一块就会忽大忽小地跳，
     * 比「提前亮出第一句」难看得多。
     *
     * 所以这里把第 0 行放到 `current`，`previous` 留空。
     * 代价是前奏期第一句看起来像高亮——这也正是多数播放器的做法。
     *
     * ## 静态歌词（无时间戳）
     *
     * `startMs < 0` 时不存在「第几行」，三句模式没有意义。
     * 此时只把整份歌词的前三行按顺序给出（`current` 为第 0 行），
     * 让用户至少看得到开头，而不是一块空白。
     *
     * @param lines 歌词行
     * @param trans 行号 → 译文（可为空）
     * @param posMs 当前播放位置
     */
    fun bundleAt(
        lines: List<SubtitleLine>,
        trans: Map<Int, String>,
        posMs: Int
    ): Bundle {
        if (lines.isEmpty()) return Bundle(null, null, null)

        val idx = effectiveIndex(lines, posMs)
        return Bundle(
            previous = textAt(lines, trans, idx - 1),
            current = textAt(lines, trans, idx),
            next = textAt(lines, trans, idx + 1)
        )
    }

    /**
     * 实际用于取词的索引。
     *
     * 与 [SessionLyricsRules.indexAt] 的区别只有「前奏期」和「静态歌词」两处兜底，
     * 见 [bundleAt] 注释。
     */
    internal fun effectiveIndex(lines: List<SubtitleLine>, posMs: Int): Int {
        if (lines.isEmpty()) return -1
        // 静态歌词：没有时间轴，从第 0 行起按顺序展示
        if (lines[0].startMs < 0) return 0
        val idx = SessionLyricsRules.indexAt(lines, posMs)
        // 前奏期（还没到第一句）：提前亮出第一句，避免小窗内容在开唱瞬间突变
        return if (idx < 0) 0 else idx
    }

    /**
     * 取第 [idx] 行的显示文本：原文 +（有译文时）译文。
     *
     * 越界返回 null；空行也返回 null（避免出现一条看不见的空行把布局撑开）。
     */
    internal fun textAt(
        lines: List<SubtitleLine>,
        trans: Map<Int, String>,
        idx: Int
    ): String? {
        if (idx < 0 || idx >= lines.size) return null
        val original = lines[idx].text.trim()
        if (original.isEmpty()) return null
        val t = trans[idx]?.trim().orEmpty()
        return if (t.isNotEmpty() && t != original) "$original\n$t" else original
    }
}
