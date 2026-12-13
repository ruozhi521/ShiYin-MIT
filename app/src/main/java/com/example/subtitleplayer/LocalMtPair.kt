package com.example.subtitleplayer

/** 两个时间点始终独立。快照用来检查预览期间的变动，以及撤销时还原缺失的译文。 */
internal data class LocalMtPair(
    val songKey: String,
    val source: String?,
    val pos: Int,
    val first: SubtitleLine,
    val second: SubtitleLine,
    val oldFirst: String?,
    val oldSecond: String?
) {
    val joined: String get() = first.text.trim() + second.text.trim()

    // 只供预览。两条逐行结果用于对照，合译使用单独的临时编号。
    fun inputs() = listOf(0 to first.text, 1 to second.text, 2 to joined)

    fun warning(results: Map<Int, String>): String? {
        val combined = results[2].orEmpty().trim()
        return when {
            combined.isEmpty() -> "没有生成合译，未修改译文。"
            combined.any(::isKana) -> "合译中仍有日文假名，未修改译文。"
            combined.none { it in '\u4e00'..'\u9fff' } || combined == joined ||
                combined.length > joined.length * 2 + 8 || repetition.containsMatchIn(combined) ->
                "合译可能有误，未修改译文。"
            (oldFirst != null && oldFirst != results[0]) ||
                (oldSecond != null && oldSecond != results[1]) ->
                "已有译文可能经过手动校对，仅供对照，不会覆盖。"
            else -> null
        }
    }

    fun matches(lines: List<SubtitleLine>, translations: Map<Int, String>): Boolean =
        lines.getOrNull(pos) == first && lines.getOrNull(pos + 1) == second &&
            translations[pos] == oldFirst && translations[pos + 1] == oldSecond &&
            translations[pos + 2] != ""

    companion object {
        private val repetition = Regex("""(.{2,}?)\1{2,}|(.)\2{4,}""")
        private val continuation = Regex("""(?:たら|だら|なら|ので|けど|けれども|だから|なくても|ながら)$""")
        private val relief = Regex("""^(?:本当に|ほんとうに)?(?:よかった|良かった)""")
        private val negation = Regex("""^(?:わけ|訳)(?:じゃ|では)(?:ない|ありません)""")

        private fun isKana(c: Char) = c in 'ぁ'..'ゖ' || c in 'ァ'..'ヺ' || c in 'ｦ'..'ﾟ'

        fun suggest(
            songKey: String, source: String?, pos: Int,
            lines: List<SubtitleLine>, translations: Map<Int, String>
        ): LocalMtPair? {
            val first = lines.getOrNull(pos) ?: return null
            val second = lines.getOrNull(pos + 1) ?: return null
            // 空串标记合译的后一行，不能从任一侧与已有的合译重叠。
            if ((pos..pos + 2).any { translations[it] == "" }) return null
            if (second.startMs.toLong() - first.startMs !in 1L..8000L ||
                second.startMs.toLong() - first.endMs > 1500L) return null
            val a = first.text.trim()
            val b = second.text.trim()
            if (a.length !in 2..40 || b.length !in 2..40 || a == b ||
                !a.any(::isKana) || !b.any(::isKana)) return null
            if (a.any { it in "。.!！?？…」』\n\r" } || b.any { it in "\n\r" } ||
                b.first() in "「『【（(-—♪" || b.last() in "、，,") return null
            val comma = a.last() in "、，,"
            if (comma && LocalMtPhrases.standalone(a.dropLast(1))) return null
            if (!comma && !continuation.containsMatchIn(a) && !negation.containsMatchIn(b) &&
                !(a.endsWith('て') && relief.containsMatchIn(b))) return null
            return LocalMtPair(songKey, source, pos, first, second, translations[pos], translations[pos + 1])
        }
    }
}

/** 只在主线程保存最近的操作，不将校对文本另存到磁盘。 */
internal object LocalMtPairUndo {
    private data class Entry(val before: LocalMtPair, val after: LocalMtPair)
    private val entries = linkedMapOf<Pair<String, Int>, Entry>()

    fun remember(pair: LocalMtPair, combined: String) {
        val key = pair.songKey to pair.pos
        entries.remove(key)
        entries[key] = Entry(pair, pair.copy(oldFirst = combined, oldSecond = ""))
        if (entries.size > 128) entries.remove(entries.keys.first())
    }

    fun find(
        songKey: String, source: String?, pos: Int,
        lines: List<SubtitleLine>, translations: Map<Int, String>
    ): LocalMtPair? {
        val start = if (translations[pos] == "") pos - 1 else pos
        val key = songKey to start
        val entry = entries[key] ?: return null
        if (entry.after.source == source && entry.after.matches(lines, translations)) return entry.before
        entries.remove(key)
        return null
    }

    fun forget(pair: LocalMtPair) {
        entries.remove(pair.songKey to pair.pos)
    }
}
