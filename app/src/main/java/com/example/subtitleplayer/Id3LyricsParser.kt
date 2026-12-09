package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import java.io.InputStream
import java.nio.charset.Charset

/**
 * 解析 MP3 ID3v2 标签中的内嵌歌词：
 * - USLT（未同步歌词）：纯文本，无时间戳 → 行 startMs = -1（静态展示，不可跳转）
 * - SYLT（同步歌词）：带毫秒时间戳 → 转为可跳转的 SubtitleLine
 * 解析失败或没有歌词时返回 null（调用方走外部 .lrc/.vtt）。
 */
object Id3LyricsParser {

    private const val MAX_PIC_BYTES = 16 * 1024 * 1024
    private const val MAX_TAG_BYTES = MAX_PIC_BYTES
    private const val MAX_LYRIC_FRAME_BYTES = 2 * 1024 * 1024

    /**
     * 帧边界坏掉时最多重新同步几次（3.1.5）。
     *
     * 上限是为了防御「整块都是垃圾」的文件：不限次数的话，一个 2 MB 的坏标签会
     * 逐字节扫完，在主线程/后台都可能卡住。正常文件坏一两个帧就该恢复了。
     */
    private const val MAX_RESYNC = 256

    fun parse(context: Context, uri: Uri): List<SubtitleLine>? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input -> parseStream(input) { PlaybackLog.log("embedded lyric: $it") } }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 提取 ID3v2 APIC 帧中的内嵌封面（字节）。
     * MediaMetadataRetriever.embeddedPicture 对高分辨率封面可能返回 null，
     * 此方法作为兜底直接解析文件头的 APIC 帧。
     */
    fun extractEmbeddedPicture(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input -> extractPicture(input) }
        } catch (e: Exception) {
            null
        }
    }

    private fun extractPicture(input: InputStream): ByteArray? {
        val header = ByteArray(10)
        if (!readFully(input, header)) return null
        if (header[0] != 'I'.code.toByte() ||
            header[1] != 'D'.code.toByte() ||
            header[2] != '3'.code.toByte()
        ) {
            return null
        }
        val major = header[3].toInt() and 0xFF
        if (major != 2 && major != 3 && major != 4) return null
        // v2.2 用普通大端 4 字节；v2.3+ 用 synchsafe。
        val tagSize = if (major == 2) {
            ((header[6].toInt() and 0xFF) shl 24) or
                ((header[7].toInt() and 0xFF) shl 16) or
                ((header[8].toInt() and 0xFF) shl 8) or
                (header[9].toInt() and 0xFF)
        } else synchsafe(header, 6)
        if (tagSize <= 0 || tagSize > MAX_PIC_BYTES) return null
        val body = ByteArray(tagSize)
        val got = readFullyLen(input, body)
        if (got < 10) return null
        return findPicture(body, got, major)
    }

    private fun findPicture(body: ByteArray, len: Int, major: Int): ByteArray? {
        var off = 0
        // 扩展头（flags bit6）：v2.3 普通字节序、v2.4 synchsafe，大小含自身。
        // 无扩展头时 body 起始是帧 id（4 字母，转数值巨大），会被 < len-10 校验挡下，安全。
        if (major == 4) {
            val extSize = synchsafe(body, 0)
            if (extSize > 0 && extSize < len - 10) off = extSize
        } else if (major == 3) {
            val extSize = ((body[0].toInt() and 0xFF) shl 24) or
                ((body[1].toInt() and 0xFF) shl 16) or
                ((body[2].toInt() and 0xFF) shl 8) or
                (body[3].toInt() and 0xFF)
            if (extSize in 4 until len - 10) off = extSize
        }
        if (major == 2) {
            // ID3v2.2：帧 id 3 字符、大小 3 字节、无 flags；封面帧为 PIC
            while (off + 6 <= len) {
                val id3 = String(body, off, 3, Charsets.ISO_8859_1)
                var valid = true
                for (k in 0 until 3) {
                    val b = body[off + k].toInt() and 0xFF
                    if (b < 0x20 || b > 0x7E) {
                        valid = false
                        break
                    }
                }
                if (!valid) break
                val size = ((body[off + 3].toInt() and 0xFF) shl 16) or
                    ((body[off + 4].toInt() and 0xFF) shl 8) or
                    (body[off + 5].toInt() and 0xFF)
                off += 6
                if (size <= 0 || off + size > len) break
                if (id3 == "PIC") {
                    return parsePicV22(body, off, size)
                }
                off += size
            }
            return null
        }
        while (off + 10 <= len) {
            val id = String(body, off, 4, Charsets.ISO_8859_1)
            // 帧 id 校验：4 个可打印字符（0x20~0x7E），padding 全 0 时停止
            var valid = true
            for (k in 0 until 4) {
                val b = body[off + k].toInt() and 0xFF
                if (b < 0x20 || b > 0x7E) {
                    valid = false
                    break
                }
            }
            if (!valid) break
            val size = if (major == 4) {
                synchsafe(body, off + 4)
            } else {
                ((body[off + 4].toInt() and 0xFF) shl 24) or
                    ((body[off + 5].toInt() and 0xFF) shl 16) or
                    ((body[off + 6].toInt() and 0xFF) shl 8) or
                    (body[off + 7].toInt() and 0xFF)
            }
            off += 10
            if (size <= 0 || off + size > len) break
            if (id == "APIC") {
                return parseApicData(body, off, size)
            }
            off += size
        }
        return null
    }

    /** APIC 帧体：encoding(1) + mime(0 结尾) + 图片类型(1) + 描述(0 结尾) + 图片数据。 */
    private fun parseApicData(body: ByteArray, start: Int, size: Int): ByteArray? {
        if (size < 6) return null
        val encoding = body[start].toInt() and 0xFF
        var i = start + 1
        var mimeEnd = -1
        while (i < start + size) {
            if (body[i] == 0.toByte()) {
                mimeEnd = i
                break
            }
            i++
        }
        if (mimeEnd < 0) return null
        i = mimeEnd + 1 + 1 // mime 结束符 + 图片类型
        val term = if (encoding == 1 || encoding == 2) 2 else 1
        while (i + term <= start + size) {
            var found = true
            for (k in 0 until term) {
                if (body[i + k] != 0.toByte()) {
                    found = false
                    break
                }
            }
            if (found) break
            i++
        }
        i += term
        if (i >= start + size) return null
        return body.copyOfRange(i, start + size)
    }

    /** PIC 帧体（v2.2）：encoding(1) + image_format(3,如 JPG) + 图片类型(1) + 描述(0 结尾) + 图片数据。 */
    private fun parsePicV22(body: ByteArray, start: Int, size: Int): ByteArray? {
        if (size < 6) return null
        val encoding = body[start].toInt() and 0xFF
        var i = start + 1 + 3 + 1 // encoding + image_format(3) + type(1)
        val term = if (encoding == 1 || encoding == 2) 2 else 1
        while (i + term <= start + size) {
            var found = true
            for (k in 0 until term) {
                if (body[i + k] != 0.toByte()) {
                    found = false
                    break
                }
            }
            if (found) break
            i++
        }
        i += term
        if (i >= start + size) return null
        return body.copyOfRange(i, start + size)
    }

    /**
     * 提取 FLAC 内嵌封面（METADATA_BLOCK_PICTURE，type 6）。
     * FLAC 封面在文件头 metadata 块，MediaMetadataRetriever 对高分辨率可能返回 null。
     */
    fun extractFlacPicture(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input -> extractFlac(input) }
        } catch (e: Exception) {
            null
        }
    }

    private fun extractFlac(input: InputStream): ByteArray? {
        val magic = ByteArray(4)
        if (!readFully(input, magic)) return null
        if (String(magic, Charsets.ISO_8859_1) != "fLaC") return null
        var last = false
        var picData: ByteArray? = null
        while (!last) {
            val head = ByteArray(4)
            if (!readFully(input, head)) break
            last = (head[0].toInt() and 0x80) != 0
            val type = head[0].toInt() and 0x7F
            val len = ((head[1].toInt() and 0xFF) shl 16) or
                ((head[2].toInt() and 0xFF) shl 8) or
                (head[3].toInt() and 0xFF)
            if (len < 0 || len > MAX_PIC_BYTES) break
            if (type == 6) {
                val data = ByteArray(len)
                if (!readFully(input, data)) break
                picData = parseFlacPicture(data)
                break
            } else {
                if (!skipFully(input, len)) break
            }
        }
        return picData
    }

    private fun skipFully(input: InputStream, n: Int): Boolean {
        var left = n
        val buf = ByteArray(4096)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(left, buf.size))
            if (r < 0) return false
            left -= r
        }
        return true
    }

    /** PICTURE 块：type(4) + mimeLen(4) + mime + descLen(4) + desc + w/h/depth/colors(各4) + dataLen(4) + data。 */
    private fun parseFlacPicture(data: ByteArray): ByteArray? {
        var off = 0
        fun u32(): Long {
            if (off + 4 > data.size) return -1
            val v = ((data[off].toLong() and 0xFF) shl 24) or
                ((data[off + 1].toLong() and 0xFF) shl 16) or
                ((data[off + 2].toLong() and 0xFF) shl 8) or
                (data[off + 3].toLong() and 0xFF)
            off += 4
            return v
        }
        if (u32() < 0) return null
        val mimeLen = u32()
        if (mimeLen < 0 || off + mimeLen > data.size) return null
        off += mimeLen.toInt()
        val descLen = u32()
        if (descLen < 0 || off + descLen > data.size) return null
        off += descLen.toInt()
        u32(); u32(); u32(); u32() // width height depth colors
        val dataLen = u32()
        if (dataLen < 0 || off + dataLen > data.size) return null
        return data.copyOfRange(off, off + dataLen.toInt())
    }

    /** 只读文件头部：ID3v2 标签位于文件最前，无需读取整个音频文件。 */
    internal fun parseStream(input: InputStream, report: (String) -> Unit = {}): List<SubtitleLine>? {
        val header = ByteArray(10)
        if (!readFully(input, header)) return null
        if (header[0] != 'I'.code.toByte() ||
            header[1] != 'D'.code.toByte() ||
            header[2] != '3'.code.toByte()
        ) {
            val magic = header.copyOfRange(0, 4).toString(Charsets.ISO_8859_1)
            val container = when { magic == "fLaC" -> "FLAC"; magic == "OggS" -> "Ogg"; magic == "RIFF" -> "RIFF"; String(header, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> "MP4"; else -> "unknown" }
            report("container=$container: no leading ID3 tag")
            return null
        }
        val major = header[3].toInt() and 0xFF
        // 3.1.5：补上 v2.2。
        //
        // 之前只认 3/4，v2.2 的标签在**这一步就被整个丢掉** —— 粉丝「内嵌歌词
        // 读取异常，完全不全」的一部分就是这类老文件：能读出标题歌手，却一个字歌词都没有。
        // （同文件的 [extractPicture] 早就支持 v2.2 的 PIC 帧，只有歌词这条路径漏了。）
        if (major != 2 && major != 3 && major != 4) return null
        val tagSize = synchsafe(header, 6)
        report("ID3v2.$major tagBytes=$tagSize")
        if (tagSize <= 0 || tagSize > MAX_TAG_BYTES) { report("invalid or oversized tag"); return null }

        val body = ByteArray(tagSize)
        val got = readFullyLen(input, body)
        if (got < 10) return null
        // 3.1.5：整标签 unsynchronisation（header flags bit7）。
        //
        // 开了这个标志时，写入方会把所有 `0xFF 0x00` 写成 `0xFF`，读回来必须先还原，
        // 否则帧边界整体错位 —— 越界后旧实现直接 break，结果就是「歌词读出几句就没了」。
        val flags = header[5].toInt() and 0xFF
        val decoded = if ((flags and 0x80) != 0) deUnsynchronise(body, got) else body to got
        val bytes = decoded.first
        val len = decoded.second
        val start = if ((flags and 0x40) == 0) 0 else when (major) {
            3 -> {
                if (len < 10) return null
                val size = java.nio.ByteBuffer.wrap(bytes).int
                if (size !in 6..(len - 4)) return null
                size + 4 // v2.3 excludes the size field itself
            }
            4 -> {
                val size = synchsafe(bytes, 0)
                if (size !in 6..len) return null
                size // v2.4 includes the size field
            }
            else -> return null // v2.2 compression
        }
        return parseBody(bytes, len, major, start, report).also { report("lines=${it?.size ?: 0}") }
    }

    /**
     * 还原 unsynchronisation：把 `0xFF 0x00` 折回 `0xFF`（3.1.5）。
     *
     * 只处理「FF 后面跟 00」这一种 —— 按 ID3 规范，写入方在这种位置插入 00 正是为了
     * 让字节流不出现假的帧同步标记，反向操作就是把它去掉。
     *
     * @return 新数组（可能更短）与实际长度
     */
    internal fun deUnsynchronise(data: ByteArray, len: Int): Pair<ByteArray, Int> {
        val out = ByteArray(len)
        var w = 0
        var r = 0
        while (r < len) {
            out[w++] = data[r]
            if (data[r] == 0xFF.toByte() && r + 1 < len && data[r + 1] == 0.toByte()) {
                r += 2 // 跳过被插入的 00
            } else {
                r++
            }
        }
        return out to w
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun readFullyLen(input: InputStream, buf: ByteArray): Int {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    /**
     * 遍历标签体里的帧，收集歌词。
     *
     * ## 3.1.5 改了两件事
     *
     * ### 1. 支持 ID3v2.2
     *
     * v2.2 的帧头是 **id(3) + size(3)**，没有 flags，而 v2.3/2.4 是 id(4) + size(4) + flags(2)。
     * 之前这里一律按 v2.3 的 10 字节读，v2.2 文件读完第一个帧就错位 → 一句歌词都取不到。
     * 帧 id 也不同：v2.2 的歌词帧叫 `ULT` / `SLT`（v2.3 起才改名 `USLT` / `SYLT`）。
     *
     * ### 2. 坏帧不再 `break`（这是「歌词读出来不全」的主因）
     *
     * 旧实现在帧大小越界时直接 `break`，于是**一个坏帧会让它后面所有帧一起消失**。
     * 现实里这种文件很多：某些转码工具写了错的帧长度、或者帧被截断。
     * 粉丝看到的就是「内嵌歌词读取异常，完全不全」—— 前面几句有，后面全没。
     *
     * 现在改为**重新同步**：从下一字节起找下一个合法帧头继续读，最多重试 [MAX_RESYNC] 次。
     * 找不到就只能停（再往下就是音频数据，硬扫会误命中）。
     */
    internal fun parseBody(body: ByteArray, bodyLen: Int, major: Int, start: Int = 0, report: (String) -> Unit = {}): List<SubtitleLine>? {
        val usltLines = mutableListOf<String>()
        // v2.2 无时间戳的歌词也先收着：万一里面其实是 LRC，[timedFromUslt] 会转成带时间的行
        val syltLines = mutableListOf<SubtitleLine>()
        val idLen = if (major == 2) 3 else 4
        val headLen = if (major == 2) 6 else 10
        var pos = start
        var resyncs = 0
        while (pos + headLen <= bodyLen) {
            if (body[pos] == 0.toByte()) break // padding 开始
            if (!isFrameId(body, pos, idLen)) {
                // 帧边界坏了：向后找下一个合法帧头，而不是丢弃后面全部内容
                val next = findNextFrameId(body, pos + 1, bodyLen, idLen) ?: break
                if (++resyncs > MAX_RESYNC) break
                pos = next
                continue
            }
            val frameId = String(body, pos, idLen, Charsets.ISO_8859_1)
            val frameSize = when {
                idLen == 3 -> ((body[pos + 3].toInt() and 0xFF) shl 16) or
                    ((body[pos + 4].toInt() and 0xFF) shl 8) or
                    (body[pos + 5].toInt() and 0xFF)
                major == 4 -> synchsafeRaw(
                    intArrayOf(
                        body[pos + 4].toInt() and 0xFF,
                        body[pos + 5].toInt() and 0xFF,
                        body[pos + 6].toInt() and 0xFF,
                        body[pos + 7].toInt() and 0xFF
                    )
                )
                else -> ((body[pos + 4].toInt() and 0xFF) shl 24) or
                    ((body[pos + 5].toInt() and 0xFF) shl 16) or
                    ((body[pos + 6].toInt() and 0xFF) shl 8) or
                    (body[pos + 7].toInt() and 0xFF)
            }
            val dataStart = pos + headLen
            // ⚠️ 必须用减法比较，不能写 `dataStart + frameSize > bodyLen`。
            //
            // 坏帧里的长度字段经常是垃圾值（0x7FFFFFFF 这类）。加法会**整数溢出成负数**，
            // 于是越界判断失效，下一行 `ByteArray(frameSize)` 直接尝试分配 2 GB → OOM 崩溃。
            // 这正是「内嵌歌词读取异常」里最恶劣的一种：不是读不出，是把 App 打挂。
            if (frameSize <= 0 || frameSize > bodyLen - dataStart) {
                // 这个帧的长度不可信 —— 重新同步，别把后面还有的歌词帧一起丢掉
                val next = findNextFrameId(body, pos + 1, bodyLen, idLen) ?: break
                if (++resyncs > MAX_RESYNC) break
                pos = next
                continue
            }
            pos = dataStart + frameSize
            if (frameId != "USLT" && frameId != "SYLT" && frameId != "ULT" && frameId != "SLT") continue
            report("frame=$frameId bytes=$frameSize")
            if (frameSize > MAX_LYRIC_FRAME_BYTES) continue
            val data = body.copyOfRange(dataStart, pos)
            when (frameId) {
                // ULT / SLT 是 v2.2 的旧名，v2.3 起才叫 USLT / SYLT
                "USLT", "ULT" -> parseUslt(data)?.let { lines ->
                    val timed = timedFromUslt(lines)
                    if (timed != null) syltLines.addAll(timed) else usltLines.addAll(lines)
                }
                "SYLT", "SLT" -> parseSylt(data)?.let { syltLines.addAll(it) }
            }
        }
        if (syltLines.isNotEmpty()) return syltLines
        if (usltLines.isNotEmpty()) {
            return usltLines.map { SubtitleLine(-1, Int.MAX_VALUE, it) }
        }
        return null
    }

    /** 该位置是否是合法帧 id（v2.3/2.4 为 4 个可打印字符，v2.2 为 3 个）。 */
    private fun isFrameId(body: ByteArray, pos: Int, idLen: Int): Boolean {
        if (pos + idLen > body.size) return false
        for (k in 0 until idLen) {
            val b = body[pos + k].toInt() and 0xFF
            // 只认 A-Z0-9：真实帧 id 全在这个范围内，而音频数据里几乎不出现连续的大写字母
            val ok = (b in 0x41..0x5A) || (b in 0x30..0x39)
            if (!ok) return false
        }
        return true
    }

    /**
     * 从 [from] 起找下一个**看起来可信**的帧头。
     *
     * 除了 id 合法，还要求该帧的长度能落进标签体内 —— 只查 id 的话，
     * 很可能命中某段文本里恰好是大写字母的四个字节，然后又错位一次。
     */
    private fun findNextFrameId(body: ByteArray, from: Int, bodyLen: Int, idLen: Int): Int? {
        val headLen = if (idLen == 3) 6 else 10
        var p = from
        while (p + headLen <= bodyLen) {
            if (isFrameId(body, p, idLen)) {
                if (idLen == 3) {
                    val size = ((body[p + 3].toInt() and 0xFF) shl 16) or
                        ((body[p + 4].toInt() and 0xFF) shl 8) or
                        (body[p + 5].toInt() and 0xFF)
                    if (size > 0 && p + headLen + size <= bodyLen) return p
                } else {
                    // 重同步时不知道是 v2.3（大端）还是 v2.4（synchsafe），两种都试。
                    // 只试一种的话，v2.4 文件里 synchsafe 大小按大端解释会偏大数倍，
                    // 于是每次都被判成「越界」而错过真正的帧头。
                    val big = ((body[p + 4].toInt() and 0xFF) shl 24) or
                        ((body[p + 5].toInt() and 0xFF) shl 16) or
                        ((body[p + 6].toInt() and 0xFF) shl 8) or
                        (body[p + 7].toInt() and 0xFF)
                    if (big > 0 && p + headLen + big <= bodyLen) return p
                    val synch = synchsafeRaw(
                        intArrayOf(
                            body[p + 4].toInt() and 0xFF,
                            body[p + 5].toInt() and 0xFF,
                            body[p + 6].toInt() and 0xFF,
                            body[p + 7].toInt() and 0xFF
                        )
                    )
                    if (synch > 0 && p + headLen + synch <= bodyLen) return p
                }
            }
            p++
        }
        return null
    }

    /**
     * USLT 里的正文若其实是 LRC（带时间戳），转成带时间的行（3.1.5）。
     *
     * 粉丝「内嵌歌词读取异常……时间戳也被当歌词内容读进去了，导致无法滚动」就是这条：
     * 很多文件把整份 LRC 塞进 USLT，而 USLT 按规范是「无时间戳的纯文本」，
     * 旧实现于是照单全收 → 每行 `startMs = -1` → 判为静态歌词 → 永不滚动，
     * 时间戳字符串还留在正文里显示出来。
     *
     * @return 带时间戳的行；不是 LRC 时返回 null（调用方按纯文本处理）
     */
    internal fun timedFromUslt(lines: List<String>): List<SubtitleLine>? {
        if (lines.isEmpty()) return null
        val text = lines.joinToString("\n")
        // 没有时间标签就不是 LRC，省掉一次完整解析（USLT 纯文本占多数）
        if (!SubtitleParser.hasTimestamp(text)) return null
        val parsed = SubtitleParser.parse(text)
        // SubtitleParser 认不出时会退回 parsePlainText（每行给 4 秒假时间），
        // 那种结果比静态展示更糟：时间全是编的，滚动会完全错位。必须排除。
        if (parsed.isEmpty() || parsed[0].startMs < 0) return null
        return parsed
    }

    /** USLT: encoding(1) + lang(3) + descriptor\0 + lyrics text */
    internal fun parseUslt(data: ByteArray): List<String>? {
        if (data.size < 5) return null
        val encoding = data[0].toInt() and 0xFF
        val descEnd = findTerminator(data, 4, encoding)
        if (descEnd < 0) return null
        val text = decodeText(data, descEnd + terminatorLen(encoding), data.size, encoding)
            .replace("\u0000", " ")
            .trim()
        if (text.isEmpty()) return null
        return text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** SYLT: encoding(1) + lang(3) + format(1) + type(1) + descriptor\0 + [text\0 + ts(4)]* */
    internal fun parseSylt(data: ByteArray): List<SubtitleLine>? {
        if (data.size < 7) return null
        val encoding = data[0].toInt() and 0xFF
        val format = data[4].toInt() and 0xFF
        if (format != 2) return null // 1 是 MPEG 帧序号，2 才是毫秒
        val descEnd = findTerminator(data, 6, encoding)
        if (descEnd < 0) return null

        val out = mutableListOf<SubtitleLine>()
        var pos = descEnd + terminatorLen(encoding)
        val tlen = terminatorLen(encoding)
        while (pos + 4 <= data.size) {
            val textEnd = findTerminator(data, pos, encoding)
            if (textEnd < 0 || textEnd + tlen + 4 > data.size) break
            val text = decodeText(data, pos, textEnd, encoding).trim()
            val ts = ((data[textEnd + tlen].toInt() and 0xFF) shl 24) or
                ((data[textEnd + tlen + 1].toInt() and 0xFF) shl 16) or
                ((data[textEnd + tlen + 2].toInt() and 0xFF) shl 8) or
                (data[textEnd + tlen + 3].toInt() and 0xFF)
            if (text.isNotEmpty()) {
                out.add(SubtitleLine(ts, Int.MAX_VALUE, text))
            }
            pos = textEnd + tlen + 4
        }
        if (out.isEmpty()) return null
        // 补齐 endMs
        for (i in 0 until out.size - 1) {
            out[i] = SubtitleLine(out[i].startMs, out[i + 1].startMs - 1, out[i].text)
        }
        return out
    }

    // ---------- helpers ----------

    private fun synchsafe(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0x7F) shl 21) or
            ((b[offset + 1].toInt() and 0x7F) shl 14) or
            ((b[offset + 2].toInt() and 0x7F) shl 7) or
            (b[offset + 3].toInt() and 0x7F)

    private fun synchsafeRaw(raw: IntArray): Int =
        ((raw[0] and 0x7F) shl 21) or ((raw[1] and 0x7F) shl 14) or
            ((raw[2] and 0x7F) shl 7) or (raw[3] and 0x7F)

    /** 查找文本终结符（encoding 0/3 单字节 0x00；1/2 UTF-16 双字节 0x00 0x00），返回索引或 -1 */
    private fun findTerminator(data: ByteArray, from: Int, encoding: Int): Int {
        val wide = encoding == 1 || encoding == 2
        var i = from
        while (i + (if (wide) 1 else 0) < data.size) {
            if (data[i].toInt() == 0) {
                if (!wide) return i
                if (i + 1 < data.size && data[i + 1].toInt() == 0) return i
                i++
            } else {
                i++
            }
        }
        return -1
    }

    private fun terminatorLen(encoding: Int): Int =
        if (encoding == 1 || encoding == 2) 2 else 1

    private fun decodeText(data: ByteArray, from: Int, to: Int, encoding: Int): String {
        if (to <= from) return ""
        val len = to - from
        val sub = ByteArray(len)
        System.arraycopy(data, from, sub, 0, len)
        return try {
            when (encoding) {
                0 -> String(sub, Charset.forName("ISO-8859-1"))
                1 -> String(sub, Charset.forName("UTF-16")) // 自动处理 BOM
                2 -> String(sub, Charset.forName("UTF-16BE"))
                else -> String(sub, Charset.forName("UTF-8"))
            }
        } catch (e: Exception) {
            ""
        }
    }
}
