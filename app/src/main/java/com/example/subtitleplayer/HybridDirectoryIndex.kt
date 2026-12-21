package com.example.subtitleplayer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.io.*
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** 缓存 SAF 列举结果而非展示歌单。每次扫描仍重新执行跨目录消歧、封面继承及隐藏过滤。 */
internal class HybridDirectoryIndex private constructor(
    private val file: File, private val legacy: File, private val roots: List<String>, private val token: Long,
    private val media: Map<String, MediaHint>?, private val stamp: (String) -> Long,
    private val current: () -> Boolean
) {
    data class Row(val id: String, val name: String, val mime: String, val size: Long, val time: Long) {
        val directory get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
        val isNoMedia get() = !directory && name.equals(".nomedia", true)
    }
    private data class Folder(val stamp: Long, val rows: List<Row>)
    private var old = emptyMap<String, Folder>()
    private val fresh = LinkedHashMap<String, Folder>()
    private val dirty = hashSetOf<String>()
    private var turn = 0
    private var valid = true
    private var reused = 0
    private var queried = 0
    private var unavailable = 0
    private var mediaMs = 0L
    private var stampNs = 0L
    private var lookupMs = 0L
    private val inheritedHidden = hashSetOf<String>()
    private var hiddenCount = 0
    private var hiddenReused = 0
    private var markerCount = 0
    private var source = "fresh"
    // 保留格式 1 的时间字段，兼容从 3.1.8 / 3.1.9 升级。过期判断改由变动检测和轮查承担。
    private var baseTime = System.currentTimeMillis()

    val seeded get() = old.isNotEmpty()
    val enabled get() = media != null && valid
    val reuseCount get() = reused
    fun hint(id: String) = media?.get(MediaHints.key(id))

    private fun prepare(audio: (Row) -> Boolean) {
        if (media == null) return
        val t = System.nanoTime()
        old = try { load() } catch (it: Exception) {
            source = "corrupt"
            PlaybackLog.log("hybrid index reset: ${it.javaClass.simpleName}")
            emptyMap()
        }
        if (old.isEmpty()) return
        val unseen = media.keys.toMutableSet()
        // 删除或移动目录时沿祖先重查，避免沿缓存中的失效子目录继续递归。
        fun ancestors(folder: String) {
            var path = folder
            while (path.isNotEmpty()) {
                if (path in old) dirty.add(path)
                path = path.substringBeforeLast('/', "")
            }
        }
        // 快照按 scanDir 的先父后子顺序写入。只给明确处于隐藏树中的目录放宽
        // MediaStore 缺项检查，普通目录仍要核对文件是否被删除或移走。
        var hiddenOrdinal = 0
        for ((i, entry) in old.entries.withIndex()) {
            val dir = entry.key
            val folder = entry.value
            val hidden = dir in inheritedHidden
            val marker = folder.rows.any { it.isNoMedia }
            val ordinal = if (hidden) hiddenOrdinal++ else i
            if (dir in roots || ordinal % ROTATION == turn) dirty.add(dir)
            // 标记所在的边界目录仍由 SAF 核实，避免移除标记后沿用旧的隐藏范围。
            if (marker && !hidden) ancestors(dir)
            for (row in folder.rows) {
                if (row.directory) {
                    if (hidden || marker || row.name.startsWith(".")) inheritedHidden.add(MediaHints.key(row.id))
                    continue
                }
                if (!audio(row)) continue
                val key = MediaHints.key(row.id)
                val candidate = media[key]
                unseen.remove(key)
                if (candidate == null) {
                    // 隐藏树中缺失系统记录是常态，改用目录时间和分批轮查。
                    if (!hidden) ancestors(dir)
                } else if (!candidate.matches(row.size, row.time)) {
                    dirty.add(dir)
                }
            }
            if (i % 64 == 0 && !current()) throw java.util.concurrent.CancellationException()
            val m = measuredStamp(dir)
            if (m == 0L) {
                unavailable++
                if (hidden || folder.stamp != 0L) ancestors(dir)
            } else if (m != folder.stamp) dirty.add(dir)
        }
        for (fileId in unseen) ancestors(fileId.substringBeforeLast('/'))
        lookupMs = (System.nanoTime() - t) / 1_000_000
    }

    private fun measuredStamp(id: String): Long {
        val t = System.nanoTime()
        val value = stamp(id).coerceAtLeast(0L)
        stampNs += System.nanoTime() - t
        return value
    }

    fun list(id: String, hidden: Boolean, query: () -> List<Row>): List<Row> {
        val key = MediaHints.key(id)
        val cached = old[key]
        if (hidden) hiddenCount++
        // 父级本轮新增或移除 .nomedia 时，子树须按新的可见性重新列举。
        if (hidden == (key in inheritedHidden) && key !in dirty && cached != null) {
            if (hidden) hiddenReused++
            if (cached.rows.any { it.isNoMedia }) markerCount++
            fresh[key] = cached
            reused++
            return cached.rows
        }
        val before = measuredStamp(key)
        val rows = query()
        queried++
        if (rows.any { it.isNoMedia }) markerCount++
        // 仅复用具有标准外置存储文档 ID 的快照，其他提供方始终使用 SAF。
        if (rows.any { !MediaHints.valid(it.name) || '/' in it.name ||
                    MediaHints.key(it.id) != "$key/${it.name}" }) valid = false
        // SAF 重新列举父目录时，利用它的子目录时间戳补充系统索引。
        // 外部存储无法 stat 的机型也能从已访问的父级发现字幕变动。
        if (cached != null) {
            val previous = cached.rows.asSequence().filter { it.directory }.associate { it.id to it.time }
            for (row in rows) if (row.directory && previous[row.id] != row.time) {
                dirty.add(MediaHints.key(row.id))
            }
        }
        fresh[key] = Folder(before,rows)
        return rows
    }

    fun commit(mediaTags: Int) {
        if (!current() || token != LibraryCache.generation) return
        val t = System.nanoTime()
        synchronized(lock) {
            if (!current() || token != LibraryCache.generation) return
            if (!valid) {
                file.delete()
                legacy.delete()
            } else try {
                save()
                // 新快照原子提交成功后，才可删除旧缓存。取消和写入失败都保留上次完整快照。
                legacy.delete()
            } catch (e: Exception) {
                valid = false
                PlaybackLog.log("hybrid save failed: ${e.javaClass.simpleName}")
            }
        }
        PlaybackLog.log("hybrid: mode=${if (!enabled) "saf" else if (seeded) "delta" else "baseline"} " +
            "media=${media?.size ?: 0} mediaTags=$mediaTags saf=$queried reused=$reused " +
            "unavailable=$unavailable hidden=$hiddenCount hiddenReused=$hiddenReused nomedia=$markerCount " +
            "valid=$valid source=$source mediaMs=$mediaMs lookupMs=$lookupMs " +
            "stampMs=${stampNs/1_000_000} saveMs=${(System.nanoTime()-t)/1_000_000}")
    }

    private fun load(): Map<String,Folder> = synchronized(lock) {
        val snapshot = if (file.isFile) file else legacy
        if (!snapshot.isFile) return emptyMap()
        if (snapshot.length() > LIMIT) {
            source = "too_large"
            return emptyMap()
        }
        val crc = CRC32()
        val map = linkedMapOf<String,Folder>()
        snapshot.inputStream().buffered().use { stream ->
            val input = DataInputStream(CheckedInputStream(stream,crc))
            if (input.readInt() != FORMAT) {
                source = "format_changed"
                return emptyMap()
            }
            if (input.readUTF() != roots.joinToString("\n")) {
                source = "roots_changed"
                return emptyMap()
            }
            val base = input.readLong()
            val rotation = input.readInt()
            require(rotation in 0 until ROTATION)
            val count = input.readInt()
            require(count in 1..100000)
            repeat(count) {
                val key = input.readUTF()
                val stamp = input.readLong()
                val n = input.readInt()
                require(n in 0..200000)
                val rows = ArrayList<Row>()
                repeat(n) {
                    rows.add(Row(input.readUTF(), input.readUTF(), input.readUTF(), input.readLong(), input.readLong()))
                }
                map[key] = Folder(stamp,rows)
            }
            val checksum = crc.value
            require(input.readLong() == checksum && input.read() == -1)
            source = if (snapshot == legacy) "legacy" else "persistent"
            baseTime = base
            turn = rotation
        }
        map
    }

    private fun save() {
        val tmp = File.createTempFile("directories", ".tmp", file.parentFile)
        try {
            tmp.outputStream().use { output ->
                val crc = CRC32()
                val data = DataOutputStream(CheckedOutputStream(output.buffered(),crc))
                data.writeInt(FORMAT)
                data.writeUTF(roots.joinToString("\n"))
                data.writeLong(baseTime)
                data.writeInt(if (seeded) (turn+1)%ROTATION else 0)
                data.writeInt(fresh.size)
                for ((key,folder) in fresh) {
                    data.writeUTF(key)
                    data.writeLong(folder.stamp)
                    data.writeInt(folder.rows.size)
                    for (r in folder.rows) {
                        data.writeUTF(r.id)
                        data.writeUTF(r.name)
                        data.writeUTF(r.mime)
                        data.writeLong(r.size)
                        data.writeLong(r.time)
                    }
                    check(data.size() <= LIMIT)
                }
                data.writeLong(crc.value)
                data.flush()
                output.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private val lock = Any()
        private const val NAME = "saf-directories.bin"
        private const val FORMAT = 1
        private const val LIMIT = 32L*1024*1024
        private const val ROTATION = 32
        fun clear(context: Context) = synchronized(lock) {
            File(context.noBackupFilesDir,NAME).delete()
            File(context.cacheDir,NAME).delete()
        }

        fun begin(
            context: Context, trees: List<Uri>, requested: Boolean, token: Long,
            current: () -> Boolean, audio: (Row) -> Boolean,
            stamp: ((String) -> Long)? = null
        ): HybridDirectoryIndex? {
            // 索引属于本机曲库，不能随清理缓存丢失，也不应通过云备份带到另一台设备。
            val file = File(context.noBackupFilesDir, NAME)
            val legacy = File(context.cacheDir, NAME)
            if (!requested && !file.exists() && !legacy.exists()) return null
            val roots = trees.map { MediaHints.root(it) ?: return null }
            if (roots.distinct().size != roots.size || roots.any { a -> roots.any { b -> a.startsWith("$b/") } }) return null
            val t = System.nanoTime()
            val media = if (!requested) null else try {
                MediaHints.read(context, roots.toSet(), current)
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                PlaybackLog.log("hybrid fallback: ${e.javaClass.simpleName}")
                null
            }
            val elapsed = (System.nanoTime()-t)/1_000_000
            val readStamp = stamp ?: runCatching { MediaHints.stamps(context) }.getOrNull() ?: { _:String -> 0L }
            return HybridDirectoryIndex(file,legacy,roots,token,media,readStamp,current).also {
                it.mediaMs = elapsed
                it.prepare(audio)
            }
        }
    }
}
