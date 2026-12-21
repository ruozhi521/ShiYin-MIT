package com.example.subtitleplayer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream

/** 按音频 URI 关联，独立于扫描索引。仅取读权限，失效时保留记录供重试或解除。 */
internal class ManualLyrics(context: Context) {
    val prefs = context.getSharedPreferences("manual_lyrics", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    fun get(audio: Uri): LyricRef? {
        val value = prefs.getString(audio.toString(), null) ?: return null
        return LyricRef(value.substringAfter('\n'), Uri.parse(value.substringBefore('\n')))
    }

    // 同一文档可能同时以选择器 URI 和曲库树 URI 出现，甚至属于另一首歌。
    fun protects(uri: Uri): Boolean = prefs.all.values.filterIsInstance<String>().any {
        sameDocument(uri, Uri.parse(it.substringBefore('\n')))
    }

    fun link(audio: Uri, uri: Uri): String {
        check(uri.scheme == "content") { "请通过系统文件选择器打开字幕" }
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty().substringAfterLast('/')
        val ref = LyricRef(name, uri)
        check(name.substringAfterLast('.', "").lowercase() in LyricFiles.subtitleExtensions) {
            "请选择 LRC、VTT、SRT 或 TXT 文件"
        }
        check(read(ref).isNotEmpty()) { "字幕为空或无法解析，请检查文件" }
        update(audio, ref)
        return name
    }

    fun unlink(audio: Uri) = update(audio, null)

    private fun update(audio: Uri, ref: LyricRef?): Unit = synchronized(LyricFiles.lock) {
        val old = get(audio)?.uri
        val editor = prefs.edit()
        if (ref == null) editor.remove(audio.toString())
        else {
            val uri = ref.uri
            if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) {
                try {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    error("无法保留读取权限，请换用其他文件位置")
                }
                check(resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
                    "未取得持久读取权限，请换用其他文件位置"
                }
                editor.putBoolean("owned:$uri", true)
            }
            editor.putString(audio.toString(), "$uri\n" + ref.displayName)
        }
        editor.apply()
        // 仅释放本功能取得、且最后一首歌已解除的文档授权。
        if (old != null && old != ref?.uri && prefs.getBoolean("owned:$old", false) &&
            prefs.all.values.filterIsInstance<String>().none { it.substringBefore('\n') == old.toString() }) {
            runCatching { resolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            prefs.edit().remove("owned:$old").apply()
        }
    }

    /** 后台读取，限制实际字节数，不能依赖提供方声明的大小。 */
    fun read(ref: LyricRef): List<SubtitleLine> {
        val bytes = resolver.openInputStream(ref.uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                check(out.size() + n <= 4 * 1024 * 1024) { "字幕文件超过 4 MB" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: return emptyList()
        val text = LyricOffset.decodeLrcText(bytes)
        if ('\u0000' in text || '\uFFFD' in text) return emptyList()
        // 定时文件损坏时不能把 WEBVTT 头或 SRT 序号当成纯文本歌词。
        return SubtitleParser.parse(text, allowPlainText = ref.displayName.endsWith(".txt", true))
    }

    companion object {
        const val PREFIX = "手动关联 · "
        fun sameDocument(a: Uri, b: Uri): Boolean = a == b || (a.authority == b.authority &&
            runCatching { DocumentsContract.getDocumentId(a) == DocumentsContract.getDocumentId(b) }
                .getOrDefault(false))
    }
}
