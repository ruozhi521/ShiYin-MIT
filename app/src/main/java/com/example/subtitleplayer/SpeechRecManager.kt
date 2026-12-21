package com.example.subtitleplayer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.floor

/**
 * 歌词识别（sherpa-onnx 离线 zipformer，支持日 / 中 / 韩三语）。
 *
 * 2.0 改进：
 * - 模型下载按「角色 + 候选文件名」解析（HF 镜像仓库的 joiner 只有 fp32 版，
 *   之前写死 int8 名导致必 404）；hf-mirror 国内源优先，拒绝 HTML 错误页
 * - **实时识别**：每个窗口的结果单独保存到本次草稿，取消也保留已完成部分，
 *   并通过 onWindowDone 回调
 *   实时上抛（UI 预览 + 逐窗翻译联动）
 * - **台本热词**：提供台本文本时生成 sherpa hotwords 文件
 *   （modified_beam_search + 词组 1.5 分），专有名词识别率显著提升
 */
object SpeechRecManager {

    /**
     * 模型根目录名。
     *
     * 3.1 起目录结构变成「每个模型一个子目录」，但**日语沿用历史目录**
     * （根目录本身），见 [dirFor]。这样老用户已下载的 165 MB 不需要迁移、
     * 也不会因为改名而「模型凭空消失」—— 迁移是这类改动最容易踩的坑。
     */
    private const val MODEL_ROOT = "asr_model"
    private const val HOTWORDS_FILE = "asr_hotwords.txt"

    /** 当前选中的模型 id（prefs 里存 ascii id，见 [AsrModelSpecs]）。 */
    const val KEY_ASR_MODEL_ID = "asr_model_id"

    /**
     * 识别前用 VAD 跳过「没人声」的窗口（3.1）。
     *
     * ⚠️ 3.1 定稿时把默认值从「开」改成「关」，原因是风险不对称：
     * VAD 一旦误判（把有人声的窗判成纯音乐），损失是**整窗内容全丢** ——
     * 现在整个窗口，丢起来非常刺眼，正好对应粉丝说的「甚至漏个小 30 秒去」。
     * 反过来，关掉 VAD 的代价只是「纯音乐段会被送进去识别」，最多多出几行无意义的词，
     * 用户看得见、也能重识别一次。
     *
     * 而且这个阈值（Silero 常见默认 0.5）没针对**歌声**调过 —— 唱歌的音高、
     * 气息、混音处理都和说话差很多，误杀轻声句完全可能。所以在拿到真机音频
     * 验证之前，不该让它默认生效。
     */
    const val KEY_ASR_VAD = "asr_vad"
    const val KEY_JA_SHORT_WINDOWS = "asr_ja_short_windows"

    /** 识别前降噪（3.1，默认关 —— 对已混好的音乐可能削掉人声细节）。 */
    const val KEY_ASR_DENOISE = "asr_denoise"

    private fun prefs(context: Context) =
        context.getSharedPreferences("player", Context.MODE_PRIVATE)

    /** 热词条数上限：太多会拖慢 modified_beam_search 且收益递减。 */
    private const val MAX_HOTWORDS = 120

    /** 当前选中的模型规格（未设置过 → 日语，与 3.1 之前的行为完全一致）。 */
    fun currentSpec(context: Context): AsrModelSpecs.Spec =
        AsrModelSpecs.byId(
            context.getSharedPreferences("player", Context.MODE_PRIVATE)
                .getString(KEY_ASR_MODEL_ID, AsrModelSpecs.DEFAULT_ID)
        )

    /**
     * 某模型的文件目录。
     *
     * ⚠️ 日语的目录就是**根目录本身**，不是 `asr_model/ja`。
     * 这是刻意的：3.1 之前所有用户都把日语模型下在根目录，
     * 换结构会让他们的模型「失效」（判定找不到 → 要求重下 165 MB）。
     * 新语言从各自子目录起步，两边文件名虽然相同（都叫
     * `encoder-epoch-99-avg-1.int8.onnx`）但物理隔离，不会互相覆盖。
     */
    fun dirFor(context: Context, spec: AsrModelSpecs.Spec): File {
        val root = File(context.filesDir, MODEL_ROOT)
        return if (spec.id == AsrModelSpecs.DEFAULT_ID) root else File(root, spec.id)
    }

    /** 旧调用点兼容：当前模型的目录。 */
    fun modelDir(context: Context): File = dirFor(context, currentSpec(context))


    /**
     * 某角色已就绪的文件名（不存在、或**长度对不上账本**时返回 null）。
     *
     * 3.0.1：判定从「存在且 > 1KB」收紧为按账本核对（见 [AsrModelRules]）。
     * 粉丝反馈「点『生成歌词』的确定之后就闪退」—— 下载中途断流留下的半截 onnx
     * 被当成「已就绪」喂给 sherpa，正是这类闪退的来源之一。
     */
    private fun resolvedFile(
        context: Context,
        spec: AsrModelSpecs.Spec,
        role: String
    ): File? {
        val mf = spec.files.firstOrNull { it.role == role } ?: return null
        val sizes = loadSizes(context, spec)
        val dir = dirFor(context, spec)
        for (name in mf.candidates) {
            val f = File(dir, name)
            if (!f.exists()) continue
            val len = f.length()
            if (!AsrModelRules.isUsable(name, len, ChineseAsrFiles.size(name) ?: sizes[name])) {
                // 只给「看着像模型但长度不对」的情况记日志，免得天天刷 0 字节的噪音
                if (len > 1024) {
                    PlaybackLog.log(
                        "asr model rejected $name: ${len}B (expected ${sizes[name] ?: "unknown"})"
                    )
                }
                continue
            }
            if (!AsrVocabulary.matches(spec.id, name, f)) continue
            return f
        }
        return null
    }

