package com.example.subtitleplayer

/**
 * 手动改歌词原文（3.1.1）。
 *
 * ## 为什么需要
 *
 * 识别出来的歌词总会有错字、断句错、把「笑」听成「わ」这类问题。
 * 3.1.1 之前用户唯一的选择是整首重新识别 —— 而重新识别**不保证更准**，
 * 可能这一行修好了、旁边两行又坏了。第一次就把能用的部分固定下来，
 * 才是「越用越好」的做法。
 *
 * ## 为什么按行号定位，而不是按时间戳
 *
 * 时间戳看起来更「语义化」，但在 lrc 里并不唯一也不稳定：
 * 1. 同一行可以挂多个时间戳（`[00:12.34][00:15.00]副歌`），解析后会展开成多条，
 *    按时间戳找得到、却不知道该改文件里的哪一行；
 * 2. 文件可能带 `[offset:±ms]`，界面上显示的时间已经平移过，反推容易差出 offset；
 * 3. 坏文件里同一时间戳可能重复出现。
 *
 * 行号没有这些问题 —— 只要**解析与编辑用同一份解析结果**（见 [SubtitleParser.lrcEntries]），
 * 界面上第 N 条对应的就是文件里第 [Entry.lineIndex] 行。
 *
 * 纯字符串逻辑，不依赖 Android，可直接单测。
 */
internal object LyricEditRules {

    /** 替换结果。 */
    sealed class Result {
        /** 成功；[text] 为改写后的完整文件文本。 */
        data class Ok(val text: String) : Result()

        /** [lineIndex] 越界，或该行没有时间标签（不是歌词行）。 */
        object NotALyricLine : Result()
    }

    /**
     * 把文件第 [lineIndex] 行的正文替换为 [newText]，所有时间标签原样保留。
     *
     * @param lineIndex 0 起的行号，与 [SubtitleParser.lrcEntries] 给出的 `lineIndex` 同口径
     *   （按 `\n` 切分；`\r\n` 的 `\r` 不影响计数）
     * @param newText 新正文；其中的换行会被压成空格（lrc 一行一条，带换行会毁掉时间轴）
     */
    fun replaceLineAt(lrc: String, lineIndex: Int, newText: String): Result {
        val safeText = newText.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').trim()
        if (safeText.isEmpty()) return Result.NotALyricLine
        val lines = lrc.split('\n')
        if (lineIndex !in lines.indices) return Result.NotALyricLine
        val raw = lines[lineIndex]
        val cr = if (raw.endsWith('\r')) "\r" else ""
        val line = if (cr.isEmpty()) raw else raw.dropLast(1)
        // 全角括号（`［00:12.34］`）要先归一化才认得出时间标签。
        // 归一化是**等长替换**（`［`/`］` → `[`/`]` 各一个字符），所以下标可直接
        // 作用在原始行上 —— 不必把归一化后的文本写回文件，用户的手写风格不受影响。
        val norm = SubtitleParser.normalizeBrackets(line)
        val tags = SubtitleParser.timeTags(SubtitleParser.stripInlineTags(norm))
        if (tags.isEmpty()) return Result.NotALyricLine
        // 保留标签原文而不是重新格式化：`[00:12.340]`、全角冒号 `[00：12.34]` 都维持原样
        val sb = StringBuilder(line.length)
        for (t in tags) sb.append(line, t.start, t.end)
        sb.append(safeText)
        val replaced = sb.toString() + cr
        return Result.Ok(buildString(lrc.length + safeText.length) {
            for ((i, l) in lines.withIndex()) {
                if (i > 0) append('\n')
                append(if (i == lineIndex) replaced else l)
            }
        })
    }

    /**
     * 在解析结果里找「界面上那一条」对应的文件行。
     *
     * 同时比对开始时间**与正文**：只看时间的话，同一时间戳的重复行会认错；
     * 只比正文的话，副歌那种同一句出现多次的会认错。两者都相等才算命中。
     *
     * @return 命中条目的下标；找不到返回 -1
     */
    fun findEntry(
        entries: List<SubtitleParser.LrcEntry>,
        startMs: Int,
        text: String
    ): Int {
        val t = text.trim()
        return entries.indexOfFirst { it.startMs == startMs && it.text.trim() == t }
    }

    /**
     * 「改不了原文」的真实原因（3.1.6）。
     *
     * ## 为什么要分清原因
     *
     * B站粉丝「载着余晖的小船」：
     * > 为啥想修改原文就提示歌词来自内嵌标签不能修改。但明明根本就没台本也没有
     * > 其他字幕文件，在音乐标签里查看该音频也没有内嵌歌词……也就是改不了原文
     *
     * 他没看错 —— **那条提示在撒谎**。原来无论什么原因失败，都弹同一句
     * 「来自内嵌标签」。而实际上失败有三种完全不同的成因：
     *
     * 1. **真的是内嵌歌词**（USLT/SYLT）：没有可写回的文件，只能改缓存里那份
     * 2. **歌词是 vtt/srt/txt**：[LyricEditRules] 只懂方括号时间戳，
     *    写回去会毁掉这些格式
     * 3. **找不到歌词源文件**：索引还没刷新（刚识别完）、文件被移走、或没有写权限
     *
     * 第 3 种最常见也最冤 —— 歌词明明显示在屏幕上，却说"来自内嵌标签"。
     * 提示一个错误的方向，用户当然一头雾水。
     *
     * ## 为什么做成不读文件的纯函数
     *
     * 前两种只凭「歌词来源名」就能判定，不需要 IO，所以编辑框弹出前就能拦；
     * 第三种必须实际尝试读文件才知道（见调用方对 `sourceText == null` 的处理）。
     */
    enum class Reason {
        /** 内嵌标签（USLT/SYLT），没有可写回的文件。 */
        EMBEDDED,

        /** 非 lrc 格式（vtt/srt/txt），本编辑器不支持。 */
        NOT_LRC,

        /** 找不到歌词源文件：索引未刷新 / 文件被移走 / 无写权限。 */
        NO_SOURCE
    }

    /** 外置歌词里**可以**原地改原文的扩展名（其它格式写回去会坏）。 */
    private val editableExts = setOf("lrc")

    /**
     * 只凭歌词来源名就能判定的原因；返回 null 表示「需要实际读文件才知道」。
     *
     * @param lyricName Service 给出的来源名：`内嵌歌词` / `识别歌词` / 外置文件名 / null
     */
    fun reasonOf(lyricName: String?): Reason? {
        val name = lyricName?.trim().orEmpty()
        if (name.isEmpty()) return null      // 来源未知，交给读文件判定
        if (name == LyricSourceRules.EMBEDDED_LABEL) return Reason.EMBEDDED
        // 识别歌词存在应用内 asr_lrc 目录，是可以改的
        if (name == "识别歌词") return null
        // 外置文件：只有 .lrc 可编辑
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null       // 没有扩展名，当成可尝试
        return if (ext in editableExts) null else Reason.NOT_LRC
    }
}
