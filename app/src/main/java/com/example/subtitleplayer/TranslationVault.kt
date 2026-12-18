package com.example.subtitleplayer

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** 只为当前歌曲建立视图。保留原文变动前的记录，便于用户找回人工校对。 */
internal object TranslationVault {
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "translation-writer").apply { isDaemon = true }
    }
    internal fun awaitWrites() { writer.submit {}.get() }
    private val recent = object : LinkedHashMap<File, Book>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Book>?) = size > 12
    }
    private val inUse = java.util.WeakHashMap<File, java.lang.ref.WeakReference<Book>>()
    private var legacyRoot: File? = null
    private var legacy: TranslationCacheStore? = null

    fun mode(context: Context): String {
        val p = context.getSharedPreferences("player", Context.MODE_PRIVATE)
        val provider = p.getString("trans_provider", "openai") ?: "openai"
        return if (provider == "local") {
            "local/" + MtModelManager.MODEL_VERSION + "/" + p.getInt("mt_beams", 1)
        } else provider
    }

    private fun digest(value: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        )

    // 同一句副歌重复时，优先用前后文消歧。相同的多组前后文再按出现次序区分。
    // 时间校准可能整体平移，不能把绝对时间或文件行号当作唯一标识。
    internal fun anchors(text: List<String>): List<String> {
        val counts = text.groupingBy { it }.eachCount()
        val seen = HashMap<String, Int>()
        return text.mapIndexed { i, line ->
            if (counts[line] == 1) "u:$line" else {
                val around = listOf(text.getOrNull(i-1), line, text.getOrNull(i+1))
                    .joinToString("") { if (it == null) "-" else "${it.length}:$it" }
                val n = seen.getOrDefault(around, 0)
                seen[around] = n + 1
                "r:$n:$around"
            }
        }
    }

    private fun path(root: File, provider: String, uri: String) =
        File(root, "translations/" + digest(provider + "\n" + uri) + ".json")

    /** 初筛不需要歌词。3.1.8 分文件只存哈希，冷启动后可传入曲库 URI 补全候选。 */
    internal fun legacyUris(context: Context, mode: String): Set<String> =
        legacyUris(context, mode, emptyList())

    internal fun legacyUris(context: Context, mode: String, libraryUris: Iterable<String>): Set<String> {
        val app = context.applicationContext
        val root = app.filesDir
        val provider = mode.substringBefore('/')
        val dir = File(root, "translations")
        // 每批只读一次总表，不在播放页面的缓存锁内解析大文件。
        val store = LyricTranslationCache.loadByProvider(app)
        val main = store[provider].orEmpty()
        val known = main.keys.toMutableSet()
        synchronized(recent) {
            legacyRoot = root
            legacy = store
            for (ref in inUse.values) {
                val b = ref.get() ?: continue
                if (b.provider == provider && b.file.parentFile == dir) known.add(b.uri)
            }
        }
        val files: Set<String>? = if (dir.exists()) dir.list()?.toHashSet() else emptySet()
        if (files == null || files.isNotEmpty()) known.addAll(libraryUris)
        return known.filterTo(linkedSetOf()) { uri ->
            val file = path(root, provider, uri)
            // 未落盘的清空/认领优先。冷分文件只读一次，不挤占最近播放的缓存。
            val split = files == null || file.name in files || file.name + ".bak" in files
            val old = synchronized(recent) {
                val live = inUse[file]?.get()
                when {
                    live != null -> synchronized(live) {
                        live.refreshLegacy(main[uri], split)
                        live.old
                    }
                    split -> Book(file).let { if (it.restore()) it.old else main[uri] }
                    else -> main[uri]
                }
            }
            old?.any { (i, t) -> i >= 0 && t.isNotBlank() } == true
        }
    }

    private fun book(context: Context, uri: String, provider: String): Book {
        val file = path(context.filesDir, provider, uri)
        synchronized(recent) {
            recent[file]?.let { return it }
            inUse[file]?.get()?.let { recent[file] = it; return it }
            val book = Book(file, uri, provider)
            if (!book.restore()) {
                if (legacyRoot != context.filesDir || legacy == null) {
                    legacy = LyricTranslationCache.loadByProvider(context)
                    legacyRoot = context.filesDir
                }
                book.refreshLegacy(legacy?.get(provider)?.get(uri))
            }
            recent[file] = book
            // WeakHashMap 替换等值键时会保留旧键，必须让存活的 Book 强持有实际的键。
            inUse.remove(file)
            inUse[file] = java.lang.ref.WeakReference(book)
            return book
        }
    }

    fun open(context: Context, uri: String, lines: List<SubtitleLine>, mode: String = mode(context)): Page {
        val b = book(context.applicationContext, uri, mode.substringBefore('/'))
        return Page(b, uri, mode, lines)
    }

    internal data class Entry(val text: String, val translation: String, val link: String? = null)

    internal class Book(val file: File, val uri: String = "", val provider: String = "") {
        val entries = LinkedHashMap<String, Entry>()
        var old: Map<Int, String> = emptyMap()
        var revision = 0L
            private set
        private var damaged = false
        private var fromMain = false
        private var diskHash: ByteArray? = null

        fun refreshLegacy(source: Map<Int, String>?, split: Boolean = false) {
            if (!fromMain) return
            if (!split && old == source.orEmpty()) return
            if (!split || !restore()) old = source.orEmpty()
            revision++
        }

        fun restore(): Boolean {
            val atomic = AtomicFile(file)
            entries.clear()
            fromMain = false
            damaged = false
            diskHash = null
            old = emptyMap()
            val bytes = try { atomic.readFully() } catch (_: java.io.FileNotFoundException) {
                damaged = file.exists() || File(file.path + ".bak").exists()
                fromMain = !damaged
                return damaged
            } catch (_: Exception) { damaged = true; return true }
            try {
                diskHash = MessageDigest.getInstance("SHA-256").digest(bytes)
                val input = JSONTokener(bytes.decodeToString(throwOnInvalidSequence = true))
                val root = JSONObject(input)
                require(input.nextClean() == '\u0000')
                val rows = root.getJSONArray("rows")
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONArray(i)
                    require(row.length() in 3..4)
                    val key = row.get(0) as String
                    require(key !in entries)
                    entries[key] = Entry(row.get(1) as String, row.get(2) as String,
                        if (row.length() > 3) row.get(3) as String else null)
                }
                if (root.has("old")) {
                    val previous = root.getJSONObject("old")
                    old = previous.keys().asSequence().associate {
                        val index = it.toInt()
                        require(index.toString() == it)
                        index to (previous.get(it) as String)
                    }
                }
            } catch (_: Exception) {
                entries.clear()
                old = emptyMap()
                damaged = true
                PlaybackLog.log("translation read failed; original file preserved")
            }
            return true
        }

        // 所有写入共用同一队列。文件同步期间允许校对、删除，替换前再检查版本。
        fun save(
            id: Long, data: Map<String, Entry>, previous: Map<Int, String>, publish: Boolean = false
        ): Boolean {
            val rows = JSONArray()
            for ((key, entry) in data) {
                val row = JSONArray().put(key).put(entry.text).put(entry.translation)
                entry.link?.let { row.put(it) }
                rows.put(row)
            }
            val remaining = JSONObject()
            previous.forEach { (i, t) -> remaining.put(i.toString(), t) }
            val bytes = JSONObject().put("rows", rows).put("old", remaining)
                .toString().toByteArray(Charsets.UTF_8)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            if (damaged && file.isFile) {
                file.copyTo(File(file.path + "." + System.nanoTime() + ".unreadable"))
                damaged = false
            }
            val dir = file.parentFile!!
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                throw IOException("Cannot create translation directory")
            }
            // AtomicFile.finishWrite 不能向调用方报告所有替换失败。临时文件与目标同目录。
            val temp = File.createTempFile("translation-", ".tmp", dir)
            try {
                temp.outputStream().use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                // 预览后若分文件被替换、清空或损坏，不能用缓存里的整页盖回去。
                val current = if (publish && file.exists()) {
                    MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                } else null
                synchronized(this) {
                    if (revision != id) return false
                    if (publish && (!current.contentEquals(diskHash) || File(file.path + ".bak").exists())) {
                        throw IOException("Translation file changed")
                    }
                    Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    diskHash = hash
                    if (publish) {
                        fromMain = false
                        entries.clear()
                        entries.putAll(data)
                        old = previous
                        revision++
                    }
                    return true
                }
            } finally {
                temp.delete()
            }
        }

        fun schedule() {
            fromMain = false
            val id = ++revision
            writer.execute {
                val snapshot = synchronized(this) {
                    if (id != revision) return@execute
                    entries.toMap() to old
                }
                try {
                    save(id, snapshot.first, snapshot.second)
                } catch (e: Exception) {
                    PlaybackLog.log("translation save failed: " + e.javaClass.simpleName)
                }
            }
        }
    }

    internal class Page(
        private val book: Book, val uri: String, val mode: String, val lines: List<SubtitleLine>
    ) {
        private val keys = anchors(lines.map { it.text.trim() })
        private fun auto(i: Int) = "$mode|${keys[i]}"
        private fun hand(i: Int) = "*|${keys[i]}"
        private fun match(i: Int): Entry? {
            val row = book.entries[hand(i)] ?: book.entries[auto(i)] ?: return null
            val link = row.link ?: return row
            val other = if (link.startsWith("+")) i + 1 else i - 1
            if (other !in keys.indices || keys[other] != link.drop(1)) return null
            val back = (if (other > i) "-" else "+") + keys[i]
            return row.takeIf { book.entries[hand(other)]?.link == back }
        }

        fun view(): Map<Int, String> = synchronized(book) {
            buildMap { for (i in this@Page.keys.indices) match(i)?.let { put(i, it.translation) } }
        }
        fun hasHistory() = synchronized(book) { book.entries.isNotEmpty() || book.old.isNotEmpty() }
        fun previous(): Map<Int,String> = synchronized(book) { book.old.toMap() }
        fun history(): List<String> = synchronized(book) {
            book.entries.values.distinct().filter { it.translation.isNotBlank() }
                .map { it.text + "\n" + it.translation }
        }

        // 旧版没有原文，只能按行号认领。手校键跨模式共享，不能遮住其他模式的译文，
        // 也不能覆盖因相邻原文变化而暂时不可见的合译（包括空占位）。
        internal fun previewPrevious(): Map<Int, String> = synchronized(book) {
            if (book.old.isEmpty()) return@synchronized emptyMap()
            val occupied = book.entries.keys.mapTo(hashSetOf()) { it.substringAfter('|') }
            book.old.filter { (i, t) ->
                i in keys.indices && t.isNotBlank() && lines[i].text.isNotBlank() && keys[i] !in occupied
            }
        }

        /** 后台调用。只认领确认过且仍可用的行，写失败时原稿和内存都不变。 */
        internal fun commitPrevious(expected: Map<Int, String>): Int {
            if (expected.isEmpty()) return 0
            val confirmed = expected.toMap()
            try {
                return writer.submit<Int> { commitOnWriter(confirmed) }.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }

        private fun commitOnWriter(expected: Map<Int, String>): Int {
            while (true) {
                val id: Long
                val data: MutableMap<String, Entry>
                val left: Map<Int, String>
                val count: Int
                synchronized(book) {
                    val add = previewPrevious().filter { (i, t) -> expected[i] == t }
                    if (add.isEmpty()) return 0
                    id = book.revision
                    data = book.entries.toMutableMap()
                    for ((i, t) in add) data[hand(i)] = Entry(lines[i].text, t)
                    left = book.old - add.keys
                    count = add.size
                }
                if (book.save(id, data, left, publish = true)) return count
            }
        }

        fun adoptPrevious() = synchronized(book) {
            val add = previewPrevious()
            if (add.isEmpty()) return@synchronized
            for ((i, t) in add) book.entries[hand(i)] = Entry(lines[i].text, t)
            book.old = book.old - add.keys
            book.schedule()
        }

        private fun unlink(i: Int) {
            val link = book.entries.remove(hand(i))?.link ?: return
            val other = "*|" + link.drop(1)
            if (book.entries[other]?.link?.drop(1) == keys[i]) book.entries.remove(other)
        }
        fun edit(i: Int, value: String?) = synchronized(book) {
            if (i !in keys.indices) return@synchronized
            unlink(i)
            if (value.isNullOrEmpty()) {
                book.entries.remove(auto(i))
                // 保留可供复制的旧稿。按原文标记主动删除，既不占用正常翻译也不让找回覆盖删除。
                if (i in book.old) book.entries["deleted|${keys[i]}"] = Entry(lines[i].text, "")
            } else book.entries[hand(i)] = Entry(lines[i].text, value)
            book.schedule()
        }
        fun pair(i: Int, first: String?, second: String?) = synchronized(book) {
            if (i !in keys.indices || i+1 !in keys.indices) return@synchronized
            unlink(i)
            unlink(i+1)
            for ((j,value) in listOf(i to first, i+1 to second)) {
                if (value == null) book.entries.remove(auto(j))
                else {
                    val link = if (first != null && second != null && (first.isEmpty() || second.isEmpty())) {
                        if (j == i) "+" + keys[i+1] else "-" + keys[i]
                    } else null
                    book.entries[hand(j)] = Entry(lines[j].text, value, link)
                }
            }
            book.schedule()
        }
        fun merge(result: Map<Int, String>, replace: Boolean = false) = synchronized(book) {
            if (result.isEmpty()) return@synchronized
            for ((i,t) in result) if (i in keys.indices && t.isNotBlank()) {
                if (replace) unlink(i)
                if (replace || match(i) == null) book.entries[auto(i)] = Entry(lines[i].text, t)
            }
            book.schedule()
        }
        fun clear() = synchronized(book) {
            book.entries.clear()
            book.old = emptyMap()
            book.schedule()
        }
    }
}
