package com.example.subtitleplayer

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** 每首音频一个目录。只有 current.lrc 参与播放和补写。 */
internal class LyricFiles(private val root: File, val uri: String, val audioName: String) {
    private val key = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    private val dir = File(root, "tracks/$key")
    val current = File(dir, "current.lrc")
    val stem = audioName.substringBeforeLast('.')
    val legacy: File? get() = stem.takeIf {
        it.isNotBlank() && '/' !in it && '\\' !in it
    }?.let { File(root, "$it.lrc").takeIf(File::isFile) }

    /** 与曲库的双重去扩展名规则保持一致，自动补写要检查全部别名。 */
    fun matchesSubtitle(name: String): Boolean {
        if (name.substringAfterLast('.').lowercase() !in subtitleExtensions) return false
        val base = name.substringBeforeLast('.')
        return listOf(base, base.substringBeforeLast('.')).any {
            it.equals(stem, true) || it.equals(audioName, true)
        }
    }

    fun sharesIndexWith(name: String): Boolean {
        if (name.substringAfterLast('.').lowercase() in subtitleExtensions) return false
        val other = name.substringBeforeLast('.')
        return other.equals(stem, true) || other.equals(stem.substringBeforeLast('.'), true)
    }

    fun newVersion(kind: String) = File(dir, "$kind-${UUID.randomUUID()}.lrc")

    fun history(): List<File> = (dir.listFiles().orEmpty().filter {
        it.isFile && it != current && it.extension == "lrc"
    } + listOfNotNull(legacy)).sortedByDescending { it.lastModified() }

    fun save(file: File, bytes: ByteArray) {
        require(file.parentFile == dir)
        dir.mkdirs()
        val info = File(dir, "audio.txt")
        if (!info.exists()) atomicWrite(info, "$uri\n$audioName".toByteArray())
        check(info.bufferedReader().use { it.readLine() } == uri)
        atomicWrite(file, bytes)
    }

    /** 仅凭播放队列无法排除别的专辑里还有同名音轨。调用者须提供完整曲库。 */
    fun migrate(candidates: List<String>) = synchronized(lock) {
        val old = legacy ?: return@synchronized
        val owners = candidates.distinct()
        // 曾经见过歧义的旧文件只能由用户认领，移除一个目录后也不能自动改判。
        val ambiguous = File(root, "${old.name}.ambiguous")
        if (owners.size > 1) ambiguous.createNewFile()
        if (current.exists() || ambiguous.exists() || owners.singleOrNull() != uri) return@synchronized
        if (stem.endsWith(".双语") || stem.endsWith(".译文")) return@synchronized
        val bytes = old.readBytes()
        if (bytes.toString(Charsets.UTF_8).isBlank()) return@synchronized
        save(current, bytes)
        // 迁移后保留原始字节作为备份，避免下次曲库变化时再次认领。
        Files.move(old.toPath(), newVersion("backup").toPath())
        Unit
    }

    companion object {
        private val subtitleExtensions = setOf("lrc", "vtt", "srt", "txt")
        val lock = Any()

        fun atomicWrite(file: File, bytes: ByteArray) {
            val tmp = File.createTempFile("lrc", ".tmp", file.parentFile)
            try {
                FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                check(tmp.readBytes().contentEquals(bytes))
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }
}

/** 对不支持原子替换的文档也保留原始字节。失败时尽力回滚，备份始终可手动恢复。 */
internal fun replaceLyric(
    expected: ByteArray, next: ByteArray, read: () -> ByteArray,
    backup: (ByteArray) -> Unit, write: (ByteArray) -> Unit
) = synchronized(LyricFiles.lock) {
    check(next.isNotEmpty()) { "歌词为空，已停止保存" }
    check(read().contentEquals(expected)) { "歌词已变化，请刷新后重试" }
    if (expected.contentEquals(next)) return@synchronized
    backup(expected)
    check(read().contentEquals(expected)) { "歌词已变化，请刷新后重试" }
    try {
        write(next)
        check(read().contentEquals(next))
    } catch (failure: Exception) {
        val restored = runCatching {
            if (!runCatching { read().contentEquals(expected) }.getOrDefault(false)) write(expected)
            read().contentEquals(expected)
        }.getOrDefault(false)
        val message = if (restored) "写入失败，原稿已保留，请检查写入权限"
            else "写入未能验证，请从「歌词恢复」找回备份"
        throw java.io.IOException(message, failure)
    }
}
