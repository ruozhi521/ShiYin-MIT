package com.example.subtitleplayer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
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
 * - **实时识别**：每识别完一个 30s 窗口，立即把已识别行写进 lrc 文件
 *   （边识别边落盘，取消也保留已完成部分），并通过 onWindowDone 回调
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
     * 现在一窗 18 秒，丢起来非常刺眼，正好对应粉丝说的「甚至漏个小 30 秒去」。
     * 反过来，关掉 VAD 的代价只是「纯音乐段会被送进去识别」，最多多出几行无意义的词，
     * 用户看得见、也能重识别一次。
     *
     * 而且这个阈值（Silero 常见默认 0.5）没针对**歌声**调过 —— 唱歌的音高、
     * 气息、混音处理都和说话差很多，误杀轻声句完全可能。所以在拿到真机音频
     * 验证之前，不该让它默认生效。
     */
    const val KEY_ASR_VAD = "asr_vad"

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

    private const val TOKENS_FILE = "tokens.txt"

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
            if (!AsrModelRules.isUsable(name, len, sizes[name])) {
                // 只给「看着像模型但长度不对」的情况记日志，免得天天刷 0 字节的噪音
                if (len > 1024) {
                    PlaybackLog.log(
                        "asr model rejected $name: ${len}B (expected ${sizes[name] ?: "unknown"})"
                    )
                }
                continue
            }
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

    /** 当前选中的模型是否就绪。 */
    fun isModelReady(context: Context): Boolean = isModelReady(context, currentSpec(context))

    fun isModelReady(context: Context, spec: AsrModelSpecs.Spec): Boolean {
        // bpe 模型缺 bpe.model 时加载会失败，所以要求清单里每一项都在
        return spec.files.all { resolvedFile(context, spec, it.role) != null }
    }

    private fun isSaneContent(bytes: ByteArray, n: Int, name: String): Boolean {
        // onnx 是二进制（protobuf），tokens.txt 是文本：只要不是 '<' 开头的 HTML 即可
        if (n > 0 && bytes[0] == '<'.code.toByte()) return false
        if (name == TOKENS_FILE && n < 1024) return false
        return true
    }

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
            val dir = dirFor(context, spec).apply { mkdirs() }
            for ((idx, mf) in spec.files.withIndex()) {
                val existing = resolvedFile(context, spec, mf.role)
                if (existing != null) {
                    onProgress(idx, 100)
                    continue
                }
                var downloaded: File? = null
                var lastErr: String? = null
                // 整体重试 4 轮（镜像小文件请求时好时坏，实测需要多试）；
                // 退避递增 3/6/9 秒，防忙时连续撞墙
                attempt@ for (attempt in 0 until 4) {
                    if (attempt > 0) {
                        PlaybackLog.log("asr model retry #${attempt + 1} for ${mf.role}")
                        Thread.sleep(3000L * attempt)
                    }
                    for (base in spec.sources) {
                        for (name in mf.candidates) {
                            if (isCancelledHook()) break@attempt
                            try {
                                val (conn, total) = openDownload(base + name)
                                val tmp = File(dir, "$name.tmp")
                                var acc = 0L
                                var sane = true
                                try {
                                    conn.inputStream.use { input ->
                                        tmp.outputStream().use { out ->
                                            val buf = ByteArray(64 * 1024)
                                            var first = true
                                            while (true) {
                                                // 收满长度立即结束：hf-mirror 等代理不会主动断流，
                                                // 等 EOF 会卡到读超时（2.0 实测）
                                                if (total > 0 && acc >= total) break
                                                val n = input.read(buf)
                                                if (n < 0) break
                                                if (first && n > 0 && buf[0] == '<'.code.toByte()) {
                                                    sane = false
                                                    break
                                                }
                                                first = false
                                                out.write(buf, 0, n)
                                                acc += n
                                                if (total > 0) {
                                                    onProgress(idx, ((acc * 100) / total).toInt().coerceIn(0, 100))
                                                }
                                            }
                                        }
                                    }
                                } catch (e: java.net.SocketTimeoutException) {
                                    // 【2.1】tokens.txt 这类非 LFS 小文件走 /api/resolve-cache
                                    // （Cloudflare，Transfer-Encoding: chunked）：既没有
                                    // Content-Length 也不主动断流。2.0 只能等 EOF → 挂到读超时 →
                                    // 抛异常删掉已下数据重试 → 永远卡在 tokens.txt。
                                    // 超时说明服务器不再发数据，按「读完」处理；长度不对下面会拦。
                                    PlaybackLog.log("asr model read timeout as EOF name=$name acc=$acc total=$total")
                                }
                                conn.disconnect()
                                if (!sane || acc < 1024) {
                                    tmp.delete()
                                    lastErr = "$name 内容异常（可能 404 页面）"
                                    continue
                                }
                                if (total > 0 && acc < total) {
                                    // 长度不足：超时兜底绝不能把截断的文件当成功
                                    tmp.delete()
                                    lastErr = "$name 长度不足 $acc/$total"
                                    continue
                                }
                                val target = File(dir, name)
                                if (!tmp.renameTo(target)) {
                                    tmp.copyTo(target, overwrite = true)
                                    tmp.delete()
                                }
                                // 3.0.1：把服务器声明的长度记进账本，之后按它核对完整性
                                recordSize(context, spec, name, total)
                                downloaded = target
                                onProgress(idx, 100)
                                PlaybackLog.log("asr model OK ${mf.role} <- $base$name (${acc}B)")
                                break@attempt
                            } catch (e: Exception) {
                                lastErr = "$name ${e.javaClass.simpleName}: ${e.message}"
                                File(dir, "$name.tmp").delete()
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
    private fun openDownload(url: String): Pair<HttpURLConnection, Long> {
        var urlStr = url
        var total = -1L
        var hops = 0
        while (true) {
            val c = URL(urlStr).openConnection() as HttpURLConnection
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "ShiYin/2.1")
            // 明确要未压缩：gzip 会让 Content-Length 与实际读到的字节数对不上
            c.setRequestProperty("Accept-Encoding", "identity")
            // 带 Range：这样响应里会回 Content-Range，里面就带总长度
            c.setRequestProperty("Range", "bytes=0-")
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

    private fun isCancelledHook(): Boolean = cancelFlagForTest

    /** 手动导入模型文件（SAF 多选）：文件名匹配任一候选即拷入模型目录。返回成功数。 */
    fun importModelFiles(context: Context, uris: List<Uri>): Int {
        val spec = currentSpec(context)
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
                if (AsrModelRules.isUsable(name, len, loadSizes(context, spec)[name])) {
                    val target = File(dir, name)
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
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
        return imported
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

    private fun symbolTable(context: Context): Set<String>? {
        val f = resolvedFile(context, currentSpec(context), "tokens") ?: return null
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
     * 台本文本 → sherpa hotwords 文件（每行「词组 1.5」，去重、限长限量）。
     * modified_beam_search 下热词显著提升专有名词识别率。
     *
     * **必须按模型符号表逐字过滤**：日语模型 tokens.txt 只有 ASCII + 假名 + 日文汉字，
     * 台本里的简体中文（说/语/们…）、特殊符号都不在表内；sherpa-onnx 在
     * modified_beam_search 把热词转 token id 时找不到 symbol，会在 native 层直接
     * exit/abort 杀掉进程——Java 侧 try/catch 拦不住，用户看到的就是「一用台本就闪退」。
     * 所以只保留「每个字符都在符号表里」的词；过滤后为空就返回 null
     * （调用方回退 greedy_search，不启用热词），功能降级但不崩。
     */
    private fun writeHotwords(context: Context, scriptText: String): File? {
        return try {
            val sym = symbolTable(context) ?: run {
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
            val f = File(modelDir(context), HOTWORDS_FILE)
            f.writeText(phrases.joinToString("\n") { "$it 1.5" })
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
     * @param onDone (ok, errMsg, savedWhere, lines)
     */
    fun transcribe(
        context: Context,
        audioUri: Uri,
        treeUris: List<Uri>,
        scriptText: String?,
        onProgress: (doneSec: Int, totalSec: Int) -> Unit,
        onWindowDone: (linesSoFar: List<LrcLine>) -> Unit,
        isCancelled: () -> Boolean,
        onDone: (ok: Boolean, errMsg: String?, savedWhere: String?, lines: List<LrcLine>?) -> Unit
    ) {
        Thread {
            if (!isModelReady(context)) {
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
                // lrc 目标在识别开始前建好：每窗写入，边识别边落盘（取消也保留已识别部分）。
                // SAF 写失败时自动切换应用内兜底，绝不静默丢歌词
                AsrStage.mark(context, AsrStage.Steps.TARGET, audioUri.lastPathSegment)
                var target = createLrcTarget(context, audioUri, treeUris)
                if (!writeLrc(context, target, "")) {
                    PlaybackLog.log("asr SAF target unusable -> fallback internal")
                    target = internalLrcTarget(context, audioUri)
                    writeLrc(context, target, "")
                }
                // 流水线：解码线程边解码边把 16k 采样块推入队列，
                // 识别线程凑满一窗即识别并实时上抛（首行歌词约 4-6 秒内出现）
                //
                // 3.1：窗长从 30s 缩到 18s（重叠 1.5s → 3s）。窗越短，
                // 切点落进词中间的概率越低 —— 这是「漏几个词」的主因，见下方注释。
                val queue = java.util.concurrent.ArrayBlockingQueue<Any>(128)
                val decoder = Thread {
                    decodeToQueue(context, audioUri, queue, onProgress, isCancelled)
                }
                decoder.start()
                // 3.1：音频增强会话（VAD / 降噪），整段音频复用同一个实例。
                // 必须在识别前建好、识别后释放 —— 每窗重建会慢到不可用。
                val enhance = AsrEnhance.newSession(
                    context,
                    wantVad = prefs(context).getBoolean(KEY_ASR_VAD, false),
                    wantDenoise = prefs(context).getBoolean(KEY_ASR_DENOISE, false)
                )
                val lines = try {
                    // 3.1.5：构造 recognizer 是 native 崩溃最高发的一步（模型半截 / 机型不兼容）
                    AsrStage.mark(context, AsrStage.Steps.RECOGNIZER, audioUri.lastPathSegment)
                    recognizeStreaming(
                        queue, currentSpec(context), modelDir(context),
                        scriptText?.let { writeHotwords(context, it) },
                        enhance,
                        { linesSoFar ->
                            windowCount++
                            if (windowCount % 5 == 0) {
                                PlaybackLog.log(
                                    "asr window #$windowCount: ${linesSoFar.size} lines " +
                                        "@${System.currentTimeMillis() - t0}ms"
                                )
                            }
                            // 实时：每窗完成即写盘 + 上抛（UI 预览 / 逐窗翻译联动）
                            if (!writeLrc(context, target, buildLrc(linesSoFar))) {
                                // 写失败（如 SAF 中途失效）：切应用内兜底
                                PlaybackLog.log("asr writeLrc fail -> fallback internal")
                                target = internalLrcTarget(context, audioUri)
                                writeLrc(context, target, buildLrc(linesSoFar))
                            }
                            onWindowDone(linesSoFar)
                        },
                        isCancelled
                    ) { errMsg ->
                        // 识别器内部报错退出（解码失败等）：也算正常收尾，清掉阶段标记
                        AsrStage.clear(context)
                        onDone(false, errMsg, null, null)
                    }
                } finally {
                    // 增强会话持有 native 资源，必须释放（整段音频只建这一次）。
                    // 放在 finally 里，取消 / 异常退出也不会漏。
                    enhance.close()
                }
                if (lines == null) {
                    PlaybackLog.log("asr aborted after ${System.currentTimeMillis() - t0}ms")
                    AsrStage.clear(context)
                    return@Thread
                }
                // 收尾：最终内容确认写入（失败切兜底重写）
                AsrStage.mark(context, AsrStage.Steps.WRITING, audioUri.lastPathSegment)
                if (!writeLrc(context, target, buildLrc(lines))) {
                    target = internalLrcTarget(context, audioUri)
                    writeLrc(context, target, buildLrc(lines))
                }
                val where = describeTarget(context, audioUri, target)
                val ms = System.currentTimeMillis() - t0
                val audioSec = lines.lastOrNull()?.endSec ?: 0.0
                val speedX = if (ms > 0) audioSec * 1000.0 / ms else 0.0
                PlaybackLog.log(
                    "asr done: ${lines.size} lines -> $where in ${ms}ms " +
                        "(audio ${audioSec.toInt()}s, " +
                        "${String.format(java.util.Locale.US, "%.1f", speedX)}x realtime, " +
                        "$windowCount windows)"
                )
                onDone(true, null, where, lines)
                AsrStage.clear(context)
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
                        null,
                        null
                    )
                } else {
                    onDone(false, "${e.javaClass.simpleName}: ${e.message}", null, null)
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
            val resampler = LinearResampler(srcRate, 16000)
            val mono = ShortArray(65536)
            val info = MediaCodec.BufferInfo()
            var eos = false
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
                while (!eos) {
                    if (isCancelled()) return
                    bb.clear()
                    val sz = extractor.readSampleData(bb, 0)
                    if (sz < 0) break
                    val frames = downmix(bb, sz, channels, mono)
                    resampler.feed(mono, frames) { s -> chunker.push(s) }
                    report(extractor.sampleTime)
                    extractor.advance()
                }
            } else {
                val c = MediaCodec.createDecoderByType(mime).also { codec = it }
                c.configure(fmt, null, null, 0)
                c.start()
                while (!eos) {
                    if (isCancelled()) return
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val ib = c.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(ib, 0)
                        if (sz < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eos = true
                        } else {
                            c.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                    var outIdx = c.dequeueOutputBuffer(info, 10_000)
                    while (outIdx >= 0 && !eos) {
                        val ob = c.getOutputBuffer(outIdx)!!
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val frames = downmix(ob, channels, mono)
                            resampler.feed(mono, frames) { s -> chunker.push(s) }
                        }
                        val eosFlag = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        c.releaseOutputBuffer(outIdx, false)
                        report(info.presentationTimeUs)
                        if (eosFlag) {
                            // EOS 缓冲已释放：立即退出内层循环，否则旧索引会被再次
                            // 处理（"index 0 is not owned by client"，2.0 实测必崩）
                            eos = true
                            break
                        }
                        outIdx = c.dequeueOutputBuffer(info, 0)
                    }
                }
            }
            resampler.flush { s -> chunker.push(s) }
            chunker.flush()
            PlaybackLog.log("asr decode done")
        } catch (e: Exception) {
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

    /** 16bit PCM（ByteBuffer 已定位）→ 单声道 shorts（多声道取平均）。 */
    private fun downmix(bb: ByteBuffer, channels: Int, mono: ShortArray): Int {
        val sb = bb.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val total = sb.remaining()
        val frames = total / channels
        for (f in 0 until frames) {
            var acc = 0
            for (c in 0 until channels) acc += sb.get(f * channels + c).toInt()
            mono[f] = (acc / channels).toShort()
        }
        return frames
    }

    private fun downmix(bb: ByteBuffer, size: Int, channels: Int, mono: ShortArray): Int {
        bb.position(0)
        bb.limit(size)
        return downmix(bb, channels, mono)
    }

    /** 线性插值重采样：流式、恒定内存。 */
    private class LinearResampler(private val srcRate: Int, private val outRate: Int) {
        private val step = srcRate.toDouble() / outRate
        private var nextPos = 0.0
        private var base = 0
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
                val i0 = floor(nextPos).toInt() - base
                if (i0 + 1 >= len) break
                val frac = nextPos - floor(nextPos)
                val s0 = buf[i0].toInt()
                val s1 = buf[i0 + 1].toInt()
                emit((s0 + ((s1 - s0) * frac).toInt()).toShort())
                nextPos += step
            }
            val keep = (floor(nextPos).toInt() - base).coerceIn(0, len)
            if (keep > 0) {
                System.arraycopy(buf, keep, buf, 0, len - keep)
                len -= keep
                base += keep
            }
        }

        fun flush(emit: (Short) -> Unit) {
            while (true) {
                val i0 = floor(nextPos).toInt() - base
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
        modelDir: File,
        hotwordsFile: File?,
        enhance: AsrEnhance.Session?,
        onWindowDone: (linesSoFar: List<LrcLine>) -> Unit,
        isCancelled: () -> Boolean,
        err: (String) -> Unit
    ): List<LrcLine>? {
        val tokens = mutableListOf<Pair<Double, String>>()
        // 3.1：被 VAD 判定为「没人声」而跳过的窗口数。声明在 try 之外，
        // 因为收尾日志（try 之后）要读它 —— 放进去会作用域不足、编译失败。
        var skippedWindows = 0
        try {
            // 3.1：文件名与 modelingUnit 都跟着模型规格走，不再写死日语那套。
            // 韩语模型的主文件名与日语**完全相同**（都叫 encoder-epoch-99-avg-1.int8.onnx），
            // 靠目录隔离区分；modelingUnit 一个是 cjkchar（按字）、一个是 bpe（按子词），
            // 写死会导致韩语识别出乱码。
            fun firstExisting(role: String, fallback: String): File {
                val mf = spec.files.firstOrNull { it.role == role }
                val hit = mf?.candidates?.map { File(modelDir, it) }?.firstOrNull { it.exists() }
                return hit ?: File(modelDir, fallback)
            }
            val encoderF = firstExisting("encoder", "encoder-epoch-99-avg-1.int8.onnx")
            val decoderF = firstExisting("decoder", "decoder-epoch-99-avg-1.onnx")
            val joinerF = firstExisting("joiner", "joiner-epoch-99-avg-1.onnx")
            PlaybackLog.log(
                "asr load model=${spec.id} unit=${spec.modelingUnit} " +
                    "enc=${encoderF.name} dec=${decoderF.name} join=${joinerF.name}"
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
                        tokens = File(modelDir, TOKENS_FILE).absolutePath,
                        // 韩语（bpe 切分）必须指到 bpe.model，否则加载直接失败
                        bpeVocab = if (spec.needsBpeModel) {
                            File(modelDir, "bpe.model").absolutePath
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
                // 3.1：窗长与重叠（B站粉丝反馈「识别歌词时会漏几个词，甚至会漏个小 30 秒去」）
                //
                // 旧参数 windowSec=30 / overlapSec=1.5 的问题是：
                // **切点固定每 30 秒一刀，不管切在句中哪一处**。1.5 秒的重叠
                // 只够接住「刚好跨切点的半个词」，对语速慢或长音（音声/ASRMR）
                // 根本不够 —— 一个词被切断后，前半在上一窗被 emittedUntil 收走，
                // 后半在下一窗却因时间戳早于边界而被丢掉，就是「漏几个词」。
                //
                // 改成 18 秒 + 3 秒重叠：
                // - 窗越短，切点落进词中间的概率越低；
                // - 3 秒足以覆盖一个完整的日语音节群/长音尾巴；
                // - 总处理量只增加约 11%（21/18 vs 31.5/30），换来拼词明显更稳。
                val windowSec = 18.0
                val overlapSec = 3.0
                val windowSamples = (16000 * (windowSec + overlapSec)).toInt()
                val pending = ArrayDeque<FloatArray>()
                var pendingSamples = 0
                var eof = false
                var emittedUntil = -1.0
                var windowStart = 0.0

                fun takeWindow(target: FloatArray): Int {
                    var filled = 0
                    while (filled < target.size && pending.isNotEmpty()) {
                        val head = pending.first()
                        val take = minOf(target.size - filled, head.size)
                        System.arraycopy(head, 0, target, filled, take)
                        filled += take
                        if (take >= head.size) {
                            pending.removeFirst()
                        } else {
                            pending[0] = head.copyOfRange(take, head.size)
                        }
                        pendingSamples -= take
                    }
                    return filled
                }

                while (true) {
                    if (isCancelled()) {
                        err("已取消")
                        return null
                    }
                    // 凑窗：不满窗且未结束时持续拉队列（250ms 轮询以便响应取消）
                    if (pendingSamples < windowSamples && !eof) {
                        val item = try {
                            queue.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            null
                        }
                        when (item) {
                            null -> {}
                            is FloatArray -> {
                                pending.add(item)
                                pendingSamples += item.size
                            }
                            is AsrError -> {
                                err(item.msg)
                                return null
                            }
                            else -> eof = true
                        }
                        if (pendingSamples < windowSamples && !eof) continue
                    }
                    if (pendingSamples <= 0) {
                        if (eof) break
                        continue
                    }
                    // 识别一个窗
                    var window = FloatArray(minOf(windowSamples, pendingSamples))
                    takeWindow(window)
                    // 3.1：先问 VAD「这段到底有没有人声」。没有就整窗跳过 ——
                    // 纯音乐 / 间奏 / 前奏本来是识别不出内容的，送进去只会让模型硬猜，
                    // 粉丝反馈的「冒出莫名其妙的一行」多半就是这么来的。
                    // hasSpeech 返回 null（没开 VAD / 没模型 / 出错）时一律按「有语音」继续，
                    // 增强是可选优化，绝不能因为它让整段识别失败。
                    val speech = enhance?.hasSpeech(window)
                    if (speech == false) {
                        skippedWindows++
                        windowStart += windowSec
                        val rewindSkip = (16000 * overlapSec).toInt()
                        if (window.size > rewindSkip) {
                            pending.addFirst(
                                window.copyOfRange(window.size - rewindSkip, window.size)
                            )
                            pendingSamples += rewindSkip
                        }
                        continue
                    }
                    // 降噪（可关；对已混好的音乐可能削掉人声细节，所以默认关）
                    enhance?.denoise(window)?.let { window = it }
                    val stream = recognizer.createStream()
                    stream.acceptWaveform(window, sampleRate = 16000)
                    recognizer.decode(stream)
                    val r = recognizer.getResult(stream)
                    for (i in r.tokens.indices) {
                        val t = windowStart + r.timestamps[i]
                        if (t >= emittedUntil) {
                            tokens.add(t to r.tokens[i])
                            emittedUntil = t + 0.05
                        }
                    }
                    stream.release()
                    windowStart += windowSec
                    // 实时：本窗结果立即切行上抛（UI 预览 / 逐窗翻译联动）
                    if (r.tokens.isNotEmpty()) {
                        onWindowDone(tokensToLines(tokens))
                    }
                    // 回退重叠区，下一窗从这里开始（重叠 token 由 emittedUntil 去重）
                    val rewind = (16000 * overlapSec).toInt()
                    if (window.size > rewind) {
                        pending.addFirst(window.copyOfRange(window.size - rewind, window.size))
                        pendingSamples += rewind
                    }
                }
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
        return tokensToLines(tokens)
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

    // ---------- LRC 增量落盘 ----------

    private data class LrcTarget(val safUri: Uri?, val file: File?, val desc: String)

    private fun internalLrcTarget(
        context: Context,
        audioUri: Uri,
        nameSuffix: String = ""
    ): LrcTarget {
        val stem = (audioUri.lastPathSegment ?: "lyrics")
            .substringAfterLast('/').substringBeforeLast('.')
        val dir = File(context.filesDir, "asr_lrc").apply { mkdirs() }
        return LrcTarget(
            null,
            File(dir, "$stem$nameSuffix.lrc"),
            "应用内 asr_lrc/$stem$nameSuffix.lrc"
        )
    }

    /**
     * 在 parentDocId 目录下按显示名精确查找已有文件，返回其 uri（2.14）。
     *
     * 为什么必须先查：SAF 的 `createDocument` **同名不覆盖**，而是自动加序号再建一个
     * （`lrc.lrc` → `lrc(1).lrc` → `lrc(2).lrc` …）。于是每点一次「生成歌词」就多一份残留，
     * 而且这些残留会被「台本检测」当成本子读回去，歌词匹配也会因「同目录多份同名」而
     * 拒配（粉丝反馈：多个重复名时读不到歌词）。先查后写，存在就复用，从根上不再产生带序号的垃圾。
     */
    private fun findChildByName(
        context: Context,
        tree: Uri,
        parentDocId: String,
        name: String
    ): Uri? {
        return try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val dn = c.getString(1)
                    if (dn != null && dn.equals(name, ignoreCase = true)) {
                        return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                    }
                }
                null
            }
        } catch (e: Exception) {
            PlaybackLog.log("asr findChild $name THREW: ${e.message}")
            null
        }
    }

    /** 识别开始前创建 lrc 目标：SAF 同目录优先（自动入歌词库），兜底应用私有目录。 */
    /**
     * 决定歌词写到哪（3.0.8 起支持自定义文件名后缀）。
     *
     * @param nameSuffix 文件名后缀，默认空 → `歌名.lrc`；导出译文时传 `".双语"` → `歌名.双语.lrc`。
     *   复用同一套 SAF 目录查找/复用逻辑，避免两处实现走样（粉丝反馈的 `lrc(1)/(2)` 重复建文件
     *   问题就是「另写一套」导致的）。
     */
    private fun createLrcTarget(
        context: Context,
        audioUri: Uri,
        treeUris: List<Uri>,
        nameSuffix: String = ""
    ): LrcTarget {
        val docId = try {
            DocumentsContract.getDocumentId(audioUri)
        } catch (e: Exception) {
            PlaybackLog.log("asr lrc target: getDocumentId failed ${e.message}")
            null
        }
        val stem = (docId ?: audioUri.lastPathSegment ?: "lyrics")
            .substringAfterLast('/').substringBeforeLast('.')
        if (docId != null) {
            for (tree in treeUris) {
                try {
                    val treeDocId = DocumentsContract.getTreeDocumentId(tree)
                    if (docId != treeDocId && !docId.startsWith("$treeDocId/")) continue
                    val parentDocId = if (docId.contains('/')) {
                        docId.substringBeforeLast('/')
                    } else treeDocId
                    val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, parentDocId)
                    val lrcName = "$stem$nameSuffix.lrc"
                    // 2.14：先查同名是否已存在——存在就复用（覆写），绝不新建带序号的副本。
                    // 这是「重复点生成歌词产生 lrc(1)/(2)/(3)」的直接修复点。
                    val existing = findChildByName(context, tree, parentDocId, lrcName)
                    if (existing != null) {
                        val ok = try {
                            context.contentResolver.openOutputStream(existing)?.use {
                                it.write(" ".toByteArray())
                            } != null
                        } catch (e: Exception) {
                            false
                        }
                        if (ok) {
                            PlaybackLog.log("asr lrc target reuse existing $lrcName")
                            return LrcTarget(existing, null, "音频同目录 $lrcName")
                        }
                        PlaybackLog.log("asr lrc target: existing $lrcName not writable")
                    }
                    val lrcUri = DocumentsContract.createDocument(
                        context.contentResolver, parentUri, "text/plain", lrcName
                    )
                    if (lrcUri != null) {
                        // 创建后立刻试写一次：确认可写，不可写走兜底
                        context.contentResolver.openOutputStream(lrcUri)?.use {
                            it.write(" ".toByteArray())
                        }
                        PlaybackLog.log("asr lrc target OK (SAF) $lrcName")
                        return LrcTarget(lrcUri, null, "音频同目录 $lrcName")
                    }
                    PlaybackLog.log("asr lrc target: createDocument null")
                } catch (e: Exception) {
                    PlaybackLog.log("asr lrc target THREW: ${e.message}")
                }
            }
        } else {
            PlaybackLog.log("asr lrc target: non-document uri -> internal")
        }
        val fb = internalLrcTarget(context, audioUri, nameSuffix)
        PlaybackLog.log("asr lrc target fallback -> ${fb.desc}")
        return fb
    }

    private fun writeLrc(context: Context, target: LrcTarget, content: String): Boolean {
        return try {
            if (target.safUri != null) {
                context.contentResolver.openOutputStream(target.safUri)?.use {
                    it.write(content.toByteArray(Charsets.UTF_8))
                } != null
            } else {
                target.file?.writeText(content)
                true
            }
        } catch (e: Exception) {
            PlaybackLog.log("asr writeLrc THREW: ${e.message}")
            false
        }
    }

    private fun describeTarget(context: Context, audioUri: Uri, target: LrcTarget): String = target.desc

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
        val target = createLrcTarget(context, audioUri, treeUris, nameSuffix)
        return if (writeLrc(context, target, content)) target.desc else null
    }

    /**
     * 把应用内兜底的识别歌词（filesDir/asr_lrc 目录里的 .lrc）补写到音频同目录。
     *
     * 2.0 及更早：选文件夹时只申请了读权限，识别出的 .lrc 只能存应用内（所有机型都一样）。
     * 2.1 修好了选文件夹的写权限申请；用户重选一次文件夹后，这些已识别好的歌词会自动
     * 补写回音乐文件夹（不必重新识别），成功后删掉应用内副本。
     * @return 成功补写的文件数
     */
    fun flushInternalLrc(context: Context, songs: List<Song>, treeUris: List<Uri>): Int {
        val files = File(context.filesDir, "asr_lrc")
            .listFiles { f -> f.isFile && f.name.endsWith(".lrc", ignoreCase = true) }
            ?: return 0
        if (files.isEmpty()) return 0
        var ok = 0
        for (f in files) {
            val stem = f.name.substringBeforeLast('.')
            val song = songs.firstOrNull { it.fileStem.equals(stem, ignoreCase = true) }
                ?: continue
            try {
                val target = createLrcTarget(context, song.uri, treeUris)
                if (target.safUri == null) continue   // 还是没有写权限：留到下次
                if (writeLrc(context, target, f.readText())) {
                    f.delete()
                    ok++
                    PlaybackLog.log("asr lrc flushed -> ${target.desc}")
                }
            } catch (e: Exception) {
                PlaybackLog.log("asr lrc flush THREW: ${e.message}")
            }
        }
        if (ok > 0) PlaybackLog.log("asr lrc flush done: $ok file(s)")
        return ok
    }
}

/** 一行歌词（秒）。 */
data class LrcLine(val startSec: Double, val endSec: Double, val text: String)
