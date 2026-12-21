package com.example.subtitleplayer

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.atomic.AtomicInteger

/**
 * 标签编码兜底（顶层函数，扫描与缓存加载共用）：
 * MediaMetadataRetriever 对 GBK 等非标准编码的 ID3 标签会解出乱码
 * （每字节变成 Latin-1 高位字符，如 "å¾®ç¬"），直接当歌名会显示乱码。
 * 特征明显时返回 null，上层回退用文件名（SAF 文件名是 UTF-8，正常）。
 */
internal fun cleanTag(s: String?): String? {
    if (s.isNullOrBlank()) return null
    val high = s.count { it.code in 0x80..0xFF && it != '\uFFFD' }  // Latin-1 高位（替换字符不计高位）
    val repl = s.count { it == '\uFFFD' }
    val cjk = s.count { it.code in 0x4E00..0x9FFF }   // 正常 CJK 字符
    // 低位 ASCII + 少量高位（拉丁/符号）→ 视为正常（拉丁名字、标签）
    if (high == 0 && repl == 0) return s
    // 明显乱码：高位字符占绝大多数 且 没有 CJK → GBK/UTF-8 被误读成 Latin-1；替换字符多也判乱码
    if ((high + repl) * 3 > s.length * 2 && cjk == 0) return null
    return s
}

/**
 * 通过 SAF（系统文件选择器授权）递归扫描一个文件夹树：
 * - 每个子文件夹成为一个歌单（根目录散落的音频归入 [DEFAULT_FOLDER]）
 * - 自动记录所有 .lrc/.vtt/.txt 歌词，供按文件名匹配
 */
