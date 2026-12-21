package com.example.subtitleplayer

import java.io.File
import java.security.MessageDigest

/** 仅内置中文权重支持跨请求续传。按仓库 LFS 摘要验证组装后的完整文件。 */
internal object ChineseAsrFiles {
    private val weights = mapOf(
        "encoder-epoch-20-avg-1.int8.onnx" to (69_037_476L to
            "6dd1748110f55cb7e9ce00a6abd4b96959fa3f2a25a20d0c52184dd1eb8c9ece"),
        "decoder-epoch-20-avg-1.onnx" to (5_165_142L to
            "f6bbd5fc9cfa2c69988fafb63e5ccd50756134993eb6c23d89887d81e7f7896c"),
        "joiner-epoch-20-avg-1.onnx" to (4_104_454L to
            "1a0840611336bf90d502b12d21766340fb830895a6304ec5d20d5c83dbd2c8a0"),
        "joiner-epoch-20-avg-1.int8.onnx" to (1_033_479L to
            "fc04f95a7c184390f48a64eab541f7bcab7c856b5df03bf67f227d1c74b49f99")
    )

    fun size(name: String): Long? = weights[name]?.first

    /** 镜像若忽略 Range 返回 200 就从头写。206 的起点必须和本地长度一致。 */
    fun writeOffset(requested: Long, code: Int, range: String?, size: Long): Long? {
        if (code == 200) return 0L
        if (code != 206) return null
        val match = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
            .matchEntire(range?.trim() ?: return null) ?: return null
        val (start, end, total) = match.destructured
        if (total.toLongOrNull() != size || start.toLongOrNull() != requested ||
            (end.toLongOrNull() ?: return null) !in requested until size) return null
        return requested
    }

    fun matches(name: String, file: File): Boolean {
        val (size, sha) = weights[name] ?: return true
        if (file.length() != size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return java.math.BigInteger(1, digest.digest()).toString(16).padStart(64, '0') == sha
    }
}
