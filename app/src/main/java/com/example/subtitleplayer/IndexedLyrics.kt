package com.example.subtitleplayer

/** 只包装已完成的只读快照。最多 8 KiB，碰撞只会多走一次原有的后缀匹配。 */
internal class IndexedLyrics(private val source: Map<String, LyricRef>) : Map<String, LyricRef> by source {
    private val stems = java.util.BitSet(65536)

    init {
        for (key in source.keys) stems.set(slot(key))
    }

    private fun slot(key: String) = key.substringAfterLast('/').hashCode() and 0xffff
    fun mayContain(stem: String) = stems.get(slot(stem))

    override fun equals(other: Any?) = source == other
    override fun hashCode() = source.hashCode()
    override fun toString() = source.toString()
}

internal fun indexedLyrics(source: Map<String, LyricRef>): Map<String, LyricRef> =
    if (source.size < 128) source else IndexedLyrics(source)