class LibraryScanner(
    private val context: Context,
    private val resolver: ContentResolver
) {
    /**
     * 扫描进度回调（3.0.4）：每进入一个文件夹回调一次 ——（已扫文件夹数, 已收歌曲数）。
     *
     * 为什么要有它：大库（几万首）全量扫描要遍历所有目录，粉丝反馈「等半天没有任何提示，
     * 不知道是不是卡死了」。回调在**调用方的工作线程**上触发，UI 更新由调用方自己切主线程。
     */
    var onProgress: ((folders: Int, songs: Int) -> Unit)? = null

    /** 已扫过的文件夹计数（每次新建 scanner 从 0 开始）。 */
    private var scannedFolders = 0

    private val audioExts = setOf(
        "mp3", "m4a", "wav", "flac", "aac", "ogg", "opus", "amr", "wma", "mid", "midi",
        "mp4", "m4v", "m4s"
    )
    private val lyricExts = setOf("lrc", "vtt", "txt", "srt")

    /**
     * 3.0.6：可作封面的图片扩展名。
     *
     * 粉丝（B 站）：「识别文件夹内的图片为软件内封面图片，**不要限制图片格式**，
     * 比如必须 cover.jpg 等」。本地 ASMR 音声的封面常叫 `封面.png`、`folder.jpg`、
     * `ジャケット.jpg`，甚至直接是一串数字——只要文件夹里有图就很有可能就是封面。
     */
    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")

    private data class Audio(
        val uri: Uri, val stem: String, val ext: String, val folder: String,
        val size: Long, val modified: Long, var entryTitle: Lazy<String?>? = null
    )

    private data class Root(
        val label: String,
        val files: MutableList<Audio> = ArrayList(),
        val dash: MutableList<Audio> = ArrayList(),
        var previewFolders: Set<String>? = null,
        var previewCovers: Map<String, Uri> = emptyMap(),
        val lyrics: MutableMap<String, LyricRef> = LinkedHashMap(),
        val images: MutableMap<String, MutableList<Pair<String, Uri>>> = LinkedHashMap()
    )

    internal class IncompleteDirectory : java.io.IOException("SAF directory still loading")

    internal var forceRebuild = false
    internal var hybridRequested = false
    internal var stampReader: ((String) -> Long)? = null
    private var index: HybridDirectoryIndex? = null
    internal val hybridResult: String get() = when {
        index?.enabled != true -> "索引不可用，已使用 SAF 扫描"
        index?.seeded == false -> "目录索引已建立，下次可增量扫描"
        else -> "复用目录 ${index?.reuseCount}/$scannedFolders · 标签缓存 $cachedTags/$tagTotal"
    }
    internal var onPreview: ((MusicLibrary) -> Unit)? = null
    internal var onTags: ((done: Int, total: Int, hits: Int, errors: Int) -> Unit)? = null
    internal var isCurrent: () -> Boolean = { true }
    internal var errors = 0
        private set
    private var cachedTags = 0
    private var tagTotal = 0
    private var discovered = 0
    private var coverPicks = 0
    private var entryReads = 0
    private data class TagBatch(
        val first: Int, val tags: List<RawTags?>, val wallNs: Long, val cpuNs: Long
    )
    private var coverCandidates = mutableMapOf<String, MutableList<Pair<String, Uri>>>()

    fun scan(treeUri: Uri): MusicLibrary = scanAll(listOf(treeUri))

    fun scanAll(roots: List<Uri>): MusicLibrary {
        if (roots.isEmpty()) return MusicLibrary(emptyList(), emptyList(), emptyMap())
        val scans = collect(roots.distinct(), null, null, true)
        return mergeRoots(scans, sort = true, timer = ScanTiming())
    }

    internal fun mergeIncremental(old: MusicLibrary, fresh: RootScan): MusicLibrary =
        rebuildFromExisting(old, fresh, ScanTiming())

    fun scanOneRoot(root: Uri): RootScan =
        collect(listOf(root), null, null, false).single()

    fun scanFolder(
        treeUri: Uri, folderDocId: String, folderName: String
    ): Pair<List<Song>, Map<String, LyricRef>> {
        val scan = collect(listOf(treeUri), folderDocId, folderName, false).single()
        return scan.songs to scan.lyrics
    }

    private fun checkCurrent() {
        if (!isCurrent()) throw java.util.concurrent.CancellationException()
    }

    private fun collect(
        trees: List<Uri>, docId: String?, folder: String?, full: Boolean
    ): List<RootScan> {
        val timer = ScanTiming()
        coverPicks = 0
        entryReads = 0
        val token = LibraryCache.generation
        discovered = 0
        scannedFolders = 0
        errors = 0
        val useFileName = context.getSharedPreferences("player", Context.MODE_PRIVATE)
            .getBoolean("title_from_filename", false)
        index = if (!full) null else HybridDirectoryIndex.begin(
            context, trees, hybridRequested && !forceRebuild, token, isCurrent,
            { row -> row.mime.startsWith("audio/") || extOf(row.name) in audioExts }, stampReader
        )
        if (hybridRequested && index == null) PlaybackLog.log("hybrid fallback: unsupported roots")
        val roots = trees.map { tree ->
            val root = Root(tree.lastPathSegment?.substringAfterLast(':').orEmpty().ifBlank { "根" })
            scanDir(tree, docId ?: DocumentsContract.getTreeDocumentId(tree), folder, root, HashSet())
            root
        }
        onProgress?.invoke(scannedFolders, discovered)
        checkCurrent()
        timer.mark("list")
        val old = if (forceRebuild) emptyMap() else LibraryCache.loadTags(context, timer)
        val results = HashMap<String, RawTags?>()
        val pending = ArrayList<Audio>()
        val seen = HashSet<String>()
        val mediaKeys = HashSet<String>()
        for (root in roots) for (file in root.files) {
            val key = file.uri.toString()
            if (!seen.add(key)) continue
            val tag = old[key]
            if (!forceRebuild && tag != null && tag.matches(file.size, file.modified, file.ext)) {
                results[key] = tag
            } else {
                // 系统记录只供本轮使用，不写入原始标签缓存，普通 SAF 快扫仍可按原文件复核。
                val guess = index?.hint(DocumentsContract.getDocumentId(file.uri))
                    ?.usableTags(file.size, file.modified, file.ext)
                if (guess == null) pending.add(file)
                else {
                    results[key] = guess
                    mediaKeys.add(key)
                }
            }
        }
        val hits = results.size
        val total = seen.size
        cachedTags = hits - mediaKeys.size
        tagTotal = total
        timer.mark("lookup")
        onTags?.invoke(hits, total, hits, 0)
        // 预览不触发拼音初始化，不写盘。m4s 须等同一目录所有候选的轨道都确定。
        if (full && pending.isNotEmpty() && onPreview != null) {
            val preview = roots.map { render(it, results, useFileName, preview = true) }
            if (preview.any { it.songs.isNotEmpty() }) {
                onPreview?.invoke(mergeRoots(preview, sort = false))
            }
        }

        timer.mark("preview")

        // 大批 MP3 用小批次摊薄 Future、队列和进度回调开销。慢容器仍逐个调度。
        val service = ExecutorCompletionService<TagBatch>(workers)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        var workerWall = 0L
        var workerCpu = 0L
        var next = 0
        var jobs = 0
        var inFlight = 0
        var completed = 0
        var mp3 = 0
        var dash = 0
        var empty = 0
        while (completed < pending.size) {
            checkCurrent()
            while (next < pending.size && inFlight < WORKERS * 2) {
                val first = next++
                if (pending.size >= 64 && pending[first].ext == "mp3") {
                    while (next < pending.size && next - first < 4 && pending[next].ext == "mp3") next++
                }
                val end = next
                jobs++
                inFlight++
                service.submit(Callable {
                    val count = active.incrementAndGet()
                    try {
                        peak.updateAndGet { maxOf(it, count) }
                        val start = System.nanoTime()
                        val cpu = android.os.Debug.threadCpuTimeNanos()
                        val values = List(end - first) { offset ->
                            checkCurrent()
                            try {
                                readTags(pending[first + offset])
                            } catch (_: Exception) {
                                null
                            }
                        }
                        TagBatch(first, values, System.nanoTime() - start, android.os.Debug.threadCpuTimeNanos() - cpu)
                    } finally {
                        active.decrementAndGet()
                    }
                })
            }
            val batch = service.take().get()
            inFlight--
            workerWall += batch.wallNs
            workerCpu += batch.cpuNs
            batch.tags.forEachIndexed { offset, tag ->
                val file = pending[batch.first + offset]
                when (file.ext) {
                    "mp3" -> mp3++
                    "m4s" -> dash++
                }
                results[file.uri.toString()] = tag
                if (tag == null) errors++ else if (tag.title.isBlank() && tag.artist.isBlank()) empty++
                completed++
            }
            onTags?.invoke(hits + completed, total, hits, errors)
        }
        timer.mark("tags")
        checkCurrent()
        val scans = roots.map { render(it, results, useFileName, preview = false) }
        timer.mark("render")
        val changedTags = old.size != total - mediaKeys.size || mediaKeys.any { it in old }
        if (pending.isNotEmpty() || (full && (changedTags || forceRebuild))) {
            for (key in mediaKeys) results.remove(key)
            // 失败与缺少文件属性的条目都要移除，尤其是强制重读同大小、同时间的文件失败时。
            for ((key, t) in results) {
                if (t != null && (t.size <= 0 || t.modified <= 0)) results[key] = null
            }
            checkCurrent()
            LibraryCache.saveTags(context, token, results, replace = full)
        }
        if (full) index?.commit(mediaKeys.size)
        else HybridDirectoryIndex.clear(context)
        timer.mark("cacheSubmit")
        PlaybackLog.log(
            "scan: folders=$scannedFolders files=$total hits=$hits misses=${pending.size} reads=$completed " +
                "mp3=$mp3 m4s=$dash empty=$empty errors=$errors force=$forceRebuild " +
                "cpus=${Runtime.getRuntime().availableProcessors()} pool=$WORKERS peak=${peak.get()} jobs=$jobs " +
                "workerWallSum=${workerWall / 1_000_000}ms workerCpuSum=${workerCpu / 1_000_000}ms " +
                "cacheReaderCpu=${timer.cacheReaderCpuNs / 1_000_000}ms " +
                "coverPicks=$coverPicks entryReads=$entryReads ${timer.summary()}"
        )
        return scans
    }

    private fun render(
        root: Root, tags: Map<String, RawTags?>, useFileName: Boolean, preview: Boolean
    ): RootScan {
        val audioOnly = HashSet<String>()
        val waiting = HashSet<String>()
        for (f in root.dash) {
            val t = tags[f.uri.toString()]
            if (preview && t == null) waiting.add(f.folder)
            if (t?.audio == true && t.video == false) audioOnly.add(f.folder)
        }
        val songs = root.files.mapNotNull { f ->
            val t = tags[f.uri.toString()]
            if (f.ext == "m4s") {
                if (f.folder in waiting || t?.audio == false) return@mapNotNull null
                if (f.folder in audioOnly && t?.video != false) return@mapNotNull null
            }
            val title = (if (useFileName) null else cleanTag(t?.title)) ?: f.stem
            val artist = cleanTag(t?.artist)
            Song(
                title = if (title.isNotEmpty() && title.all { it in '0'..'9' }) f.entryTitle?.value ?: title else title,
                uri = f.uri, folder = f.folder, fileStem = f.stem,
                artist = artist ?: f.folder.substringAfterLast('/'),
                size = f.size, lastModified = f.modified, artistFromFolder = artist == null,
                hasVideo = if (f.ext == "m4s") VideoFileRules.resolve(true, t?.video) else null
            )
        }
        // 等轨道信息时预览可能少了整个 m4s 目录，只有歌曲目录集合相同才复用。
        val covers = if (root.images.isEmpty()) emptyMap() else {
            val folders = songs.mapTo(HashSet()) { it.folder }
            if (folders == root.previewFolders) root.previewCovers else {
                coverCandidates = root.images
                coverPicks++
                val picked = pickFolderCovers(folders)
                if (preview) {
                    root.previewFolders = folders
                    root.previewCovers = picked
                }
                picked
            }
        }
        return RootScan(root.label, songs, root.lyrics, covers)
    }

    private fun scanDir(
        tree: Uri, docId: String, path: String?, root: Root, visited: MutableSet<String>, hidden: Boolean = false
    ) {
        checkCurrent()
        if (!visited.add(docId)) return
        scannedFolders++
        onProgress?.invoke(scannedFolders, discovered)
        val folder = path ?: DEFAULT_FOLDER
        val dirs = mutableListOf<Pair<String, String>>()
        val first = root.files.size
        var entry: Uri? = null
        fun query() = listChildren(tree, docId)
        val rows = index?.list(docId, hidden, ::query) ?: query()
        val excluded = hidden || rows.any { it.isNoMedia }
        for (row in rows) {
            val (id, name, mime, size, modified) = row
            if (row.directory) {
                dirs.add(id to name)
                continue
            }
            val ext = extOf(name)
            fun uri() = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            when {
                name.equals("entry.json", true) -> entry = uri()
                mime.startsWith("audio/") || ext in audioExts -> {
                    val file = Audio(uri(), stemOf(name), ext, folder, size, modified)
                    root.files.add(file)
                    if (ext == "m4s") root.dash.add(file)
                    if (++discovered % 64 == 0) {
                        checkCurrent()
                        onProgress?.invoke(scannedFolders, discovered)
                    }
                }
                ext in lyricExts -> {
                    val ref = LyricRef(name, uri(), folder)
                    val stem = stemOf(name)
                    root.lyrics["$folder/${lower(stem)}"] = ref
                    val second = stemOf(stem)
                    if (second != stem) root.lyrics["$folder/${lower(second)}"] = ref
                }
                mime.startsWith("image/") || ext in imageExts ->
                    root.images.getOrPut(folder) { mutableListOf() }.add(name to uri())
            }
        }
        if (first < root.files.size) entry?.let { uri ->
            // 仅纯数字标题需要回退。预览和正式渲染在同一线程，连失败也只尝试一次。
            val title = lazy(LazyThreadSafetyMode.NONE) {
                entryReads++
                readJsonTitle(uri)
            }
            for (i in first until root.files.size) root.files[i].entryTitle = title
        }
        for ((id, name) in dirs) {
            scanDir(tree, id, if (path == null) name else "$path/$name", root, visited, excluded || name.startsWith("."))
        }
    }

    private fun listChildren(tree: Uri, docId: String): List<HybridDirectoryIndex.Row> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val cursor = resolver.query(children, projection, null, null, null)
            ?: throw java.io.IOException("SAF query failed")
        return cursor.use { c ->
            fun requireComplete() {
                val extras = c.extras
                if (extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) throw IncompleteDirectory()
                if (extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw java.io.IOException("SAF provider error")
            }
            val rows = ArrayList<HybridDirectoryIndex.Row>()
            requireComplete()
            while (c.moveToNext()) {
                if (rows.size % 128 == 0) checkCurrent()
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val ext = extOf(name)
                if (mime != DocumentsContract.Document.MIME_TYPE_DIR && !mime.startsWith("audio/") &&
                    !mime.startsWith("image/") && ext !in audioExts && ext !in lyricExts &&
                    ext !in imageExts && !name.equals("entry.json", true) && !name.equals(".nomedia", true)) continue
                rows.add(HybridDirectoryIndex.Row(id, name, mime,
                    runCatching { c.getLong(3) }.getOrDefault(0L),
                    runCatching { c.getLong(4) }.getOrDefault(0L)))
            }
            requireComplete()
            rows
        }
    }

    private fun readTags(file: Audio): RawTags {
        if (file.ext == "mp3") {
            val tags = resolver.openInputStream(file.uri)?.use { Id3TagReader.readStream(it) }
                ?: throw java.io.IOException("SAF open failed")
            return RawTags(file.size, file.modified, file.ext, tags.first.orEmpty(), tags.second.orEmpty())
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, file.uri)
            // 一次打开同时拿到 m4s 的音视频轨标记、标题和歌手。
            val dash = file.ext == "m4s"
            val audio = if (dash) r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) else null
            val video = if (dash) r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) else null
            if (dash && audio == null && video == null) throw java.io.IOException("Unknown tracks")
            return RawTags(
                file.size, file.modified, file.ext,
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty(),
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty(),
                if (dash) audio.equals("yes", true) else null,
                if (dash) video.equals("yes", true) else null
            )
        } finally {
            r.release()
        }
    }

    /** 读 b 站缓存 entry.json 的视频标题（title 或 page_data.part）。 */
    private fun readJsonTitle(uri: Uri): String? {
        return try {
            val text = resolver.openInputStream(uri)
                ?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: return null
            val jo = JSONObject(text)
            jo.optString("title").takeIf { it.isNotBlank() }
                ?: jo.optJSONObject("page_data")?.optString("part")?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 每个文件夹挑一张封面（3.0.6，3.1.1 加强）。
     *
     * 挑选优先级交给 [CoverPickRules]（分三档：明确封面 / 可能有 / 看不出），
     * 同档内按名称排序，保证结果稳定可预期。
     *
     * 保留有歌曲的目录及其祖先目录的图片；无关的纯图片目录不参与。
     */
    private fun pickFolderCovers(foldersWithSongs: Set<String>): Map<String, Uri> {
        if (coverCandidates.isEmpty()) return emptyMap()
        val libraryFolders = mutableSetOf<String>()
        for (folder in foldersWithSongs) {
            var current: String? = folder
            while (current != null && libraryFolders.add(current)) {
                current = parentFolderOf(current)
            }
        }
        val out = HashMap<String, Uri>()
        for ((folder, candidates) in coverCandidates) {
            if (folder !in libraryFolders) continue
            if (candidates.isEmpty()) continue
            // 3.1.1：分档挑选（原来是 9 个关键词的布尔判断）。
            // 原来的写法覆盖不到音声素材的实际命名 —— `RJ01234567_img_main.jpg`、
            // `パッケージ.png`、`（封面）（有logo）.png` 一个都不命中，
            // 于是退化成按名称取第一个，常挑到 `サンプル1.jpg` 这种试听截图。
            val best = candidates.minWithOrNull(::compareImages)
                ?: continue
            out[folder] = best.second
        }
        applyChildFolderCovers(out, foldersWithSongs, libraryFolders)
        // 3.0.6：**向下继承** —— 最常见的情形是「根目录放一张图，各子文件夹都没有」，
        // 那种图通常就是整张碟的封面。不继承的话，只有根目录那层有封面，
        // 用户点进子文件夹又全变回文件夹图标，看起来就像「封面识别没生效」。
        // 只补空缺，不覆盖子文件夹自己的图。
        for (folder in foldersWithSongs) {
            if (out.containsKey(folder)) continue
            var parent = parentFolderOf(folder)
            while (parent != null) {
                val inherited = out[parent]
                if (inherited != null) {
                    out[folder] = inherited
                    break
                }
                parent = parentFolderOf(parent)
            }
        }
        return out
    }

    // 不同图片目录可能各有一张 cover.jpg，不能依赖提供方返回顺序。
    private fun compareImages(a: Pair<String, Uri>, b: Pair<String, Uri>): Int {
        val byName = CoverPickRules.compare(a.first, b.first)
        return if (byName != 0) byName else a.second.compareTo(b.second)
    }

    /**
     * 子目录里的图也算这个文件夹的封面（3.1.1）。
     *
     * 粉丝原话：「检测封面时可以读取 **rj 号文件夹下**美的（封面）（有logo）等字样的图片吗」。
     * DLsite 素材解包后的结构经常是：
     *
     * ```
     * RJ01234567/
     *   ├── RJ01234567.wav
     *   └── 画像/            ← 图全在这里，本目录一张都没有
     *       └── 封面.png
     * ```
     *
     * 原实现只认「歌曲所在目录自己的图」，这种结构一张都读不到 ——
     * 用户看到的还是默认音符图标。
     *
     * 限定条件（避免又去捡壁纸）：
     * - 只往下找**一层**（RJ 号目录底下的一级子目录），不深挖整棵树；
     * - 跳过含音频的子树。只有分碟、没有本层歌曲时，仅从专门的图片目录取图；
     * - 扫描根可能包含许多作品，仅当根层有歌曲时才从专门的图片目录补图；
     * - 只补空缺，不覆盖目录自己已有的封面。
     */
    private fun applyChildFolderCovers(
        out: MutableMap<String, Uri>,
        foldersWithSongs: Set<String>,
        libraryFolders: Set<String>
    ) {
        if (coverCandidates.isEmpty()) return
        // 每个图片目录只检查自己的直接父目录，避免歌单数 × 图片目录数次比较。
        val best = HashMap<String, Pair<String, Uri>>()
        for ((folder, candidates) in coverCandidates) {
            if (folder in libraryFolders) continue
            val parent = parentFolderOf(folder) ?: continue
            if (parent !in libraryFolders || parent in out) continue
            if (parent == DEFAULT_FOLDER && parent !in foldersWithSongs) continue
            if ((parent == DEFAULT_FOLDER || parent !in foldersWithSongs) &&
                folder.substringAfterLast('/').lowercase(Locale.ROOT) !in ART_DIRS) continue
            for (candidate in candidates) {
                val previous = best[parent]
                if (previous == null || compareImages(candidate, previous) < 0) {
                    best[parent] = candidate
                }
            }
        }
        for ((parent, candidate) in best) out[parent] = candidate.second
    }

    /**
     * 文件夹的父路径（3.0.6）。
     *
     * 根层音频/图片的 folder 是 [DEFAULT_FOLDER]（「根目录」），所以：
     * `A/B` → `A`，`A` → 「根目录」，顶层 → null（到头了）。
     */
    private fun parentFolderOf(folder: String): String? {
        if (folder.isEmpty() || folder == DEFAULT_FOLDER) return null
        val i = folder.lastIndexOf('/')
        return if (i > 0) folder.substring(0, i) else DEFAULT_FOLDER
    }

    private fun extOf(name: String): String {
        val i = name.lastIndexOf('.')
        return if (i >= 0) name.substring(i + 1).lowercase(Locale.getDefault()) else ""
    }

    companion object {
        private val ART_DIRS = setOf("画像", "图片", "封面", "cover", "covers", "images", "artwork")
        private const val WORKERS = 3
        private val workers = java.util.concurrent.Executors.newFixedThreadPool(WORKERS)
        const val DEFAULT_FOLDER = "根目录"

        /**
         * 多根合并歌单名：相对路径只在单个根出现 → 直接用原名；
         * 跨根同名 → 加「根名/」前缀消歧（避免不同根同名子文件夹串成一个歌单）。
         */
        internal fun mergedFolderName(label: String, rel: String, relRootCounts: Map<String, Int>): String =
            if ((relRootCounts[rel] ?: 0) > 1) "$label/$rel" else rel

        /**
         * 把「每个根各自的扫描结果」按多根命名规则合并成一个曲库（2.13）。
         *
         * 抽成独立函数是为了让**增量添加文件夹**走完全相同的合并路径：
         * 增量场景 = 「已有库对应一个虚拟根」+「新根」两次扫描结果一并合并，
         * 合并规则只此一处，不会出现两份副本走样。
         *
         * 放在 companion 里（2.16）：它只依赖 [mergedFolderName] 与各数据类，
         * 不碰 context/resolver，放这儿测试才能直接调用（原先写成实例方法，
         * 而单测按 `LibraryScanner.mergeRootScans(...)` 调用 → 编译不过）。
         */
        fun mergeRootScans(scans: List<RootScan>): MusicLibrary = mergeRoots(scans, sort = true)

        private fun mergeRoots(
            scans: List<RootScan>, sort: Boolean, timer: ScanTiming? = null
        ): MusicLibrary {
            if (scans.isEmpty()) return MusicLibrary(emptyList(), emptyList(), emptyMap())
            // 统计每个相对路径出现在几个根里（>1 才需要消歧）
            val relCounts = HashMap<String, Int>()
            if (scans.size > 1) for (scan in scans) {
                for (rel in scan.songs.mapTo(HashSet()) { it.folder }) {
                    relCounts[rel] = (relCounts[rel] ?: 0) + 1
                }
            }
            // 按最终名合并（同一相对路径跨根重命名结果一致，缓存进 renamed）
            val lyrics = mutableMapOf<String, LyricRef>()
            val folderCovers = mutableMapOf<String, Uri>()
            val all = mutableListOf<Song>()
            val seenSongs = HashSet<String>()
            for (scan in scans) {
                val renamed = HashMap<String, String>() // 相对路径 -> 最终歌单名
                fun finalName(rel: String): String =
                    renamed.getOrPut(rel) { mergedFolderName(scan.label, rel, relCounts) }
                for ((k, ref) in scan.lyrics) {
                    if (relCounts.isEmpty()) {
                        lyrics[k] = ref
                        continue
                    }
                    // 歌词 key 格式恒为「相对路径/stem」（scanDir 注册），拆开重拼最终前缀
                    val folder = finalName(k.substringBeforeLast('/'))
                    lyrics["$folder/${k.substringAfterLast('/')}"] =
                        if (folder == ref.folder) ref else ref.copy(folder = folder)
                }
                // 3.0.6：封面跟着歌单一起改名（否则多根时封面按相对路径查不到）
                for ((rel, uri) in scan.folderCovers) {
                    folderCovers[finalName(rel)] = uri
                }
                for (song in scan.songs) {
                    if (!seenSongs.add(song.uri.toString())) continue
                    val folder = finalName(song.folder)
                    val fixed = if (folder == song.folder) song else song.copy(folder = folder)
                    all.add(fixed)
                }
            }
            return buildLibrary(all, lyrics, folderCovers, sort, timer)
        }

        private fun buildLibrary(
            all: List<Song>, lyrics: Map<String, LyricRef>, covers: Map<String, Uri>,
            sort: Boolean, timer: ScanTiming?
        ): MusicLibrary {
            timer?.mark("merge")
            val ordered = if (sort) NameOrder.sortedByNames(all) { it.title } else all
            timer?.mark("songSort")
            val groups = ordered.groupBy { it.folder }.map { Playlist(it.key, it.value) }
            timer?.mark("group")
            val playlists = if (sort) NameOrder.sortedByNames(groups) { it.name } else groups
            timer?.mark("playlistSort")
            val refs = if (sort) indexedLyrics(lyrics) else lyrics
            if (timer != null) {
                timer.mark("lyricIndex")
                PlaybackLog.log("scan sort: songs=${ordered.size} playlists=${playlists.size} ${timer.summary()}")
            }
            return MusicLibrary(playlists, ordered, refs, covers)
        }

        /**
         * 增量：把**已有曲库**与**新根的扫描结果**合并（2.13）。
         *
         * 做法是把已有库当成一个「虚拟根」：它的 folder / 歌词 key 已经是最终名（消歧过的），
         * 而新根的还是相对路径。调用方已确认两者**不撞名**（撞名会退回全量重扫），
         * 因此消歧对两边都不会发生，可以直接拼接：
         * ① 旧数据**原样保留**（连歌词 key 都不重写——旧缓存允许无路径 key，重写会毁掉它）；
         * ② 新根的相对路径即最终名，直接沿用；
         * ③ 去重后重建 playlists（与 [mergeRootScans] 相同的排序契约）。
         *
         * 这与「全量重扫」的结果一致，但省掉了对旧文件夹的重新遍历。
         */
        fun rebuildFromExisting(old: MusicLibrary, fresh: RootScan): MusicLibrary =
            rebuildFromExisting(old, fresh, null)

        private fun rebuildFromExisting(
            old: MusicLibrary, fresh: RootScan, timer: ScanTiming?
        ): MusicLibrary {
            val all = mutableListOf<Song>()
            val seen = HashSet<String>()
            for (s in old.allSongs) {
                if (seen.add(s.uri.toString())) all.add(s)
            }
            for (s in fresh.songs) {
                if (seen.add(s.uri.toString())) all.add(s)
            }
            val lyrics = HashMap<String, LyricRef>(old.lyrics)
            lyrics.putAll(fresh.lyrics)
            // 3.0.6：封面也合并（旧库的保留，新根的补上）
            val folderCovers = HashMap<String, Uri>(old.folderCovers)
            folderCovers.putAll(fresh.folderCovers)
            return buildLibrary(all, lyrics, folderCovers, sort = true, timer = timer)
        }

        /**
         * 增量扫描是否必须退回全量（2.13）。
         *
         * 判断「新根的相对路径」与「已有库里的文件夹名」是否撞名。撞名时跨根消歧规则
         * 会让**已有**歌单名字也改变（如已有的 `Music` 要变 `根A/Music`），
         * 增量结果就会与全量不一致 —— 此时必须全量重扫。
         *
         * `"/rel"` 后缀匹配覆盖消歧后的 `根X/rel` 形式。
         *
         * @param existingNames 已有库里的文件夹名（歌单名 + 歌词所在目录）
         * @param newRels 新根的相对路径（歌曲所在文件夹 + 歌词所在目录）
         */
        internal fun needsFullRescan(existingNames: Set<String>, newRels: Set<String>): Boolean =
            newRels.any { rel ->
                existingNames.any { n -> n == rel || n.endsWith("/$rel") }
            }

        private fun stemOf(name: String): String {
            val i = name.lastIndexOf('.')
            return if (i > 0) name.substring(0, i) else name
        }

        private fun lower(s: String): String = s.lowercase(Locale.getDefault())

        /**
         * 按歌曲查找歌词：
         * 1) 精确匹配：同文件夹 + 文件名 stem（歌词文件名可能带 .mp3 后缀，双 stem 已注册）
         * 2) 全局兜底：仅当全局唯一（同名歌曲不同目录时宁可读不到也不串行）
         */
        fun findLyric(song: Song, lyrics: Map<String, LyricRef>): LyricRef? {
            if (lyrics.isEmpty()) return null
            val folder = song.folder
            // 匹配候选（按精确度排序，全部尝试）：
            // 1. uri 完整文件名（含音频扩展名，如 歌名.mp3）——命中各自的 歌名.mp3.vtt；
            //    避免同名不同格式（歌名.mp3 + 歌名.flac 各带格式后缀歌词）时兜底 key 互相覆盖错配
            // 2. fileStem（新扫描/新缓存，文件名去扩展名）
            // 3. title / title 去扩展名（最后兜底；某些 provider 的 uri 是数字 id 拿不到文件名）
            val stems = linkedSetOf<String>()
            val fileName = fileNameFromUri(song.uri)
            if (fileName.isNotBlank()) stems.add(fileName)
            if (song.fileStem.isNotBlank()) stems.add(song.fileStem)
            stems.add(stemOf(song.title))
            stems.add(song.title)
            // 新格式（带路径）精确匹配
            for (st in stems) {
                lyrics["$folder/${lower(st)}"]?.let { return it }
            }
            // 全局兜底（限同文件夹或旧缓存无路径格式）：只用文件名来源（uri 完整名/fileStem），
            // 不用 title——粉丝案例：音声 title 带序号前缀（如 "02. 歌名"）会撞到别的文件夹
            // 同系列文件的歌词 key，导致"毫不相干的歌词"错配。跨文件夹一律不匹配。
            val nameStems = linkedSetOf<String>()
            if (fileName.isNotBlank()) nameStems.add(fileName)
            if (song.fileStem.isNotBlank()) nameStems.add(song.fileStem)
            val lowerNameStems = nameStems.map { lower(it) }
            // 同一歌词的双 key（歌名.mp3 + 歌名 指向同一 ref）先去重再计数。
            // 文件夹按路径后缀对齐（1.31）：多根合并会给歌单加「根名/」前缀，重命名前后
            // 新旧数据可能一边带前缀一边不带（歌单名已改、歌词 key 未跟上，或反之）。
            // key 的文件夹与 song.folder 呈路径后缀关系即视为同一文件夹；
            // 仍要求全局唯一命中，跨根同名文件夹各有一份时数量 > 1 拒配，绝不串行。
            if (lyrics is IndexedLyrics && lowerNameStems.none { lyrics.mayContain(it) }) return null
            val suffixes = lowerNameStems.map { "/$it" }
            var match: LyricRef? = null
            for ((key, ref) in lyrics) {
                if (key !in lowerNameStems && suffixes.none { key.endsWith(it) }) continue
                val parent = key.substringBeforeLast('/', "")
                if (parent.isNotEmpty() && parent != folder &&
                    !parent.endsWith("/$folder") && !folder.endsWith("/$parent")) continue
                if (match != null && match != ref) return null
                match = ref
            }
            return match
        }

        /** 从 SAF 文档 uri 提取完整文件名（保留扩展名，如 歌名.mp3）。旧缓存 Song 无 fileStem 时用。 */
        private fun fileNameFromUri(uri: Uri): String {
            val raw = uri.lastPathSegment ?: return ""
            val decoded = try {
                java.net.URLDecoder.decode(raw, "UTF-8")
            } catch (e: Exception) {
                raw
            }
            return decoded.substringAfterLast('/')
        }
    }
}
