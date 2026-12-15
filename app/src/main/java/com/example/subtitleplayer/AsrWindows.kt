package com.example.subtitleplayer

import kotlin.math.abs

/** 切窗以原始 PCM 样本数为准。尾窗没有新音频时不再识别一次重叠区。 */
internal class AsrWindows(val hop: Int, val overlap: Int) {
    init { require(hop > 0 && overlap in 1 until hop) }
    private val buffer = FloatArray(hop + overlap)
    private var used = 0
    private var start = 0L
    private var carried = 0

    fun push(chunk: FloatArray, emit: (Long, FloatArray) -> Unit) {
        var offset = 0
        while (offset < chunk.size) {
            val n = minOf(buffer.size - used, chunk.size - offset)
            chunk.copyInto(buffer, used, offset, offset+n)
            used += n
            offset += n
            if (used == buffer.size) {
                emit(start, buffer.copyOf())
                buffer.copyInto(buffer, 0, hop, buffer.size)
                start += hop
                used = overlap
                carried = overlap
            }
        }
    }

    fun finish(emit: (Long, FloatArray) -> Unit) {
        if (used > carried) emit(start, buffer.copyOf(used))
        used = 0
        carried = 0
    }
}

/** 相邻识别窗只在重叠区比对，绝不按字间隔过滤同一个窗的结果。 */
internal class AsrStitcher(private val overlap: Double) {
    private val words = ArrayList<Pair<Double,String>>()
    val tokens: List<Pair<Double,String>> get() = words
    var matchedSeams = 0
        private set

    fun add(start: Double, seq: List<Pair<Double,String>>) {
        if (seq.isEmpty()) return
        if (words.isEmpty() || words.last().first < seq.first().first - 0.12) {
            words.addAll(seq)
            return
        }
        // 同字且时间相近时用作接缝。优先连续命中和窗口中部，保留两边各自可靠的部分。
        var left = -1
        var right = -1
        var best = Double.NEGATIVE_INFINITY
        val mid = start + overlap / 2
        for (a in words.lastIndex downTo 0) {
            if (words[a].first < start - 0.12) break
            for (b in seq.indices) {
                val delta = seq[b].first - words[a].first
                if (delta > 0.24) break
                if (abs(delta) > 0.24 || words[a].second != seq[b].second ||
                    words[a].second.isBlank()) continue
                var support = 0
                for (d in intArrayOf(-1,1)) {
                    val p = words.getOrNull(a+d) ?: continue
                    val q = seq.getOrNull(b+d) ?: continue
                    if (p.second == q.second && abs(q.first - p.first) < 0.28) support++
                }
                if (support == 0 && abs(delta) > 0.12) continue
                val score = 2.0*support - abs(delta)*3 - abs(words[a].first-mid)
                if (score > best) {
                    left = a
                    right = b
                    best = score
                }
            }
        }
        if (left >= 0) {
            matchedSeams++
            // 另一窗若只认出了前半段，不能用残缺结果裁掉原先完整的尾巴。
            val nextTime = seq.getOrNull(right+1)?.first ?: Double.POSITIVE_INFINITY
            var keep = left + 1
            while (keep < words.size && words[keep].first < nextTime - 0.24) keep++
            words.subList(keep, words.size).clear()
            for (j in right+1 until seq.size) append(seq[j])
        } else {
            // 两次识别无共同锚点时，尽量在停顿处交接。单侧有字的区间不能整段丢掉。
            val split = mid.coerceIn(seq.first().first, maxOf(seq.first().first, words.last().first))
            if (words.last().first < seq.first().first) {
                words.addAll(seq)
                return
            }
            val from = seq.indexOfFirst { it.first >= split }
            if (from < 0) return
            val next = seq[from].first
            if (seq.last().first < words.last().first - 0.24) return
            while (words.isNotEmpty() && words.last().first >= next - 0.04) words.removeAt(words.lastIndex)
            for (j in from until seq.size) append(seq[j])
        }
    }

    private fun append(word: Pair<Double,String>) {
        val prev = words.lastOrNull()?.first ?: -1.0
        words.add(if (word.first >= prev) word else prev to word.second)
    }
}
