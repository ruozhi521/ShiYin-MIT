package com.example.subtitleplayer

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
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

    private fun book(context: Context, uri: String, provider: String): Book {
        val root = context.filesDir
        val file = File(root, "translations/" + digest(provider + "\n" + uri) + ".json")
        synchronized(recent) {
            recent[file]?.let { return it }
            inUse[file]?.get()?.let { recent[file] = it; return it }
            val book = Book(file)
            if (!book.restore()) {
                if (legacyRoot != root || legacy == null) {
                    legacy = LyricTranslationCache.loadByProvider(context)
                    legacyRoot = root
                }
                book.old = legacy?.get(provider)?.get(uri)?.toMap().orEmpty()
            }
            recent[file] = book
            inUse[file] = java.lang.ref.WeakReference(book)
            return book
        }
    }

    fun open(context: Context, uri: String, lines: List<SubtitleLine>, mode: String = mode(context)): Page {
        val b = book(context.applicationContext, uri, mode.substringBefore('/'))
        return Page(b, uri, mode, lines)
    }

    internal data class Entry(val text: String, val translation: String, val link: String? = null)

    internal class Book(val file: File) {
        val entries = LinkedHashMap<String, Entry>()
        var old: Map<Int, String> = emptyMap()
        private var revision = 0L
        private var damaged = false
        fun restore(): Boolean {
            val atomic = AtomicFile(file)
            val bytes = try { atomic.readFully() } catch (_: java.io.FileNotFoundException) {
                return false
            } catch (_: Exception) { damaged = true; return true }
            try {
                val root = JSONObject(String(bytes, Charsets.UTF_8))
                val rows = root.getJSONArray("rows")
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONArray(i)
                    entries[row.getString(0)] = Entry(row.getString(1), row.getString(2),
                        if (row.length() > 3) row.getString(3) else null)
                }
                val previous = root.optJSONObject("old")
                if (previous != null) old = previous.keys().asSequence().associate {
                    it.toInt() to previous.getString(it)
                }
            } catch (_: Exception) {
                entries.clear()
                damaged = true
                PlaybackLog.log("translation read failed; original file preserved")
            }
            return true
        }

        // 在调用者持锁期间只排队。序列化和文件同步都在同一后台线程。
        fun schedule() {
            val id = ++revision
            writer.execute {
                val snapshot = synchronized(this) {
                    if (id != revision) return@execute
                    entries.toMap() to old
                }
                val atomic = AtomicFile(file)
                try {
                    val rows = JSONArray()
                    for ((key, entry) in snapshot.first) {
                        val row = JSONArray().put(key).put(entry.text).put(entry.translation)
                        entry.link?.let { row.put(it) }
                        rows.put(row)
                    }
                    val previous = JSONObject()
                    snapshot.second.forEach { (i, t) -> previous.put(i.toString(), t) }
                    val bytes = JSONObject().put("rows", rows).put("old", previous)
                        .toString().toByteArray(Charsets.UTF_8)
                    if (damaged && file.isFile) {
                        file.copyTo(File(file.path + "." + System.nanoTime() + ".unreadable"))
                        damaged = false
                    }
                    val stream = atomic.startWrite()
                    try {
                        stream.write(bytes)
                        atomic.finishWrite(stream)
                    } catch (e: Exception) {
                        atomic.failWrite(stream)
                        throw e
                    }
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
        fun previous(): Map<Int,String> = synchronized(book) { book.old }
        fun history(): List<String> = synchronized(book) {
            book.entries.values.distinct().filter { it.translation.isNotBlank() }
                .map { it.text + "\n" + it.translation }
        }

        fun adoptPrevious() = synchronized(book) {
            // 历史版本没有保存原文，只能在用户主动确认后按原行号认领。
            val left = book.old.toMutableMap()
            for ((i,t) in book.old) if (i in keys.indices && match(i) == null) {
                book.entries[hand(i)] = Entry(lines[i].text,t)
                left.remove(i)
            }
            book.old = left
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
            if (value.isNullOrEmpty()) book.entries.remove(auto(i))
            else book.entries[hand(i)] = Entry(lines[i].text, value)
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
