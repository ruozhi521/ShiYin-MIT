package com.example.subtitleplayer

import java.io.File
import java.security.MessageDigest

/** 同名词表使用不同的 token 编号，错装时模型仍能加载、时间戳也正常。 */
internal object AsrVocabulary {
    // 三种模型的配套词表。忽略换行格式和末尾换行，编号和内容必须与训练时一致。
    private val tokenDigests = mapOf(
        "zh" to "b3e385afeb87078da2f9d6349aa91db883151e16807bc8649c71e41da1909a93",
        "ja" to "2c3ac659818a48a0c04010e0593bbc4d7c8a24a054340b01131499c05fd52def",
        "ko" to "4caab96f14c9ee9bd2463c746ac9a263b64a13f3c383039b1d1a3584f111a319"
    )

    private fun digest(bytes: ByteArray): String =
        java.math.BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes))
            .toString(16).padStart(64, '0')

    fun matches(id: String, name: String, file: File): Boolean {
        if (name != "tokens.txt" && name != "bpe.model") return true
        if (file.length() !in 1L..1_048_576L) return false
        return try {
            when {
                name == "tokens.txt" -> {
                    val text = file.readText().replace("\r\n", "\n").trimEnd('\n')
                    digest(text.toByteArray()) == tokenDigests[id]
                }
                id == "zh" -> digest(file.readBytes()) ==
                    "867a7355801cb43939962ad757ba1cb7941b6171b5a6902772483b4e3a623377"
                id == "ko" -> digest(file.readBytes()) ==
                    "1491bc92c47dfda4225f5b8930fba3cfa34c3b1ccd25e7d96c630a262f3e918d"
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    // tokens.txt 的合法首行是 <blk> 0。完整下载后再按语言核验，HTML 仍会被拒绝。
    fun rejectsPrefix(name: String, first: Byte): Boolean =
        name != "tokens.txt" && first == '<'.code.toByte()

    /** 中文生僻字可能拆成多个 <0xHH>，用首字节的时间戳合成一个字再做跨窗拼接。 */
    fun decodeChinese(seq: List<Pair<Double, String>>): List<Pair<Double, String>> {
        val output = ArrayList<Pair<Double, String>>(seq.size)
        val bytes = ByteArray(4)
        var used = 0
        var expected = 0
        var start = 0.0
        for ((t, token) in seq) {
            val byte = if (token.length == 6 && token.startsWith("<0x") && token.endsWith(">"))
                token.substring(3, 5).toIntOrNull(16) else null
            if (byte == null) {
                used = 0
                val word = token.replace("▁", "").trimStart()
                if (word.isNotBlank()) output.add(t to word)
                continue
            }
            if (used == 0 || byte !in 0x80..0xbf) {
                used = 0
                start = t
                expected = when (byte) {
                    in 0..0x7f -> 1
                    in 0xc2..0xdf -> 2
                    in 0xe0..0xef -> 3
                    in 0xf0..0xf4 -> 4
                    else -> continue
                }
            }
            bytes[used++] = byte.toByte()
            if (used == expected) {
                val text = String(bytes, 0, used, Charsets.UTF_8)
                if ('\uFFFD' !in text && text.none { it.isISOControl() }) output.add(start to text)
                used = 0
            }
        }
        return output
    }
}
