package com.example.subtitleplayer

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 每次解析独立计数，跳过封面和音频，不按文件大小分配内存。 */
internal class ContainerLyrics private constructor(private val source: InputStream, header: ByteArray) {
    private val input = PushbackInputStream(source, header.size).apply { unread(header) }

    companion object {
        private const val MAX_COMMENTS = 4 * 1024 * 1024
        private const val MAX_TEXT = 2 * 1024 * 1024
        private const val MAX_SCAN = 32 * 1024 * 1024L
        private const val MAX_MP4 = 16L * 1024 * 1024 * 1024
        private val lyricKeys = setOf(
            "LYRICS", "UNSYNCEDLYRICS", "UNSYNCED LYRICS", "UNSYNCED_LYRICS",
            "SYNCEDLYRICS", "SYNCED LYRICS", "SYNCED_LYRICS", "LRC"
        )

        fun parse(input: InputStream, header: ByteArray, report: (String) -> Unit): List<SubtitleLine>? {
            val format = when (String(header, 0, 4, Charsets.ISO_8859_1)) {
                "fLaC" -> "FLAC"
                "OggS" -> "Ogg"
                "RIFF" -> "RIFF"
                else -> when (String(header, 4, 4, Charsets.ISO_8859_1)) {
                    "ftyp", "moov", "free", "wide", "mdat" -> "MP4"
                    else -> "unknown"
                }
            }
            val reader = ContainerLyrics(input, header)
            val lines = try {
                when (format) {
                    "FLAC" -> reader.flac()
                    "Ogg" -> reader.ogg()
                    "MP4" -> reader.boxes("", MAX_MP4)
                    else -> null
                }
            } catch (_: IOException) {
                null
            }
            report("container=$format lines=" + (lines?.size ?: 0))
            return lines
        }
    }

    private var readBudget = MAX_SCAN
    private var skipBudget = MAX_SCAN
    private var skips = 8192
    private val scratch = ByteArray(8192)

    private fun read(size: Int, bytes: ByteArray = ByteArray(size)): ByteArray {
        if (size > readBudget) throw EOFException()
        readBudget -= size
        var offset = 0
        while (offset < size) {
            val n = input.read(bytes, offset, size - offset)
            if (n <= 0) throw EOFException()
            offset += n
        }
        return bytes
    }

    private fun skip(size: Long, media: Boolean = false) {
        // InputStream 默认的 skip 会循环读取。普通流和管道不能靠它跨过大段音频。
        if (!media || !canSkipMedia()) {
            if (size > skipBudget) throw EOFException()
            skipBudget -= size
        }
        var left = size
        while (left > 0) {
            if (--skips < 0) throw EOFException()
            val n = input.skip(left)
            if (n !in 0L..left) throw EOFException()
            if (n == 0L) {
                if (left > readBudget) throw EOFException()
                val chunk = minOf(left, scratch.size.toLong()).toInt()
                read(chunk, scratch)
                left -= chunk
            } else {
                left -= n
            }
        }
    }

    private fun canSkipMedia(): Boolean = try {
        when (source) {
            is FileInputStream -> source.channel.position() >= 0
            else -> source.javaClass.getMethod("skip", java.lang.Long.TYPE).declaringClass != InputStream::class.java
        }
    } catch (_: Exception) {
        false
    }

    private fun lyrics(text: String): List<SubtitleLine>? {
        val lines = mutableListOf<String>()
        var brackets = 0
        for (raw in text.removePrefix("\uFEFF").replace('\u0000', ' ').lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            // 限制极密的换行及单行多时间标签展开的开销。
            val count = line.count { it == '[' || it == '［' }
            brackets += count
            if (lines.size >= 20000 || count > 256 || brackets > 40000) return null
            lines.add(line)
        }
        if (lines.isEmpty()) return null
        return Id3LyricsParser.timedFromUslt(lines)
            ?: lines.map { SubtitleLine(-1, Int.MAX_VALUE, it) }
    }

    private fun flac(): List<SubtitleLine>? {
        read(4)
        repeat(1024) {
            val header = ByteBuffer.wrap(read(4)).int
            val size = header and 0xFFFFFF
            val type = (header ushr 24) and 0x7F
            if (type == 4) {
                if (size > MAX_COMMENTS) return null
                return comments(ByteBuffer.wrap(read(size)))
            }
            if (header < 0) return null
            skip(size.toLong())
        }
        return null
    }

