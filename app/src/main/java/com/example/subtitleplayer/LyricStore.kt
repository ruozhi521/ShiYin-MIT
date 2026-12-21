package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import java.io.File
import java.nio.file.Files

/** 只在后台线程调用。读取时确定具体文档，编辑和校准不得重新选文件。 */
internal class LyricStore(
    private val context: Context, private val audio: Uri, private val trees: List<Uri>,
    private val song: Song? = null
) {
    private val resolver = context.contentResolver
    private val manual = ManualLyrics(context)
    private fun checkUnlinked() {
        check(manual.get(audio) == null) { "手动关联期间仅可另存副本，请先解除关联" }
    }
    private val audioId = runCatching { Docs.getDocumentId(audio) }.getOrNull()
    private val rawName = (audioId ?: audio.lastPathSegment.orEmpty()).substringAfterLast('/')
    val files by lazy {
        val name = if (song != null && rawName.substringBeforeLast('.') == song.fileStem) rawName
        else runCatching {
            resolver.query(audio, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        LyricFiles(File(context.filesDir, "asr_lrc"), audio.toString(), name ?: rawName)
    }

    fun migrateIfNeeded(songs: List<Song>? = null) {
        if (files.current.exists() || files.legacy == null) return
        val all = songs ?: LibraryCache.load(context)?.allSongs ?: return
        files.migrate(all.filter {
            val stem = it.fileStem.ifBlank {
                it.uri.lastPathSegment.orEmpty().substringAfterLast('/').substringBeforeLast('.')
            }
            stem.equals(files.stem, true)
        }.map { it.uri.toString() })
    }

    data class Source(val uri: Uri?, val name: String, val bytes: ByteArray, val writable: Boolean) {
        val document by lazy { LyricDocument.read(bytes) }
        val text get() = document.text
    }

    private data class Child(val id: String, val name: String, val flags: Int)
    private data class Folder(val parent: Uri, val children: List<Child>, val shared: Boolean) {
        fun uri(child: Child): Uri = Docs.buildDocumentUriUsingTree(parent, child.id)
    }

    /** 列表不完整、目录树不匹配、无法确认音频所在目录时都禁止创建文件。 */
    private fun folder(): Folder? {
        val id = audioId ?: return null
        val parentId = id.substringBeforeLast('/', "")
        if (parentId.isEmpty()) return null
        for (tree in trees) {
            if (tree.authority != audio.authority) continue
            try {
                val root = Docs.getTreeDocumentId(tree)
                if (root != parentId && !parentId.startsWith("$root/")) continue
                val list = Docs.buildChildDocumentsUriUsingTree(tree, parentId)
                val children = resolver.query(list, arrayOf(Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS), null, null, null)?.use { c ->
                    val rows = mutableListOf<Child>()
                    while (c.moveToNext()) rows.add(Child(c.getString(0), c.getString(1), c.getInt(2)))
                    if (c.extras.getBoolean(Docs.EXTRA_LOADING) || c.extras.containsKey(Docs.EXTRA_ERROR))
                        null else rows
                } ?: continue
                if (children.none { it.id == id && it.name == files.audioName }) continue
                val shared = children.any { it.id != id && files.sharesIndexWith(it.name) }
                return Folder(Docs.buildDocumentUriUsingTree(tree, parentId), children, shared)
            } catch (_: Exception) {
                // 可能还有一个更具体的目录授权。
            }
        }
        return null
    }

    private fun read(uri: Uri?): ByteArray = if (uri == null) files.current.readBytes()
        else checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun external(dir: Folder, child: Child): Source {
        val uri = dir.uri(child)
        val grant = context.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val writable = !dir.shared && (child.flags and Document.FLAG_SUPPORTS_WRITE) != 0 &&
            grant == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            child.name.endsWith(".lrc", true) && files.matchesSubtitle(child.name) && !manual.protects(uri)
        return Source(uri, child.name, read(uri), writable)
    }

    private fun local() = Source(null, "识别歌词", read(null), true)

    fun source(label: String?, ref: LyricRef?): Source? {
        if (manual.get(audio) != null || label?.startsWith(ManualLyrics.PREFIX) == true) return null
        if (label == "识别歌词") return local()
        if (label == null || !label.endsWith(".lrc", true)) return null
        val dir = folder() ?: return null
        val child = dir.children.singleOrNull { it.name == label } ?: return null
        if (ref != null && (ref.displayName != label || ref.uri.authority != audio.authority ||
                Docs.getDocumentId(ref.uri) != child.id)) return null
        return external(dir, child)
    }

    private fun write(uri: Uri, bytes: ByteArray) {
        checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
    }

    fun writeOffset(source: Source, extra: Int) {
        val next = source.document.withOffset(extra)
        val key = audio.toString()
        synchronized(LyricFiles.lock) {
            check(LyricOffset.load(context, key) == extra) { "偏移已变化，请重新校准" }
            replace(source, next)
            LyricOffset.save(context, key, 0)
            LyricOffset.fileRevision++
        }
    }

    fun replace(source: Source, next: ByteArray): Unit = synchronized(LyricFiles.lock) {
        checkUnlinked()
        check(source.writable) { "歌词只读或同名音频共用，请另存新稿" }
        val uri = source.uri
        if (uri != null) {
            val now = this.source(source.name, LyricRef(source.name, uri))
            check(now != null && now.uri == uri && now.writable) { "歌词位置或权限已变化，请刷新后重试" }
        }
        // SAF 不保证原子替换，先把新内容也完整落盘。中断后两份都能找回。
        val staged = if (uri == null) null else files.newVersion("draft")
        if (staged != null) files.save(staged, next)
        replaceLyric(source.bytes, next, { read(uri) },
            { files.save(files.newVersion("backup"), it) },
            { if (uri == null) files.save(files.current, it) else write(uri, it) })
        if (staged != null) staged.delete()
    }

    /** 自动保存只允许创建。已有目标交回界面确认，无法读取的外置文件也算已有。 */
    data class Plan(val existing: Source?, val conflict: String?)

    private fun matches(dir: Folder) = dir.children.filter { files.matchesSubtitle(it.name) }

    fun plan(ref: LyricRef?): Plan {
        manual.get(audio)?.let { return Plan(null, ManualLyrics.PREFIX + it.displayName) }
        val dir = folder()
        val hits = dir?.let { matches(it) }.orEmpty()
        if (ref != null || hits.isNotEmpty()) {
            val child = if (ref == null) hits.singleOrNull() else dir?.children?.singleOrNull {
                it.name == ref.displayName && ref.uri.authority == audio.authority &&
                    it.id == runCatching { Docs.getDocumentId(ref.uri) }.getOrNull()
            }
            val target = if (dir != null && child != null && child.name.endsWith(".lrc", true))
                runCatching { external(dir, child) }.getOrNull() else null
            return Plan(target, target?.name ?: ref?.displayName ?: "同目录已有字幕或台本")
        }
        if (files.current.isFile) return Plan(local(), "应用内识别歌词")
        return Plan(null, null)
    }

    /** 只写本次新建的文档。提供方返回旧 ID、擅改文件名、写入不完整都不能算成功。 */
    private fun create(dir: Folder, name: String, bytes: ByteArray): Boolean {
        if (dir.children.any { it.name.equals(name, true) }) return false
        val uri = runCatching {
            Docs.createDocument(resolver, dir.parent, "application/octet-stream", name)
        }.getOrNull() ?: return false
        val id = runCatching { Docs.getDocumentId(uri) }.getOrNull() ?: return false
        if (uri.authority != audio.authority || dir.children.any { it.id == id }) return false
        val after = folder() ?: return false
        val created = after.children.singleOrNull { it.id == id } ?: return false
        return try {
            check(created.name == name && after.children.count { it.name.equals(name, true) } == 1)
            if (name == "${files.stem}.lrc") {
                check(!after.shared && matches(after).singleOrNull()?.id == id)
            }
            write(uri, bytes)
            check(read(uri).contentEquals(bytes))
            true
        } catch (_: Exception) {
            runCatching { Docs.deleteDocument(resolver, uri) }
            false
        }
    }

    data class Saved(val description: String, val external: Boolean)

    fun publish(bytes: ByteArray): Saved = synchronized(LyricFiles.lock) {
        checkUnlinked()
        check(bytes.isNotEmpty() && !files.current.exists()) { "已有歌词，请从草稿恢复" }
        val dir = folder()
        check(dir == null || matches(dir).isEmpty()) { "同目录已有歌词，请从草稿恢复" }
        val name = "${files.stem}.lrc"
        if (dir != null && !dir.shared && create(dir, name, bytes)) Saved("音频同目录 $name", true)
        else {
            files.save(files.current, bytes)
            Saved("应用内识别歌词", false)
        }
    }

    /** 副本名避开曲库按两次去扩展名建立的索引。 */
    fun copy(bytes: ByteArray, suffix: String = ""): String = synchronized(LyricFiles.lock) {
        check(bytes.isNotEmpty())
        val dir = folder()
        val copy = files.newVersion("copy")
        val name = files.stem.replace('.', '_') + "_" +
            suffix.removePrefix(".").ifBlank { "新稿" } + "_${copy.name.takeLast(12)}"
        if (dir != null && create(dir, name, bytes)) "音频同目录 $name"
        else {
            files.save(copy, bytes)
            "应用内 · 歌词恢复 · 副本"
        }
    }

    fun flush(): Boolean = synchronized(LyricFiles.lock) {
        if (!files.current.isFile || manual.get(audio) != null) return@synchronized false
        val dir = folder() ?: return@synchronized false
        if (dir.shared || matches(dir).isNotEmpty()) return@synchronized false
        val bytes = files.current.readBytes()
        if (LyricOffset.decodeLrcText(bytes).isBlank()) return@synchronized false
        if (!create(dir, "${files.stem}.lrc", bytes)) return@synchronized false
        Files.move(files.current.toPath(), files.newVersion("backup").toPath())
        true
    }
}
