package com.example.subtitleplayer

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/** 解码仅用于显示和定位。校准只拼接原始字节，不能把猜测的编码写回正文。 */
internal class LyricDocument private constructor(
    private val bytes: ByteArray,
    val text: String,
    private val encoding: Charset?,
    private val bom: Int,
    private val ambiguous: Boolean = false
) {
    companion object {
        private val offset = Regex("""[ \t]*\[[ \t]*offset[ \t]*[:：][ \t]*([+-]?[0-9]+)[ \t]*][ \t]*""",
            RegexOption.IGNORE_CASE)
        private val offsetStart = Regex("""\[\s*offset\b""", RegexOption.IGNORE_CASE)
        private val newline = Regex("""\r\n?|\n""")

        fun read(bytes: ByteArray): LyricDocument {
            fun starts(vararg prefix: Int) = bytes.size >= prefix.size &&
                prefix.indices.all { bytes[it] == prefix[it].toByte() }
            fun decode(cs: Charset, start: Int = 0): String? = try {
                cs.newDecoder().decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
            } catch (_: CharacterCodingException) { null }

            fun marked(cs: Charset, start: Int): LyricDocument {
                val decoded = decode(cs, start)
                return LyricDocument(bytes, decoded ?: String(bytes, start, bytes.size - start, cs),
                    if (decoded == null) null else cs, start)
            }
            when {
                starts(255, 254, 0, 0) || starts(0, 0, 254, 255) ->
                    return LyricDocument(bytes, "", null, 0)
                starts(239, 187, 191) -> return marked(Charsets.UTF_8, 3)
                starts(255, 254) -> return marked(Charsets.UTF_16LE, 2)
                starts(254, 255) -> return marked(Charsets.UTF_16BE, 2)
            }
            decode(Charsets.UTF_8)?.let { return LyricDocument(bytes, it, Charsets.UTF_8, 0) }
            val gbk = charset("GBK")
            val sjis = charset("Shift_JIS")
            val cn = decode(gbk)
            val jp = decode(sjis)
            // 两者都能解时，假名只作显示提示，不能据此决定改写编码。
            val uncertain = cn != null && jp != null && cn != jp
            if (jp != null && (cn == null || jp.any { it in 'ぁ'..'ヿ' } && cn.none { it in 'ぁ'..'ヿ' }))
                return LyricDocument(bytes, jp, sjis, 0, uncertain)
            return LyricDocument(bytes, cn ?: String(bytes, gbk), if (cn == null) null else gbk, 0, uncertain)
        }
    }

    private fun checkedEncoding(): Charset {
        check(encoding != null && text.none { it == '\uFFFD' || it < ' ' && it !in "\r\n\t" }) {
            "歌词编码不支持或文件已损坏，已保留原稿"
        }
        return encoding
    }

    fun editLine(index: Int, value: String): ByteArray {
        val lines = text.lines()
        val raw = checkNotNull(lines.getOrNull(index)) { "无法定位原文，已保留原稿" }
        val edit = LyricEditRules.replaceLineAt(raw, 0, value)
        check(edit is LyricEditRules.Result.Ok) { "无法定位原文，已保留原稿" }
        val start = if (index == 0) 0 else newline.findAll(text).elementAt(index - 1).range.last + 1
        return encodeEdit(text.replaceRange(start, start + raw.length, edit.text))
    }

    private fun encodeEdit(edited: String): ByteArray {
        val cs = checkedEncoding()
        check(!ambiguous) { "无法区分 GBK 与 Shift_JIS，请确认编码并转为 UTF-8 后再编辑" }
        fun encode(value: String) = bytes.copyOf(bom) + value.toByteArray(cs)
        check(encode(text).contentEquals(bytes)) { "原稿无法无损转码，已取消保存" }
        val next = encode(edited)
        val decoded = read(next)
        check(decoded.text == edited && decoded.encoding != null && '\uFFFD' !in edited) {
            "原编码无法无损保存修改，已保留原稿"
        }
        return next
    }

    fun withOffset(extra: Int): ByteArray {
        if (extra == 0) return bytes
        val cs = checkedEncoding()
        check(LyricOffset.hasTimeTag(text)) { "无有效 LRC 时间标签，已保留本机校准" }
        val target = SubtitleParser.detectOffset(text).toLong() + extra
        val unsupported = "文件时间标签格式特殊，已保留本机校准"
        check(target in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { unsupported }

        val out = ByteArrayOutputStream(bytes.size)
        var copied = bom
        var copiedChars = 0
        out.write(bytes, 0, bom)
        var found = false
        var start = 0
        // 只接受独占一行的元数据。按原编码核对边界，行内同名文字绝不删除。
        for (end in newline.findAll(text).map { it.range.last + 1 } + sequenceOf(text.length)) {
            val line = text.substring(start, end).trimEnd('\r', '\n')
            if (offsetStart.containsMatchIn(line)) {
                val match = checkNotNull(offset.matchEntire(line)) { unsupported }
                val number = match.groups[1]!!
                check(number.value.toIntOrNull() != null) { unsupported }
                val update = !found && target != 0L
                val from = if (update) start + number.range.first else start
                val to = if (update) start + number.range.last + 1 else end
                val prefix = text.substring(copiedChars, to).toByteArray(cs)
                check(prefix.size <= bytes.size - copied && prefix.indices.all { prefix[it] == bytes[copied + it] }) {
                    unsupported
                }
                val until = copied + prefix.size
                val at = until - text.substring(from, to).toByteArray(cs).size
                out.write(bytes, copied, at - copied)
                if (update) out.write(target.toString().toByteArray(cs))
                copied = until
                copiedChars = to
                found = true
            }
            start = end
        }
        if (!found) {
            val eol = newline.find(text)?.value ?: "\n"
            out.write("[offset:$target]$eol".toByteArray(cs))
        }
        out.write(bytes, copied, bytes.size - copied)
        val next = out.toByteArray()
        val after = read(next).text
        val before = SubtitleParser.parse(text)
        check(before.isNotEmpty() && before.all {
            it.endMs == Int.MAX_VALUE && it.startMs.toLong() + extra in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
        } && SubtitleParser.detectOffset(after).toLong() == target &&
            SubtitleParser.parse(after) == LyricOffset.applyToLines(before, extra)) { unsupported }
        return next
    }
}
