package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** MP3 全程走字节解析，避免把坏的 UTF-8 元数据传给原生字符串转换。 */
class Id3TagReader private constructor() {
    companion object {
        private const val MAX_TEXT = 64 * 1024
        private const val MAX_TAG = 64 * 1024 * 1024

        fun read(context: Context, uri: Uri): Pair<String?, String?> =
            try {
                context.contentResolver.openInputStream(uri)?.use { readStream(it) }
                    ?: (null to null)
            } catch (_: Exception) {
                null to null
            }

        /** 无标签正常返回空值，短读或结构损坏抛异常，让扫描器下次重试。 */
        internal fun readStream(input: InputStream): Pair<String?, String?> {
            val data = DataInputStream(input)
            val header = ByteArray(10)
            data.readFully(header)
            if (String(header, 0, 3, Charsets.US_ASCII) != "ID3") return null to null
            val major = header[3].toInt()
            val flags = header[5].toInt()
            if (major !in 2..4) throw IOException("ID3 version")
            var remaining = number(header, 6, 4, true)
            if (remaining > MAX_TAG) throw IOException("ID3 size")
            if (flags and 0x40 != 0) {
                if (major == 2 || remaining < 4) throw IOException("ID3 extension")
                data.readFully(header, 0, 4)
                remaining -= 4
                // v2.4 扩展头长度包含长度字段，v2.3 不含。
                val extra = number(header, 0, 4, major == 4) - if (major == 4) 4 else 0
                if (extra !in 0..remaining) throw IOException("ID3 extension size")
                skipFully(data, extra)
                remaining -= extra
            }

            val headerSize = if (major == 2) 6 else 10
            val idSize = if (major == 2) 3 else 4
            var title: String? = null
            var artist: String? = null
            while (remaining >= headerSize && (title == null || artist == null)) {
                data.readFully(header, 0, headerSize)
                remaining -= headerSize
                if (header[0].toInt() == 0) break
                val id = String(header, 0, idSize, Charsets.US_ASCII)
                val size = number(header, idSize, idSize, major == 4)
                if (size > remaining) throw IOException("ID3 frame size")
                remaining -= size
                val isTitle = id == "TIT2" || id == "TT2"
                val isArtist = id == "TPE1" || id == "TP1"
                if (size !in 2..MAX_TEXT || !(isTitle || isArtist)) {
                    // APIC/PIC 等帧只跳过。文件流可直接 seek，管道也无需分配整张图片。
                    skipFully(data, size)
                    continue
                }
                val bytes = ByteArray(size)
                data.readFully(bytes)
                val charset = when (bytes[0].toInt()) {
                    0 -> Charsets.ISO_8859_1
                    1 -> Charsets.UTF_16
                    2 -> Charsets.UTF_16BE
                    3 -> Charsets.UTF_8
                    else -> continue
                }
                val text = String(bytes, 1, size - 1, charset).trimEnd('\u0000')
                if (text.isBlank()) continue
                if (isTitle && title == null) title = text
                if (isArtist && artist == null) artist = text
            }
            return title to artist
        }

        private fun number(bytes: ByteArray, offset: Int, count: Int, syncSafe: Boolean): Int {
            var value = 0
            for (i in offset until offset + count) {
                val b = bytes[i].toInt() and 255
                if (syncSafe && b >= 128) throw IOException("ID3 syncsafe")
                value = (value shl (if (syncSafe) 7 else 8)) or b
            }
            if (value < 0) throw IOException("ID3 overflow")
            return value
        }

        private fun skipFully(input: DataInputStream, count: Int) {
            var left = count
            while (left > 0) {
                val skipped = input.skip(left.toLong()).toInt()
                if (skipped > 0) left -= skipped
                else {
                    // 部分 SAF 管道不支持 skip，逐字节读大 APIC 会产生大量调用。
                    val scratch = ByteArray(minOf(left, 8192))
                    while (left > 0) {
                        val n = minOf(left, scratch.size)
                        input.readFully(scratch, 0, n)
                        left -= n
                    }
                }
            }
        }
    }
}