    /** 读「完整大小」账本；不存在或损坏时返回空表（退化成下限判定，不比原来差）。 */
    private fun loadSizes(context: Context, spec: AsrModelSpecs.Spec): Map<String, Long> = try {
        val f = File(dirFor(context, spec), AsrModelRules.SIZES_FILE)
        if (f.exists()) AsrModelRules.parseSizes(f.readText()) else emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    /**
     * 记下刚下完的文件大小。**只有拿到服务器声明的长度（[total] > 0）才记** ——
     * 记一个来路不明的值比不记更糟（会把坏文件自证成好的）。
     * 写入与前几轮的 store 同套纪律：先写 `.tmp` 再 rename。
     */
    private fun recordSize(
        context: Context,
        spec: AsrModelSpecs.Spec,
        name: String,
        total: Long
    ) {
        if (total <= 0) return
        try {
            val all = loadSizes(context, spec).toMutableMap()
            all[name] = total
            val dir = dirFor(context, spec).apply { mkdirs() }
            val tmp = File(dir, AsrModelRules.SIZES_FILE + ".tmp")
            tmp.writeText(AsrModelRules.serializeSizes(all))
            val target = File(dir, AsrModelRules.SIZES_FILE)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            PlaybackLog.log("asr recordSize failed: ${e.message}")
        }
    }

    /** 日语沿用根目录，中文和韩语是其子目录。只清理当前语言的文件。 */
    internal fun clearModelFiles(dir: File, spec: AsrModelSpecs.Spec): Boolean {
        val names = spec.files.flatMap { it.candidates }.flatMap { listOf(it, "$it.part", "$it.tmp") } +
            listOf(AsrModelRules.SIZES_FILE, HOTWORDS_FILE)
        return names.map { File(dir, it) }.filter { it.isFile }.map { it.delete() }.all { it }
    }

    /** 当前选中的模型是否就绪。 */
    fun isModelReady(context: Context): Boolean = isModelReady(context, currentSpec(context))

    fun isModelReady(context: Context, spec: AsrModelSpecs.Spec): Boolean {
        // bpe 模型缺 bpe.model 时加载会失败，所以要求清单里每一项都在
        return spec.files.all { resolvedFile(context, spec, it.role) != null }
    }

    fun missingFiles(context: Context, spec: AsrModelSpecs.Spec): List<String> =
        spec.files.filter { resolvedFile(context, spec, it.role) == null }.map { it.candidates.first() }

    /**
     * 下载模型（后台线程）。onProgress(第几个文件 0-based, 当前文件百分比)。
     * 每个文件按 候选名 × 镜像源 全组合尝试；单个源限时防挂死。
     */
    fun downloadModel(
        context: Context,
        onProgress: (fileIndex: Int, filePercent: Int) -> Unit,
        onDone: (ok: Boolean, errMsg: String?) -> Unit,
        isCancelled: () -> Boolean = { cancelFlagForTest }
    ) {
        val spec = currentSpec(context)
        Thread {
            // 同语言的重试等旧连接退出，避免取消后立即重开时同时写入同一分片。
            synchronized(spec) {
                val dir = dirFor(context, spec).apply { mkdirs() }
                for ((idx, mf) in spec.files.withIndex()) {
                    val existing = resolvedFile(context, spec, mf.role)
                    if (existing != null) {
                        onProgress(idx, 100)
                        continue
                    }
                    onProgress(idx, 0)
                    var downloaded: File? = null
                    var lastErr: String? = null
                    // 整体重试 4 轮（镜像小文件请求时好时坏，实测需要多试）；
                    // 退避递增 3/6/9 秒，防忙时连续撞墙
                    attempt@ for (attempt in 0 until 4) {
                        if (isCancelled()) return@Thread
                        if (attempt > 0) {
                            PlaybackLog.log("asr model retry #${attempt + 1} for ${mf.role}")
                            Thread.sleep(3000L * attempt)
                        }
                        for (base in spec.sources) {
                            for (name in mf.candidates) {
                                if (isCancelled()) return@Thread
                                try {
                                    val size = ChineseAsrFiles.size(name)
                                    val tmp = File(dir, "$name.part")
                                    val offset = if (size != null && tmp.length() < size) tmp.length() else 0L
                                    val (conn, reported) = openDownload(base + name, offset)
                                    val total = size ?: reported
                                    try {
                                        var acc = if (size == null) 0L else ChineseAsrFiles.writeOffset(
                                            offset, conn.responseCode, conn.getHeaderField("Content-Range"), size
                                        ) ?: throw java.io.IOException("下载区间不匹配")
                                        var lastPct = -1
                                        var sane = true
                                        try {
                                            conn.inputStream.use { input ->
                                                FileOutputStream(tmp, acc > 0).use { out ->
                                                    val buf = ByteArray(64 * 1024)
                                                    var first = acc == 0L
                                                    while (true) {
                                                        // 收满长度立即结束：hf-mirror 等代理不会主动断流，
                                                        // 等 EOF 会卡到读超时（2.0 实测）
                                                        if (total > 0 && acc >= total) break
                                                        if (isCancelled()) return@Thread
                                                        val n = input.read(buf)
                                                        if (n < 0) break
                                                        if (first && n > 0 && AsrVocabulary.rejectsPrefix(name, buf[0])) {
                                                            sane = false
                                                            break
                                                        }
                                                        first = false
                                                        out.write(buf, 0, n)
                                                        acc += n
                                                        if (mf.role == "tokens" && acc > 1_048_576L) break
                                                        if (total > 0) {
                                                            val pct = ((acc * 100) / total).toInt().coerceIn(0, 99)
                                                            if (pct != lastPct) onProgress(idx, pct)
                                                            lastPct = pct
                                                        }
                                                    }
                                                }
                                            }
                                        } catch (e: java.net.SocketTimeoutException) {
                                            // 只有能通过完整词表校验时才接受无长度响应的超时。
                                            if (mf.role != "tokens") throw e
                                        }
                                        if (isCancelled()) return@Thread
                                        if (!sane || !AsrModelRules.isUsable(name, acc, total.takeIf { it > 0 }) ||
                                            !AsrVocabulary.matches(spec.id, name, tmp) || !ChineseAsrFiles.matches(name, tmp)) {
                                            if (!sane || acc >= total) tmp.delete()
                                            lastErr = "$name 文件不完整或与${spec.displayName}模型不匹配"
                                            continue
                                        }
                                        val target = File(dir, name)
                                        if (!tmp.renameTo(target)) throw java.io.IOException("无法保存 $name")
                                        // 3.0.1：把服务器声明的长度记进账本，之后按它核对完整性
                                        recordSize(context, spec, name, if (mf.role == "tokens") acc else total)
                                        downloaded = target
                                        onProgress(idx, 100)
                                        PlaybackLog.log("asr model OK ${mf.role} <- $base$name (${acc}B)")
                                        break@attempt
                                    } finally {
                                        conn.disconnect()
                                        if (size == null) tmp.delete()
                                    }
                                } catch (e: Exception) {
                                    lastErr = "$name ${e.javaClass.simpleName}: ${e.message}"
                                }
                            }
                        }
                    }
                    if (downloaded == null) {
                        PlaybackLog.log("asr model download FAIL ${mf.role}: $lastErr")
                        onDone(false, "${mf.role} 文件（$lastErr）")
                        return@Thread
                    }
                }
                PlaybackLog.log("asr model download ALL DONE")
                onDone(true, null)
            }
        }.start()
    }

    
    /**
     * 打开下载连接（手动跟随重定向，最多 5 跳），并尽力解析出文件总长度。
     *
     * 为什么不交给 HttpURLConnection 自动跟随：hf-mirror 对非 LFS 小文件
     * （就是 tokens.txt）返回 307 → /api/resolve-cache，最终响应是 Cloudflare 的
     * chunked（无 Content-Length）。自动跟随会把中间 307 上的 Content-Range 丢掉，
     * 于是拿不到长度、只能死等 EOF —— 这正是 2.0「下载总是卡在 tokens.txt」的根因。
     * 手动跟随既能在 307 响应头读到 Content-Range/X-Linked-Size，又能继续取到数据流。
     */
    private fun openDownload(url: String, offset: Long): Pair<HttpURLConnection, Long> {
        var urlStr = url
        var total = -1L
        var hops = 0
        while (true) {
            val c = URL(urlStr).openConnection() as HttpURLConnection
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "ShiYin/3.2")
            // 明确要未压缩：gzip 会让 Content-Length 与实际读到的字节数对不上
            c.setRequestProperty("Accept-Encoding", "identity")
            // 带 Range：这样响应里会回 Content-Range，里面就带总长度
            c.setRequestProperty("Range", "bytes=$offset-")
            val code = c.responseCode
            parseTotalLen(c)?.let { if (it > 0) total = it }
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                hops++
                if (loc.isNullOrBlank() || hops > 5) {
                    throw java.io.IOException("redirect $code without usable location")
                }
                urlStr = try {
                    java.net.URI(urlStr).resolve(loc).toString()
                } catch (e: Exception) {
                    loc
                }
                continue
            }
            if (code !in 200..299) {
                c.disconnect()
                throw java.io.IOException("HTTP $code")
            }
            if (total <= 0 && c.contentLengthLong > 0) total = c.contentLengthLong
            return c to total
        }
    }

    /** 响应头里的总长度：X-Linked-Size，或 Content-Range「bytes 0-45753/45754」的 45754。 */
    private fun parseTotalLen(c: HttpURLConnection): Long? = try {
        c.getHeaderField("X-Linked-Size")?.trim()?.toLongOrNull()
            ?: c.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
    } catch (e: Exception) {
        null
    }

    /** 测试钩子（仅单测用）：置 true 可提前中止下载循环。 */
    @Volatile
    var cancelFlagForTest: Boolean = false


    /** 手动导入模型文件（SAF 多选）：文件名匹配任一候选即拷入模型目录。返回成功数。 */
    fun importModelFiles(context: Context, uris: List<Uri>, spec: AsrModelSpecs.Spec): Int = synchronized(spec) {
        val dir = dirFor(context, spec).apply { mkdirs() }
        val known = spec.files.flatMap { it.candidates }.toSet()
        var imported = 0
        for (u in uris) {
            try {
                val name = queryDisplayName(context, u)
                    ?: u.lastPathSegment?.substringAfterLast('/') ?: continue
                if (name !in known) continue
                val tmp = File(dir, "$name.tmp")
                context.contentResolver.openInputStream(u)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                } ?: continue
                val len = tmp.length()
                // 3.0.1：手动导入也按账本核对 —— 用户在浏览器里下到一半的文件，
                // 在这里就被拒掉，而不是等识别时把半个 onnx 喂给 sherpa 再崩。
                // 账本里没有记录（纯手动导入、从没下载过）时退化为下限判定。
                val expected = if (name == "tokens.txt" || name == "bpe.model") null
                    else ChineseAsrFiles.size(name) ?: loadSizes(context, spec)[name]
                if (AsrModelRules.isUsable(name, len, expected) && AsrVocabulary.matches(spec.id, name, tmp) &&
                    ChineseAsrFiles.matches(name, tmp)) {
                    val target = File(dir, name)
                    if (!tmp.renameTo(target)) throw java.io.IOException("无法替换 $name")
                    File(dir, "$name.part").delete()
                    recordSize(context, spec, name, len)
                    imported++
                    PlaybackLog.log("asr import OK $name (${len}B)")
                } else {
                    PlaybackLog.log(
                        "asr import REJECT $name (${len}B, expected ${loadSizes(context, spec)[name] ?: "unknown"})"
                    )
                    tmp.delete()
                }
            } catch (e: Exception) {
                PlaybackLog.log("asr import THREW ${e.message}")
            }
        }
        PlaybackLog.log("asr import done: $imported files")
        imported
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    // ---------- 台本 → 热词 ----------

    /** tokens.txt 符号表（cjkchar 逐字查表用），按「文件路径+大小」缓存。 */
    private val symbolCache = HashMap<String, Set<String>>()

    private fun symbolTable(context: Context, spec: AsrModelSpecs.Spec): Set<String>? {
        val f = resolvedFile(context, spec, "tokens") ?: return null
        val key = f.absolutePath + ":" + f.length()
        synchronized(symbolCache) { symbolCache[key]?.let { return it } }
        return try {
            val set = HashSet<String>(8192)
            f.bufferedReader(Charsets.UTF_8).useLines { seq ->
                for (line in seq) {
                    val sym = line.substringBefore('\t').trim()
                    if (sym.isNotEmpty()) set.add(sym)
                }
            }
            if (set.isEmpty()) return null
            synchronized(symbolCache) { symbolCache[key] = set }
            PlaybackLog.log("asr symbol table: ${set.size} symbols")
            set
        } catch (e: Exception) {
            PlaybackLog.log("asr symbol table THREW: ${e.message}")
            null
        }
    }

    /**
     * 台本文本 → sherpa hotwords 文件（每行「词组 :1.5」，去重、限长限量）。
     * modified_beam_search 下热词显著提升专有名词识别率。
     *
     * **必须按模型符号表逐字过滤**：日语模型 tokens.txt 只有 ASCII + 假名 + 日文汉字，
     * 台本里的简体中文（说/语/们…）、特殊符号都不在表内；sherpa-onnx 在
     * modified_beam_search 把热词转 token id 时找不到 symbol，会在 native 层直接
     * exit/abort 杀掉进程——Java 侧 try/catch 拦不住，用户看到的就是「一用台本就闪退」。
     * 所以只保留「每个字符都在符号表里」的词；过滤后为空就返回 null
     * （调用方回退 greedy_search，不启用热词），功能降级但不崩。
     */
    private fun writeHotwords(context: Context, spec: AsrModelSpecs.Spec, scriptText: String): File? {
        return try {
            val sym = symbolTable(context, spec) ?: run {
                PlaybackLog.log("asr hotwords skipped: no symbol table")
                return null
            }
            val phrases = LinkedHashSet<String>()
            for (raw in scriptText.lines()) {
                for (seg in raw.split(Regex("[。！？!?.,、，…\\s　]+"))) {
                    val p = seg.trim()
                    if (p.isEmpty() || p.length < 2 || p.length > 20) continue
                    if (p.all { it.isDigit() || it in "0-9.-" }) continue
                    // 模型符号表里没有的字符：整词丢弃（否则 native 层直接崩）
                    if (!p.all { sym.contains(it.toString()) }) continue
                    phrases.add(p)
                    if (phrases.size >= MAX_HOTWORDS) break
                }
                if (phrases.size >= MAX_HOTWORDS) break
            }
            if (phrases.isEmpty()) {
                PlaybackLog.log("asr hotwords: 0 phrases survived symbol-table filter")
                return null
            }
            val f = File(dirFor(context, spec), HOTWORDS_FILE)
            f.writeText(phrases.joinToString("\n") { "$it :1.5" })
            PlaybackLog.log("asr hotwords: ${phrases.size} phrases (symbol-filtered)")
            f
        } catch (e: Exception) {
            PlaybackLog.log("asr hotwords THREW: ${e.message}")
            null
        }
    }

    // ---------- 主入口：识别并生成歌词 ----------

    /**
     * 识别并生成歌词（实时）。
     * @param scriptText 台本文本（可空）→ 热词提升识别率
     * @param onProgress (已处理秒, 总秒)
     * @param onWindowDone 每识别完一个窗口回调一次（识别线程；linesSoFar 为累计行）
     * @param onDone (ok, errMsg, 草稿文件名, lines)，正式保存由调用方确认。
     */
    fun transcribe(
        context: Context,
        audioUri: Uri,
        treeUris: List<Uri>,
        scriptText: String?,
        onProgress: (doneSec: Int, totalSec: Int) -> Unit,
        onWindowDone: (linesSoFar: List<LrcLine>, stableCount: Int, final: Boolean) -> Unit,
        isCancelled: () -> Boolean,
        spec: AsrModelSpecs.Spec = currentSpec(context),
        onDone: (ok: Boolean, errMsg: String?, savedWhere: String?, lines: List<LrcLine>?) -> Unit
    ) {
        Thread {
            var draft: File? = null
            fun draftName() = draft?.takeIf { it.isFile }?.name
            if (isCancelled()) {
                onDone(false, "已取消", null, null)
                return@Thread
            }
            val resolved = spec.files.mapNotNull { part ->
                resolvedFile(context, spec, part.role)?.let { part.role to it }
            }.toMap()
            if (resolved.size != spec.files.size) {
                onDone(false, "识别模型未就绪", null, null)
                return@Thread
            }
            // 3.1.5：阶段标记必须**同步落盘**（见 [AsrStage]）。
            // 粉丝「点生成歌词点确定就闪退」崩在 native 层，Java 的
            // UncaughtExceptionHandler 收不到任何东西；只能靠「崩前写到哪一步」反推。
            AsrStage.mark(context, AsrStage.Steps.BEGIN, audioUri.lastPathSegment)
            try {
                // 3.0.1 耗时日志：粉丝反馈「识别/翻译慢」时手上一个数字都没有，
                // 分不清慢与卡死。t0 从这里起算；windowCount 用于「每 5 窗记一条」——
                // 30 分钟音频约 60 窗，全记会把 PlaybackLog 的 300 条环形容量刷爆。
                val t0 = System.currentTimeMillis()
                var windowCount = 0
                PlaybackLog.log("asr start uri=$audioUri script=${scriptText?.length ?: 0}chars")
                AsrStage.mark(context, AsrStage.Steps.TARGET, audioUri.lastPathSegment)
                val files = LyricStore(context, audioUri, treeUris).files
                val target = files.newVersion("draft")
                draft = target
                fun checkpoint(lines: List<LrcLine>) {
                    if (lines.none { it.text.isNotBlank() }) return
                    try {
                        files.save(target, buildLrc(lines).toByteArray())
                    } catch (e: Exception) {
                        throw java.io.IOException("无法保存识别草稿，请检查剩余空间", e)
                    }
                }
                // 流水线：解码线程边解码边把 16k 采样块推入队列，
                // 识别线程凑满一窗即识别并实时上抛（首行歌词约 4-6 秒内出现）
                //
                // 3.1：窗长从 30s 缩到 18s（重叠 1.5s → 3s）。窗越短，
                // 切点落进词中间的概率越低 —— 这是「漏几个词」的主因，见下方注释。
                val queue = java.util.concurrent.ArrayBlockingQueue<Any>(128)
                val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
                val decoder = Thread {
                    try {
                        decodeToQueue(context, audioUri, queue, onProgress) { stopped.get() || isCancelled() }
                    } catch (_: InterruptedException) {
                        // 识别提前结束时，解码可能正在等待队列腾出空间。
                    } catch (e: Throwable) {
                        if (!stopped.get()) {
                            queue.clear()
                            queue.offer(AsrError("音频解码失败：${e.message}"))
                        }
                    }
                }
                // 3.1：音频增强会话（VAD / 降噪），整段音频复用同一个实例。
                // 必须在识别前建好、识别后释放 —— 每窗重建会慢到不可用。
                val enhance = AsrEnhance.newSession(
                    context,
                    wantVad = prefs(context).getBoolean(KEY_ASR_VAD, false),
                    wantDenoise = prefs(context).getBoolean(KEY_ASR_DENOISE, false)
                )
                var failure: String? = null
                val lines = try {
                    decoder.start()
                    // 3.1.5：构造 recognizer 是 native 崩溃最高发的一步（模型半截 / 机型不兼容）
                    AsrStage.mark(context, AsrStage.Steps.RECOGNIZER, audioUri.lastPathSegment)
                    recognizeStreaming(
                        queue, spec, resolved,
                        spec.id == "ja" && prefs(context).getBoolean(KEY_JA_SHORT_WINDOWS, true),
                        scriptText?.let { writeHotwords(context, spec, it) },
                        enhance,
                        { linesSoFar, stableCount, final ->
                            windowCount++
                            if (windowCount % 5 == 0) {
                                PlaybackLog.log(
                                    "asr window #$windowCount: ${linesSoFar.size} lines " +
                                        "@${System.currentTimeMillis() - t0}ms"
                                )
                            }
                            checkpoint(linesSoFar)
                            if (!isCancelled()) onWindowDone(linesSoFar, stableCount, final)
                        },
                        isCancelled
                    ) { failure = it }
                } finally {
                    stopped.set(true)
                    decoder.interrupt()
                    enhance.close()
                }
                if (lines.isNullOrEmpty() || lines.none { it.text.isNotBlank() } || isCancelled()) {
                    AsrStage.clear(context)
                    onDone(false, if (isCancelled()) "已取消" else failure ?: "没有识别到歌词", draftName(), null)
                    return@Thread
                }
                AsrStage.mark(context, AsrStage.Steps.WRITING, audioUri.lastPathSegment)
                val where = target.name
                val ms = System.currentTimeMillis() - t0
                val audioSec = lines.lastOrNull()?.endSec ?: 0.0
                val speedX = if (ms > 0) audioSec * 1000.0 / ms else 0.0
                PlaybackLog.log(
                    "asr done: ${lines.size} lines -> $where in ${ms}ms " +
                        "(audio ${audioSec.toInt()}s, " +
                        "${String.format(java.util.Locale.US, "%.1f", speedX)}x realtime, " +
                        "$windowCount windows)"
                )
                AsrStage.clear(context)
                if (isCancelled()) onDone(false, "已取消", where, null)
                else onDone(true, null, where, lines)
            } catch (e: Throwable) {
                // ⚠️ 这里必须是 Throwable 而不是 Exception（3.1.5）。
                //
                // sherpa-onnx 加载失败时常抛的是 **Error**（`UnsatisfiedLinkError` /
                // `NoClassDefFoundError` / `ExceptionInInitializerError`），
                // `catch (Exception)` 根本接不住 —— 于是它继续往上冒，
                // 直接打死进程，用户看到的就是「闪退」且没有任何提示。
                // 粉丝「模型下好了，一点生成歌词点确定就闪退」很可能就属于这一类。
                PlaybackLog.log("asr THREW: ${e.javaClass.simpleName}: ${e.message}")
                AsrStage.clear(context)
                if (e is Error) {
                    // 这类错误几乎都说明「模型文件坏了 / 这台机器跑不了」，
                    // 文案要能直接指向解决办法，而不是抛一串英文类名给用户看。
                    onDone(
                        false,
                        "识别引擎加载失败（${e.javaClass.simpleName}）。\n" +
                            "请在设置 → 歌词 → 识别模型里删掉当前模型重新下载一次；" +
                            "若仍然闪退，请把「导出运行日志」的内容发给作者。",
                        draftName(),
                        null
                    )
                } else {
                    onDone(false, e.message ?: "识别失败", draftName(), null)
                }
            }
        }.start()
    }

    // ---------- 音频解码：任意音频 → 16kHz 单声道采样块（流水线推入队列） ----------

    /** 队列终止标记：解码结束。 */
    private class AsrEof

    /** 队列错误标记：解码失败。 */
    private class AsrError(val msg: String)

    private val asrEofMarker = AsrEof()

    /** 重采样后的 shorts 按 1 秒（16000 采样）聚块，转 float 推入队列。 */
    private class PcmChunker(
        private val chunkSamples: Int,
        private val sink: (FloatArray) -> Unit
    ) {
        private var buf = ShortArray(chunkSamples)
        private var len = 0

        fun push(s: Short) {
            buf[len++] = s
            if (len == chunkSamples) flushPartial()
        }

        private fun flushPartial() {
            val out = FloatArray(len)
            for (i in 0 until len) out[i] = buf[i] / 32768f
            sink(out)
            len = 0
        }

        fun flush() {
            if (len > 0) flushPartial()
        }
    }

    /** 解码线程：结束时必投递终止标记（EOF 或 AsrError），消费方据此收尾。 */
    private fun decodeToQueue(
        context: Context,
        uri: Uri,
        queue: java.util.concurrent.ArrayBlockingQueue<Any>,
        onProgress: (doneSec: Int, totalSec: Int) -> Unit,
        isCancelled: () -> Boolean
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var chunker = PcmChunker(16000) { chunk -> queue.put(chunk) }
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    track = i
                    fmt = f
                    break
                }
            }
            if (track < 0 || fmt == null) {
                queue.put(AsrError("文件里没有音频轨"))
                return
            }
            extractor.selectTrack(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                fmt.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val totalSec = durationUs / 1_000_000.0
            var outputRate = srcRate
            var resampler = LinearResampler(srcRate, 16000)
            val mono = ShortArray(65536)
            val info = MediaCodec.BufferInfo()
            var lastReport = -1

            fun report(us: Long) {
                if (durationUs > 0) {
                    val sec = (us / 1_000_000).toInt()
                    if (sec != lastReport) {
                        lastReport = sec
                        onProgress(sec, totalSec.toInt())
                    }
                }
            }

            if (mime == "audio/raw") {
                val bb = ByteBuffer.allocateDirect(128 * 1024)
                while (!isCancelled()) {
                    bb.clear()
                    val sz = extractor.readSampleData(bb, 0)
                    if (sz < 0) break
                    bb.position(0)
                    bb.limit(sz)
                    val encoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                    val frames = downmix(bb, channels, mono, encoding)
                    resampler.feed(mono, frames) { s -> chunker.push(s) }
                    report(extractor.sampleTime)
                    extractor.advance()
                }
            } else {
                val c = MediaCodec.createDecoderByType(mime).also { codec = it }
                c.configure(fmt, null, null, 0)
                c.start()
                // 输入结束只标记已喂完压缩包，仍需取出解码器排队的 PCM（包括输出 EOS 本身）。
                var inputEnded = false
                var idleSince = 0L
                var outputChannels = channels
                var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT
                while (true) {
                    if (isCancelled()) return
                    if (!inputEnded) {
                        val inIdx = c.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val ib = checkNotNull(c.getInputBuffer(inIdx))
                            ib.clear()
                            val size = extractor.readSampleData(ib, 0)
                            if (size < 0) {
                                c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                c.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = c.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx >= 0 -> {
                            idleSince = 0L
                            try {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    val ob = checkNotNull(c.getOutputBuffer(outIdx))
                                    ob.limit(info.offset + info.size)
                                    ob.position(info.offset)
                                    val frames = downmix(ob, outputChannels, mono, pcmEncoding)
                                    resampler.feed(mono, frames) { s -> chunker.push(s) }
                                    report(info.presentationTimeUs)
                                }
                            } finally {
                                c.releaseOutputBuffer(outIdx, false)
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val format = c.outputFormat
                            outputChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (rate != outputRate) {
                                resampler.flush { chunker.push(it) }
                                resampler = LinearResampler(rate, 16000)
                                outputRate = rate
                            }
                            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        inputEnded -> {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (idleSince == 0L) idleSince = now
                            check(now - idleSince < 10_000) { "等待音频尾帧超时" }
                        }
                    }
                }
            }
            resampler.flush { s -> chunker.push(s) }
            chunker.flush()
            PlaybackLog.log("asr decode done")
        } catch (e: Exception) {
            if (e is InterruptedException || isCancelled()) return
            PlaybackLog.log("asr decode THREW: ${e.javaClass.simpleName}: ${e.message}")
            queue.put(AsrError("音频解码失败：${e.message}"))
            return
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
        queue.put(asrEofMarker)
    }

    internal fun downmix(bb: ByteBuffer, channels: Int, mono: ShortArray, encoding: Int): Int {
        bb.order(ByteOrder.LITTLE_ENDIAN)
        val width = when (encoding) {
            android.media.AudioFormat.ENCODING_PCM_FLOAT, 22 -> 4
            android.media.AudioFormat.ENCODING_PCM_16BIT -> 2
            android.media.AudioFormat.ENCODING_PCM_8BIT -> 1
            21 -> 3 // ENCODING_PCM_24BIT_PACKED
            else -> error("不支持的 PCM 编码：$encoding")
        }
        require(channels > 0 && bb.remaining() % (width * channels) == 0)
        val frames = bb.remaining() / (width * channels)
        require(frames <= mono.size)
        for (i in 0 until frames) {
            var sum = 0
            repeat(channels) {
                sum += when (encoding) {
                    android.media.AudioFormat.ENCODING_PCM_FLOAT ->
                        (bb.float.coerceIn(-1f, 1f) * 32767f).toInt()
                    android.media.AudioFormat.ENCODING_PCM_8BIT -> ((bb.get().toInt() and 255) - 128) shl 8
                    21 -> { bb.get(); bb.short.toInt() }
                    22 -> bb.int shr 16
                    else -> bb.short.toInt()
                }
            }
            mono[i] = (sum / channels).toShort()
        }
        return frames
    }

    /** 线性插值重采样：流式、恒定内存。 */
    private class LinearResampler(private val srcRate: Int, private val outRate: Int) {
        private val step = srcRate.toDouble() / outRate
        private var nextPos = 0.0
        private var base = 0L
        private var buf = ShortArray(1 shl 15)
        private var len = 0

        fun feed(input: ShortArray, n: Int, emit: (Short) -> Unit) {
            if (n <= 0) return
            if (len + n > buf.size) {
                buf = buf.copyOf(maxOf(buf.size * 2, len + n))
            }
            System.arraycopy(input, 0, buf, len, n)
            len += n
            while (true) {
                val i0 = (floor(nextPos).toLong() - base).toInt()
                if (i0 + 1 >= len) break
                val frac = nextPos - floor(nextPos)
                val s0 = buf[i0].toInt()
                val s1 = buf[i0 + 1].toInt()
                emit((s0 + ((s1 - s0) * frac).toInt()).toShort())
                nextPos += step
            }
            val keep = ((floor(nextPos).toLong() - base).toInt()).coerceIn(0, len)
            if (keep > 0) {
                System.arraycopy(buf, keep, buf, 0, len - keep)
                len -= keep
                base += keep
            }
        }

        fun flush(emit: (Short) -> Unit) {
            while (true) {
                val i0 = (floor(nextPos).toLong() - base).toInt()
                if (i0 !in 0 until len) break
                emit(buf[i0])
                nextPos += step
            }
        }
    }

    // ---------- 识别：消费解码队列 → 分窗（实时上抛）→ 行 ----------

    private fun recognizeStreaming(
        queue: java.util.concurrent.ArrayBlockingQueue<Any>,
        spec: AsrModelSpecs.Spec,
        resolved: Map<String, File>,
        shortWindows: Boolean,
        hotwordsFile: File?,
        enhance: AsrEnhance.Session?,
        onWindowDone: (linesSoFar: List<LrcLine>, stableCount: Int, final: Boolean) -> Unit,
        isCancelled: () -> Boolean,
        err: (String) -> Unit
    ): List<LrcLine>? {
        val hop = if (shortWindows) 3 else 18
        val overlap = if (shortWindows) 1.5 else 3.0
        val stitch = AsrStitcher(overlap)
        val tokens = stitch.tokens
        var decodedWindows = 0
        var emptyWindows = 0
        var samples = 0L
        // 3.1：被 VAD 判定为「没人声」而跳过的窗口数。声明在 try 之外，
        // 因为收尾日志（try 之后）要读它 —— 放进去会作用域不足、编译失败。
        var skippedWindows = 0
        try {
            // 3.1：文件名与 modelingUnit 都跟着模型规格走，不再写死日语那套。
            // 韩语模型的主文件名与日语**完全相同**（都叫 encoder-epoch-99-avg-1.int8.onnx），
            // 靠目录隔离区分；modelingUnit 一个是 cjkchar（按字）、一个是 bpe（按子词），
            // 写死会导致韩语识别出乱码。
            // 只传入通过完整性校验的那份，避免优先选中同目录残留的截断文件。
            val encoderF = resolved.getValue("encoder")
            val decoderF = resolved.getValue("decoder")
            val joinerF = resolved.getValue("joiner")
            PlaybackLog.log(
                "asr load model=${spec.id} unit=${spec.modelingUnit} " +
                    "enc=${encoderF.name}(${encoderF.length()}) dec=${decoderF.name}(${decoderF.length()}) " +
                    "join=${joinerF.name}(${joinerF.length()}) hotwords=${hotwordsFile != null}"
            )
            val recognizer = OfflineRecognizer(
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        transducer = OfflineTransducerModelConfig(
                            encoder = encoderF.absolutePath,
                            decoder = decoderF.absolutePath,
                            joiner = joinerF.absolutePath
                        ),
                        tokens = resolved.getValue("tokens").absolutePath,
                        // 韩语（bpe 切分）必须指到 bpe.model，否则加载直接失败
                        bpeVocab = if (spec.needsBpeModel) {
                            resolved.getValue("bpe").absolutePath
                        } else {
                            ""
                        },
                        numThreads = 2,
                        modelType = "transducer",
                        modelingUnit = spec.modelingUnit
                    ),
                    decodingMethod = if (hotwordsFile != null) "modified_beam_search" else "greedy_search",
                    hotwordsFile = hotwordsFile?.absolutePath ?: "",
                    hotwordsScore = 1.5f
                )
            )
            try {
                val windows = AsrWindows(hop * 16000, (16000 * overlap).toInt())
                var lastPreview = 0L
                var dirty = false
                fun recognize(startSample: Long, raw: FloatArray) {
                    val start = startSample / 16000.0
                    if (enhance?.hasSpeech(raw) == false) {
                        skippedWindows++
                        return
                    }
                    // 降噪后的信号只用于本次解码，下一窗始终从原始 PCM 取重叠区。
                    val window = enhance?.denoise(raw)?.takeIf { it.isNotEmpty() } ?: raw
                    val stream = recognizer.createStream()
                    val seq = try {
                        // 尾段过短时只补右侧静音，输出时间不能超出原音频。
                        val input = if (window.size < 8000) window.copyOf(8000) else window
                        stream.acceptWaveform(input, sampleRate = 16000)
                        recognizer.decode(stream)
                        val result = recognizer.getResult(stream)
                        val textTokens = result.tokens
                        val times = result.timestamps
                        if (textTokens.size != times.size) {
                            PlaybackLog.log("asr: token/timestamp mismatch ${textTokens.size}/${times.size}")
                        }
                        val duration = raw.size / 16000.0
                        var previous = 0.0
                        val timed = textTokens.mapIndexed { i, text ->
                            val t = times.getOrNull(i)?.toDouble()?.takeIf { it.isFinite() } ?: previous
                            previous = t.coerceIn(previous, duration)
                            (start + previous) to text
                        }
                        if (spec.id == "zh") AsrVocabulary.decodeChinese(timed) else timed
                    } finally {
                        stream.release()
                    }
                    decodedWindows++
                    if (seq.isEmpty()) {
                        emptyWindows++
                        if (emptyWindows <= 10) PlaybackLog.log("asr empty window: start=${start}s length=${raw.size / 16000.0}s")
                        return
                    }
                    stitch.add(start, seq)
                    dirty = true
                    val now = android.os.SystemClock.elapsedRealtime()
                    // 识别速度可能远高于播放速度。限频重建累计草稿，保留最后一个未定型的句子。
                    if (lastPreview == 0L || now - lastPreview >= 700L) {
                        val lines = tokensToLines(tokens)
                        val stable = lines.takeWhile { it.endSec < start + hop - 0.12 }.size
                        onWindowDone(lines, minOf(stable, (lines.size - 1).coerceAtLeast(0)), false)
                        dirty = false
                        lastPreview = now
                    }
                }
                while (true) {
                    if (isCancelled()) {
                        if (dirty) onWindowDone(tokensToLines(tokens), 0, false)
                        err("已取消")
                        return null
                    }
                    when (val item = queue.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        null -> continue
                        is FloatArray -> {
                            samples += item.size
                            windows.push(item, ::recognize)
                        }
                        is AsrError -> {
                            if (dirty) onWindowDone(tokensToLines(tokens), 0, false)
                            err(item.msg)
                            return null
                        }
                        else -> {
                            windows.finish(::recognize)
                            break
                        }
                    }
                }
                PlaybackLog.log("asr windows: hop=$hop overlap=$overlap audio=${samples/16000.0}s " +
                    "decoded=$decodedWindows empty=$emptyWindows vadSkip=$skippedWindows seams=${stitch.matchedSeams}")
            } finally {
                recognizer.release()
            }
        } catch (e: Exception) {
            PlaybackLog.log("asr recognize THREW: ${e.javaClass.simpleName}: ${e.message}")
            err("识别失败：${e.message}")
            return null
        }
        if (tokens.isEmpty()) {
            err("没有识别到任何语音内容（纯音乐或模型不匹配？）")
            return null
        }
        PlaybackLog.log(
            "asr recognize done: ${tokens.size} tokens, $skippedWindows windows skipped by VAD"
        )
        val finalLines = tokensToLines(tokens)
        if (finalLines.isNotEmpty()) onWindowDone(finalLines, finalLines.size, true)
        return finalLines
    }

    private val sentenceEnds = "。！？!?.,、，…"

    /**
     * 停顿超过这么久才另起一行（3.0.2）。
     * 原来 0.6 秒太敏感 —— 音声 / ASMR 语速慢、字间停顿多，结果每个词都被切成一行，
     * 粉丝截图里就是「興味あ / る / んだ / うん / まああ …」这种碎片。
     */
    private const val LINE_BREAK_GAP = 1.2

    /** 一行短于这个字数时，尽量并到相邻行（除非前一行以句末标点结尾）。 */
    private const val MIN_LINE_CHARS = 6

    /** 合并短行时允许的最大间隔（秒）。 */
    private const val MERGE_GAP = 2.5

    private fun tokensToLines(tokens: List<Pair<Double, String>>): List<LrcLine> {
        val lines = mutableListOf<LrcLine>()
        var cur = StringBuilder()
        var start = -1.0
        var last = -1.0

        fun flush() {
            val s = start
            val e = last
            val txt = cur.toString()
            cur.setLength(0)
            start = -1.0
            last = -1.0
            if (s < 0 || txt.isBlank()) return
            if (txt.all { sentenceEnds.contains(it) }) return
            lines.add(LrcLine(s, e, txt))
        }

        for ((t, tok) in tokens) {
            if (tok.isBlank()) continue
            if (last >= 0 && t - last > LINE_BREAK_GAP) flush()
            if (start < 0) start = t
            cur.append(tok)
            last = t
            if (tok.any { sentenceEnds.contains(it) }) {
                flush()
            } else if (cur.length >= 16) {
                flush()
            }
        }
        flush()

        // 二次合并（3.0.2）：只按停顿切行仍会留下零碎短句，这里把不足 MIN_LINE_CHARS 的行
        // 并进前一行；遇到「前一行以句末标点结尾」不合并 —— 那才是真正的句子边界。
        if (lines.size < 2) return lines
        val merged = ArrayList<LrcLine>(lines.size)
        for (l in lines) {
            val prev = merged.lastOrNull()
            val prevEndsSentence = prev != null && prev.text.isNotEmpty() &&
                sentenceEnds.contains(prev.text.last())
            if (prev != null && prev.text.length < MIN_LINE_CHARS && !prevEndsSentence &&
                l.startSec - prev.endSec <= MERGE_GAP
            ) {
                merged[merged.size - 1] = LrcLine(prev.startSec, l.endSec, prev.text + l.text)
            } else {
                merged.add(l)
            }
        }
        // 最后一行仍然过短 → 并进前一行（同样要求前一行不是句子边界）
        if (merged.size >= 2) {
            val tail = merged.last()
            val prev = merged[merged.size - 2]
            val prevEndsSentence = prev.text.isNotEmpty() &&
                sentenceEnds.contains(prev.text.last())
            if (tail.text.length < MIN_LINE_CHARS && !prevEndsSentence &&
                tail.startSec - prev.endSec <= MERGE_GAP
            ) {
                merged[merged.size - 2] =
                    LrcLine(prev.startSec, tail.endSec, prev.text + tail.text)
                merged.removeAt(merged.size - 1)
            }
        }
        return merged
    }

    // ---------- LRC 序列化 ----------

    private fun buildLrc(lines: List<LrcLine>): String {
        val sb = StringBuilder()
        for (l in lines) {
            sb.append(fmtLrcTime(l.startSec)).append(l.text).append('\n')
        }
        return sb.toString()
    }

    private fun fmtLrcTime(t: Double): String {
        val totalSec = floor(t).toInt().coerceAtLeast(0)
        val mm = totalSec / 60
        val ss = totalSec % 60
        val cs = ((t - totalSec) * 100).toInt().coerceIn(0, 99)
        return String.format(Locale.US, "[%02d:%02d.%02d]", mm, ss, cs)
    }

    /** 兼容旧调用：保存整份歌词到音频同目录 / 应用私有目录。 */
    fun saveLrcNextToAudio(
        context: Context,
        audioUri: Uri,
        treeUris: List<Uri>,
        content: String,
        nameSuffix: String = ""
    ): String? {
        if (content.isBlank()) return null
        return try {
            val store = LyricStore(context, audioUri, treeUris)
            store.migrateIfNeeded()
            val bytes = content.toByteArray()
            if (nameSuffix.isEmpty() && store.plan(null).conflict == null) store.publish(bytes).description
            else store.copy(bytes, nameSuffix)
        } catch (e: Exception) {
            PlaybackLog.log("lrc export failed: ${e.message}")
            null
        }
    }

    /** 仅补写 URI 对应的正式稿。草稿、备份、同名歧义及已有外置歌词均跳过。 */
    fun flushInternalLrc(context: Context, songs: List<Song>, treeUris: List<Uri>): Int {
        if (!File(context.filesDir, "asr_lrc").isDirectory) return 0
        return songs.distinctBy { it.uri }.count { song ->
            try {
                val store = LyricStore(context, song.uri, treeUris, song)
                store.migrateIfNeeded(songs)
                store.flush()
            } catch (e: Exception) {
                PlaybackLog.log("asr lrc flush failed: ${e.message}")
                false
            }
        }
    }
}

/** 一行歌词（秒）。 */
data class LrcLine(val startSec: Double, val endSec: Double, val text: String)
