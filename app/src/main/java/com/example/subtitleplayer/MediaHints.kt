package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.util.Locale

/** MediaStore 只提供线索。目录、封面、字幕和播放 URI 的权威来源始终是 SAF。 */
internal data class MediaHint(
    val bytes: Long, val seconds: Long, val title: String?, val artist: String?
) {
    fun matches(size: Long, modified: Long) =
        size > 0 && bytes == size && seconds > 0 && modified / 1000L == seconds

    fun usableTags(size: Long, modified: Long, ext: String): RawTags? {
        if (!matches(size, modified) || ext !in knownTypes) return null
        val name = cleanTag(title)?.trim()?.takeUnless { it.isEmpty() || it == "<unknown>" } ?: return null
        val singer = cleanTag(artist)?.trim()?.takeUnless { it.isEmpty() || it == "<unknown>" } ?: return null
        return RawTags(size, modified, ext, name, singer)
    }

    companion object {
        private val knownTypes = setOf("mp3", "m4a", "flac", "ogg", "opus", "wav", "aac")
    }
}

internal object MediaHints {
    private const val EXTERNAL = "com.android.externalstorage.documents"

    // 卷名在 MediaStore 与 SAF 里的大小写可能不同。文件名本身区分大小写。
    fun key(id: String): String = id.substringBefore(':').lowercase(Locale.ROOT) + ":" + id.substringAfter(':')

    fun valid(path: String): Boolean = path.isNotBlank() &&
        path.split('/').none { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it }

    fun root(tree: Uri): String? {
        if (tree.scheme != "content" || tree.authority != EXTERNAL) return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        if (':' !in id || !valid(id.substringAfter(':'))) return null
        return key(id).takeIf { it.substringBefore(':').matches(Regex("[a-z0-9_-]+")) }
    }

    fun id(volume: String, relative: String, name: String): String? {
        if (volume.isBlank() || '/' in name || !valid(name)) return null
        val path = relative.removeSuffix("/")
        if (!valid(path)) return null
        val v = if (volume == MediaStore.VOLUME_EXTERNAL_PRIMARY) "primary" else volume
        return key("$v:$path/$name")
    }

    fun read(context: Context, roots: Set<String>, current: () -> Boolean): Map<String, MediaHint> {
        val modern = Build.VERSION.SDK_INT >= 29
        val columns = if (modern) arrayOf("volume_name", "relative_path", "_display_name", "_size",
            "date_modified", "title", "artist") else arrayOf("_data","_size","date_modified","title","artist")
        val rows = HashMap<String, MediaHint>()
        val cursor = context.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            columns, null, null, null) ?: throw java.io.IOException("MediaStore unavailable")
        cursor.use { c ->
            val idx = columns.map { c.getColumnIndexOrThrow(it) }
            var count = 0
            while (c.moveToNext()) {
                if (++count % 256 == 0 && !current()) throw java.util.concurrent.CancellationException()
                val file = if (modern) {
                    id(c.getString(idx[0]) ?: continue, c.getString(idx[1]) ?: continue,
                        c.getString(idx[2]) ?: continue)
                } else {
                    FolderDiscovery.toDocId(c.getString(idx[0]) ?: continue)?.let(::key)
                } ?: continue
                // 音频索引可能含未授权目录。只保留精确位于所选目录下的记录。
                var parent = file.substringBeforeLast('/', "")
                while (parent.isNotEmpty() && parent !in roots) parent = parent.substringBeforeLast('/', "")
                if (parent.isEmpty()) continue
                val k = if (modern) 3 else 1
                rows[file] = MediaHint(c.getLong(idx[k]), c.getLong(idx[k+1]),
                    c.getString(idx[k+2]), c.getString(idx[k+3]))
            }
            if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                c.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw java.io.IOException("index incomplete")
        }
        return rows
    }

    /** 目录时间用于发现目录项变更。隐藏目录无法取得时间时，逐次用 SAF 核对。 */
    fun stamps(context: Context): (String) -> Long {
        val volumes = mutableMapOf<String, File>()
        if (Build.VERSION.SDK_INT >= 30) {
            val storage = context.getSystemService(StorageManager::class.java)
            storage?.storageVolumes?.forEach { v ->
                val key = if (v.isPrimary) "primary" else v.uuid?.lowercase(Locale.ROOT)
                if (key != null) v.directory?.let { volumes[key] = it }
            }
        } else {
            @Suppress("DEPRECATION")
            volumes["primary"] = Environment.getExternalStorageDirectory()
        }
        return { id ->
            val dir = volumes[id.substringBefore(':')]
            val path = id.substringAfter(':')
            if (dir == null || !valid(path)) 0L else
                runCatching { File(dir, path).lastModified() }.getOrDefault(0L)
        }
    }
}