    // FLAC、Vorbis 和 Opus 共用小端长度的 UTF-8 注释列表。
    private fun comments(data: ByteBuffer): List<SubtitleLine>? {
        data.order(ByteOrder.LITTLE_ENDIAN)
        if (data.remaining() < 8) return null
        val vendor = data.int
        if (vendor !in 0..(data.remaining() - 4)) return null
        data.position(data.position() + vendor)
        val count = data.int
        if (count !in 0..minOf(16384, data.remaining() / 4)) return null
        var plain: List<SubtitleLine>? = null
        var timed: List<SubtitleLine>? = null
        var remaining = MAX_TEXT
        repeat(count) {
            if (data.remaining() < 4) return null
            val length = data.int
            if (length !in 0..data.remaining()) return null
            val start = data.position()
            val end = start + length
            data.position(end)
            if (timed != null) return@repeat
            val equal = (start until minOf(end, start + 32)).firstOrNull { data[it].toInt() == '='.code }
                ?: return@repeat
            val key = String(data.array(), start, equal - start, Charsets.US_ASCII)
            if (key.uppercase() !in lyricKeys) return@repeat
            val size = end - equal - 1
            if (size !in 1..remaining) return@repeat
            remaining -= size
            val lines = lyrics(String(data.array(), equal + 1, size, Charsets.UTF_8)) ?: return@repeat
            if (lines.first().startMs >= 0) timed = lines else if (plain == null) plain = lines
        }
        return timed ?: plain
    }

    private fun ogg(): List<SubtitleLine>? {
        var serial: Int? = null
        var sequence = 0
        var continued = false
        var expected: String? = null
        val packet = ByteArrayOutputStream()
        repeat(512) {
            val header = ByteBuffer.wrap(read(27)).order(ByteOrder.LITTLE_ENDIAN)
            if (header.int != 0x5367674f || header.get().toInt() != 0) return null
            val flags = header.get().toInt()
            val stream = header.getInt(14)
            val page = header.getInt(18)
            val lacing = read(header[26].toInt() and 255)
            if (serial == null) {
                serial = stream
                sequence = page
            }
            if (serial != stream) {
                skip(lacing.sumOf { it.toInt() and 255 }.toLong())
                return@repeat
            }
            if (page != sequence || (flags and 1 != 0) != continued) return null
            sequence++
            for (lace in lacing) {
                val size = lace.toInt() and 255
                if (size > MAX_COMMENTS - packet.size()) return null
                packet.write(read(size, scratch), 0, size)
                continued = size == 255
                if (continued) continue

                val bytes = packet.toByteArray()
                packet.reset()
                val signature = String(bytes, 0, minOf(8, bytes.size), Charsets.ISO_8859_1)
                if (expected == null && signature.startsWith("\u0001vorbis")) {
                    expected = "\u0003vorbis"
                } else if (expected == null && signature == "OpusHead") {
                    expected = "OpusTags"
                } else {
                    val prefix = when {
                        signature.startsWith("\u0003vorbis") -> "\u0003vorbis"
                        signature == "OpusTags" -> "OpusTags"
                        else -> return null
                    }
                    if (expected != null && expected != prefix) return null
                    return comments(ByteBuffer.wrap(bytes, prefix.length, bytes.size - prefix.length))
                }
            }
            if (flags and 4 != 0) return null
        }
        return null
    }

    private var boxesLeft = 4096
    private var textLeft = MAX_TEXT

    /** 仅沿 moov/[udta/]meta/ilst/©lyr/data 下钻，深度由路径限定。 */
    private fun boxes(parent: String, length: Long): List<SubtitleLine>? {
        var left = length
        while (left >= 8) {
            if (--boxesLeft < 0) throw EOFException()
            val header = read(8)
            val kind = String(header, 4, 4, Charsets.ISO_8859_1)
            val shortSize = ByteBuffer.wrap(header).int.toLong() and 0xffffffffL
            val headerSize = if (shortSize == 1L) 16L else 8L
            if (headerSize > left) throw EOFException()
            val size = when (shortSize) {
                0L -> left
                1L -> ByteBuffer.wrap(read(8)).long
                else -> shortSize
            }
            if (size !in headerSize..left) throw EOFException()
            left -= size
            val payload = size - headerSize
            when {
                parent == "" && kind == "moov" -> return boxes(kind, payload)
                parent == "moov" && kind == "udta" ||
                    parent == "meta" && kind == "ilst" ||
                    parent == "ilst" && kind == "©lyr" -> {
                    boxes(kind, payload)?.let { return it }
                }
                (parent == "moov" || parent == "udta") && kind == "meta" -> {
                    if (payload < 4) throw EOFException()
                    read(4) // FullBox 版本和标志
                    boxes(kind, payload - 4)?.let { return it }
                }
                parent == "©lyr" && kind == "data" && payload in 9L..(8L + textLeft) -> {
                    val type = ByteBuffer.wrap(read(8)).int // 类型 + 地区
                    val n = payload.toInt() - 8
                    textLeft -= n
                    val charset = when (type) {
                        0, 1 -> Charsets.UTF_8
                        2 -> Charsets.UTF_16
                        else -> null
                    }
                    if (charset == null) skip(n.toLong())
                    else lyrics(String(read(n), charset))?.let { return it }
                }
                parent == "" && kind == "mdat" -> {
                    if (left == 0L) return null
                    skip(payload, media = true)
                }
                else -> skip(payload)
            }
        }
        if (left != 0L) skip(left)
        return null
    }
}
