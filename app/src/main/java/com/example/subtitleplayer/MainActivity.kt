package com.example.subtitleplayer

import android.Manifest
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.os.IBinder
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

class MainActivity : AppCompatActivity() {

    // Page 定义已提到顶层（Page.kt，2.13）：便于 MiniPlayerRules 与单测引用

    // ---- 页面视图 ----
    private lateinit var viewDiscover: View
    private lateinit var viewLibrary: View
    private lateinit var viewPlaylist: View
    private lateinit var viewSearch: View
    private lateinit var viewPlayer: View
    private lateinit var viewLyrics: View

    // ---- 底部导航 ----
    private var currentModule = MODULE_LIBRARY
    private val navTabs = LinkedHashMap<String, android.widget.TextView>()
    private var hasSong = false

    // 从迷你条进入时，正在浏览的页面可能与队列来源不同。
    private var playerReturnPage: Page? = null
    private var queueSourcePage: Page? = null
    private lateinit var pageSlide: PlayerPageSlide

    // ---- 迷你播放条 ----
    private lateinit var miniPlayer: View
    private lateinit var txtMiniTitle: TextView
    private lateinit var btnMiniPlay: Button
    private lateinit var miniSeekBar: SeekBar

    // ---- 批量删除（2.15，粉丝建议）----
    private lateinit var batchBar: View
    private lateinit var txtBatchCount: TextView
    /**
     * 当前处于批量模式的页面（null = 未进入）。
     *
     * 用页面记而不是「哪个 adapter 开着批量模式」：退出时要还原**原来那个**列表，
     * 而不是去猜用户现在在哪一页（可能已经在切换途中）。
     */
    private var batchPage: Page? = null

    // ---- 发现页 ----
    private lateinit var recyclerDiscover: RecyclerView
    private lateinit var discoverAdapter: DiscoverAdapter
    private var discoverSongs: List<Song> = emptyList()

    // ---- 音乐库页 ----
    private lateinit var searchEntry: android.widget.EditText
    /** 3.0：音乐库页副标题（与发现页副标题同位置，保持两页头部逐行对齐）。 */
    private lateinit var txtLibrarySubtitle: TextView
    private lateinit var segPlaylists: TextView
    private lateinit var segArtists: TextView
    private lateinit var recyclerPlaylists: RecyclerView
    private lateinit var recyclerArtists: RecyclerView
    private lateinit var treeAdapter: FolderTreeAdapter
    private lateinit var gridAdapter: PlaylistGridAdapter
    /** 树形目录路径栈：从顶层到当前层（空 = 顶层）。 */
    private val treeStack = mutableListOf<TreeNode>()
    private var treeRoots: List<TreeNode> = emptyList()
    private lateinit var txtTreePath: TextView
    private lateinit var btnSeekBack: TextView
    private lateinit var btnSpeed: TextView
    private lateinit var btnSeekForward: TextView
    /** 任一进度条拖动中（手指按住）：不刷新时间文本、不进入沉浸。 */
    private var seeking = false
    /** 设置对话框引用（供 UI 测试同步断言；正常流程不依赖）。 */
    internal var settingsDialog: AlertDialog? = null
    private lateinit var artistAdapter: ArtistAdapter
    private var artistGroups: List<Pair<String, List<Song>>> = emptyList()
    private var artistLoaded = false
    private var artistLoading = false

    // ---- 歌单/歌曲列表页 ----
    private lateinit var txtPlaylistTitle: TextView
    private lateinit var recyclerSongs: RecyclerView

    // ---- 搜索页 ----
    private lateinit var etSearch: android.widget.EditText
    private lateinit var txtSearchHint: TextView
    private lateinit var recyclerSearch: RecyclerView
    private lateinit var searchAdapter: SearchAdapter
    private var searchPlaylists: List<Playlist> = emptyList()
    private var searchSongs: List<Song> = emptyList()

    // ---- 播放页 ----
    private lateinit var txtPlayerTitle: TextView
    private lateinit var txtPlayerFolder: TextView
    private lateinit var imgCd: ImageView
    private lateinit var txtNowLyric: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var txtTime: TextView
    /** 2.16：进度区改为「左当前位置 · 右总时长」两端独立时间。 */
    private lateinit var txtTimeTotal: TextView
    private lateinit var btnPlayPlayer: ImageButton
    private var currentCoverKey: String? = null
    /**
     * 当前歌曲封面（2.12.1）。歌词页/播放页的「封面背景」直接用这份 bitmap，
     * 避免切页时再走一遍 CoverLoader（磁盘/解析）。切歌或加载失败即置 null。
     */
    private var currentCoverBmp: Bitmap? = null
    /**
     * 上一次「歌词页/播放页是否正用封面背景」的状态（2.12.1）。
     * 只在翻转时重刷适配器配色，避免每次刷新背景都全量 notifyDataSetChanged。
     */
    private var lastCoverTextState = false
    private lateinit var playerBars: PlayerSystemBars
    /** 用户手动滑动歌词页的时间（4 秒冷却期内不自动回位）。 */
    private var lastLyricUserScroll = 0L
    /** 播放页沉浸模式。 */
    private var playerImmersed = false
    private val immersionHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val immersionRunnable = Runnable { enterImmersion() }
    private lateinit var playerHeader: View
    private lateinit var playerControlsMain: View
    private lateinit var playerControlsExtra: View
    /** 2.16：快退/倍速/快进行（沉浸态此前漏隐藏，粉丝截图里能看到它和封面一起留着）。 */
    private lateinit var playerControlsSeek: View
    private lateinit var txtImmersiveLyric: android.widget.TextView
    private lateinit var bottomNav: android.view.ViewGroup

    // ---- 收藏页 ----
    private lateinit var viewFavorites: View
    private lateinit var btnFavorite: android.widget.TextView
    private lateinit var recyclerFavorites: RecyclerView
    private lateinit var txtFavoritesEmpty: TextView
    private lateinit var favoritesAdapter: SongAdapter
    private var favoriteSongs: List<Song> = emptyList()

    // ---- 歌单列表页（2.14：导航「歌单」的落地页，内含「收藏」+ 自建歌单）----
    private lateinit var viewPlaylistsPage: View
    private lateinit var recyclerPlaylistsPage: RecyclerView
    private lateinit var txtPlaylistsEmpty: TextView
    private lateinit var playlistsPageAdapter: PlaylistGridAdapter
    /** 当前展示的歌单项（第一项恒为「收藏」）。 */
    private var playlistsPageItems: List<Playlist> = emptyList()
    /** 「收藏」项在列表里的名字，点它走原有的收藏页。用常量避免与自建歌单重名歧义。 */
    private val favoritesEntryName: String get() = getString(R.string.favorites_title)

    // ---- 视频页 ----
    private lateinit var viewVideo: View
    private lateinit var viewVideos: View
    private lateinit var recyclerVideos: RecyclerView
    private lateinit var txtVideosEmpty: TextView
    private lateinit var txtVideosSubtitle: TextView
    private lateinit var videoAdapter: SongAdapter
    private var videoSongs: List<Song> = emptyList()
    /**
     * uri -> 是否含真实视频轨（2.13）。`isVideoFile` 要读文件头，而打开视频列表会对
     * 库里每一首都调它；缓存后同一文件只探测一次，避免列表卡顿。
     * 重新扫描库时清空（文件可能被替换）。
     */
    private val videoFlagCache =
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** 是否已有后台线程在预热 [videoFlagCache]（2.13）：避免反复进出列表时不断起线程。 */
    private val videoWarmRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 预热进行中又被请求了一次（库更新）：等本轮结束再补跑（2.13）。 */
    private var videoWarmPending = false
    private lateinit var videoSurface: android.view.TextureView
    private lateinit var txtVideoHint: android.widget.TextView
    private lateinit var seekVideo: SeekBar
    private lateinit var txtVideoTime: android.widget.TextView
    private var videoSurfaceAttached = false
    private var videoSpeedUp = false
    private var videoDownX = 0f
    private var videoW = 0
    private var videoH = 0
    /**
     * 切歌后等待新视频首帧（2.13）。期间画面透明，避免 TextureView 继续显示
     * 上一个视频的残留帧（粉丝反馈「画面是之前的视频，但音频正常」）。
     */
    private var videoFramePending = false
    /**
     * 「新首帧」最早被认可的时刻（2.13）。
     * 切歌瞬间旧播放器的余帧会继续触发 onSurfaceTextureUpdated，
     * 不设时间门槛就会把旧帧误判成新帧、立刻显示出来。
     */
    private var videoFrameReadyAfter = 0L
    private val videoFrameHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** 视频页是否处于全屏（系统栏已隐藏）。 */
    private var videoImmersive = false
    private val videoLongPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var cdAnimator: ObjectAnimator? = null

    // ---- 全屏歌词页 ----
    private lateinit var recyclerLyricFull: RecyclerView
    private lateinit var btnTranslate: Button
    private lateinit var txtLyricsTitle: TextView
    /** 2.16：歌词页无歌词空状态（此前整屏空白）。 */
    private lateinit var lyricsEmpty: View
    private var lastSong: Song? = null
    /**
     * 当前歌词来源（3.1.1）：「内嵌歌词」/「识别歌词」/ 外置 .lrc 的文件名 / null。
     *
     * 改原文要知道能不能写回去 —— 内嵌 USLT/SYLT 标签没有可写的文件，
     * 只有外置 .lrc 与应用内 asr_lrc 才写得了。
     */
    private var lastLyricName: String? = null
    private var translating = false
    /**
     * 用户在翻译中途点了「取消」（3.0 修复：此前取消按钮只管识别，对翻译完全无效）。
     *
     * 与 [translationGeneration] 刻意分开：generation 变化表示「这次结果已经作废、不要了」，
     * 而主动取消要**保留已经翻好的行**——本地离线一次可能几十分钟，全丢掉太浪费。
     */
    private var transCancelled = false
    private var translationGeneration = 0L
    private val translationHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var translationTimeout: Runnable? = null
    private var transFailedLines: List<Pair<Int, String>> = emptyList()

    /** 看门狗时长：翻译**完全没有进度**这么久才判定卡死（有进度会顺延，见 [kickTranslationTimeout]）。 */
    private val translationTimeoutMs = 15 * 60 * 1000L

    /** 防止网络请求异常退出或回调丢失后永久卡住「翻译中」。 */
    private fun armTranslationTimeout(): Long {
        translationTimeout?.let { translationHandler.removeCallbacks(it) }
        val generation = ++translationGeneration
        transCancelled = false // 新请求开始：清掉上一次的取消标志
        val timeout = Runnable {
            if (translating && translationGeneration == generation) {
                translating = false
                if (::btnTranslate.isInitialized) {
                    btnTranslate.isEnabled = true
                    btnTranslate.text = getString(R.string.translate)
                }
                // 状态行也要收起：它同时控制「生成歌词」按钮的可用性（见 asrStatusRowVisible）
                if (!asrRunning) asrStatusRowVisible(false)
                toast("翻译请求超时，已解除占用状态")
            }
        }
        translationTimeout = timeout
        translationHandler.postDelayed(timeout, translationTimeoutMs)
        return generation
    }

    /**
     * 收到一行翻译进度就把看门狗顺延。
     *
     * 为什么需要：本地离线是**逐行**推理，451 行 × 每行 1~2 秒就逼近 15 分钟的固定上限；
     * 只按固定时长判超时，会把「一直在正常出进度」的任务误判成卡死。
     */
    private fun kickTranslationTimeout() {
        val t = translationTimeout ?: return
        translationHandler.removeCallbacks(t)
        translationHandler.postDelayed(t, translationTimeoutMs)
    }

    private fun finishTranslationState() {
        translationTimeout?.let { translationHandler.removeCallbacks(it) }
        translationTimeout = null
        translationGeneration++
        translating = false
    }
    /** 本次会话是否已执行过断点续播（后台静默重扫不再重复拉起）。 */
    private var resumedLastSong = false
    private var translationPage: TranslationVault.Page? = null
    private var visibleTranslations: Map<Int, String> = emptyMap()

    private fun bindTranslationPage(song: Song?, lines: List<SubtitleLine>) {
        translationPage = if (song == null || lines.isEmpty()) null else {
            val mode = TranslationVault.mode(this)
            playbackService?.lyricPage?.takeIf {
                it.uri == song.uri.toString() && it.lines === lines && it.mode == mode
            } ?: TranslationVault.open(this, song.uri.toString(), lines, mode)
        }
        visibleTranslations = translationPage?.view().orEmpty()
    }

    private fun pageIsCurrent(page: TranslationVault.Page): Boolean =
        lastSong?.uri?.toString() == page.uri && TranslationVault.mode(this) == page.mode &&
            (page.lines === lyricLines || page.lines == lyricLines)

    private fun saveTranslatedPair(song: Song, pos: Int, first: String?, second: String?) {
        val sheet = translationPage?.takeIf { it.uri == song.uri.toString() && pageIsCurrent(it) } ?: return
        sheet.pair(pos, first, second)
        transFailedLines = transFailedLines.filterNot { it.first == pos || it.first == pos + 1 }
        refreshTranslations(sheet)
    }

    private fun refreshTranslations(page: TranslationVault.Page) {
        if (!pageIsCurrent(page)) return
        applyTranslations(page.view())
        playbackService?.reloadLyricTranslations()
    }

    private fun List<LrcLine>.toSubtitleLines() = map {
        SubtitleLine((it.startSec * 1000).toInt(), (it.endSec * 1000).toInt(), it.text)
    }

    // 歌词校准立即在应用内生效，用户确认后才更新文件。
    private var lyricSourceTicket = 0L
    private var lyricOffsetLabelView: TextView? = null
    private var lyricOffsetSong: Song? = null
    /** 对话框里跟踪的「文件自带 [offset:] 标签」（后台读出，通常为 0）。 */
    private var lyricOffsetFileTag = 0
    /** 应用内追加偏移（写入 prefs 与歌词文件时都用它）。 */
    private var lyricOffsetExtra = 0

    private lateinit var songAdapter: SongAdapter
    private lateinit var lyricAdapter: LyricAdapter

    private val prefs by lazy { getSharedPreferences("player", Context.MODE_PRIVATE) }

    private var library: MusicLibrary? = null

    /**
     * **未过滤**的完整曲库（2.14）。
     *
     * 为什么留两份：删除功能按弱志要求「不碰手机里的真实文件」，实质是隐藏。
     * 于是：
     * - [fullLibrary] = 扫描/缓存的**原始**结果，永不删数据；
     * - [library] = 按隐藏名单过滤后的**可见**曲库，所有界面照旧读它。
     *
     * 好处：① 界面代码一行不用改；② 恢复时只要重新过滤一次，不用重扫；
     * ③ 数据永不丢失（用户随时能在「已隐藏的内容」里找回）。
     * 过滤发生在**内存层**而不是文件系统层，所以重新扫描后隐藏依然生效
     * （否则「删了下次扫描又回来」）。
     */
    private var fullLibrary: MusicLibrary? = null

    private var scanning = false

    /**
     * 缓存是否正在后台加载（3.1）。
     *
     * 1000 首歌的 JSON 解析已经搬到子线程，所以启动后有一小段时间
     * [library] 还是 null。这时任何「空库判断」如果不看这个标志，
     * 就会错误地显示「没有添加歌曲」「一首歌都没有」这种引导 ——
     * 而实际只是还没读完。用户看到的就是「明明有歌却说没歌」。
     */
    @Volatile
    private var cacheLoading = false

    /**
     * 扫描进行中时，用户又点了「重新扫描」（3.0.6）。
     *
     * 弱志反馈：「刚重启时点击设置中的重新扫描，无反应，需等待一会儿后点击才生效」。
     * 根因：App 启动时 `loadCachedLibrary()` 之后会立刻起一次**静默重扫**
     * （用于发现新加的文件），那时 `scanning = true`；
     * 用户此时点「重新扫描」会被方法开头的 `if (scanning) return` **静默吞掉** ——
     * 既没有提示、也没有排队，看起来就是"按钮坏了"。
     *
     * 现在：手动触发被挡下时记一个标记，等当前扫描收尾后自动补跑一次。
     */
    private var pendingManualRescan = false

    /**
     * ASR 逐窗实时翻译：已提交到第几行（2.13 增量翻译游标）。
     * 只翻译行号 ≥ 此值的「新增行」，杜绝累计全文反复重发。
     */
    private var asrTranslatedLineCount = 0
    /**
     * 失败行重试计数：uri -> (行号 -> 已失败次数)（2.13 熔断）。
     * 超过 [MAX_LINE_RETRY] 的行不再重发——否则永久失败的行会被每窗重试，
     * 把费用放大到几十倍（这是一小时 10 元的主因）。
     */
    private val transFailCount = HashMap<String, HashMap<Int, Int>>()

    /** ASR 逐窗实时翻译状态（切歌时清空）。 */
    private fun resetAsrTranslateState() {
        asrTranslatedLineCount = 0
    }

    /** 随机顺序：会话级固定种子，保证列表不闪跳（2.13）。 */
    private var randomSeed = System.currentTimeMillis()

    // 仅供浏览页使用，播放队列由 MediaPlaybackService 持有。
    private var currentSongs: List<Song> = emptyList()

    /**
     * 设置面板里当前选中的排序下标（3.0.6）。
     *
     * 排序在 UI 上横跨**两个** RadioGroup（4 个选项放一行太挤），
     * 只有单选组内部互斥、跨组不互斥，所以用一个字段记住「真正选的是第几个」，
     * 保存时读它，而不是分别读两个组的 checkedRadioButtonId。
     */
    private var currentSongSort = 0
    private var lyricLines: List<SubtitleLine> = emptyList()
    private var durationMs = 0
    private var currentLyricHighlight = -1

    // ---- 播放服务 ----
    private var playbackService: MediaPlaybackService? = null
    private var bound = false
    private var serviceStarted = false
    private var pendingStart: Pair<List<Song>, Int>? = null
    private var pendingQueueMetadata = false
    private var updateQueueDialog: ((MediaPlaybackService?) -> Unit)? = null

    private var page = Page.DISCOVER

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? MediaPlaybackService.PlaybackBinder)?.service() ?: return
            playbackService = svc
            bound = true
            svc.setListener(serviceListener)
            val pending = pendingStart
            if (pending != null) {
                pendingStart = null
                svc.startPlaylist(pending.first, pending.second, library?.lyrics ?: emptyMap())
            } else {
                svc.pushState()
                if (!showingPreview) maybeResumeLastSong()
            }
            if (pendingQueueMetadata) {
                pendingQueueMetadata = false
                if (!showingPreview) library?.let { svc.refreshQueueMetadata(it) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            playbackService = null
            updateQueueDialog?.invoke(null)
        }
    }

    private val serviceListener = object : MediaPlaybackService.Listener {
        override fun onQueueChanged() {
            updateQueueDialog?.invoke(playbackService)
        }

        override fun onSongChanged(song: Song?, lines: List<SubtitleLine>, lyricName: String?) {
            val changedSong = song?.uri != lastSong?.uri
            if (!changedSong && asrRunning && song != null &&
                asrLiveUri == song.uri.toString() && asrLiveLines.isNotEmpty()) return
            txtPlayerTitle.text = song?.title ?: ""
            txtPlayerFolder.text = song?.artist ?: ""
            txtMiniTitle.text = song?.title ?: ""
            updateFavoriteButton(song)
            hasSong = song != null
            // 3.0.7：视频按钮的显隐现在由「工具行自定义」决定，
            // 这里只更新它**该不该对当前歌显示**，不再直接改 visibility ——
            // 直接改会覆盖用户在面板里的配置（把隐藏的按钮又显示出来）。
            updateVideoToolVisibility()
            // 切歌：隐藏上一个视频的残留帧，等新视频首帧再显示（2.13）
            if (changedSong) awaitVideoFirstFrame()
            // 切歌：重置 ASR 逐窗翻译游标（新歌的行号从 0 重新计数，2.13）
            if (changedSong && !asrRunning) resetAsrTranslateState()
            // 底部迷你条显隐（与 showPage 共用同一个判定，避免两处副本走样）
            updateMiniPlayerVisibility()
            lyricLines = lines
            lastSong = song
            lastLyricName = lyricName
            bindTranslationPage(song, lines)
            currentLyricHighlight = -1
            lyricAdapter.submit(lines)
            // 2.16：切歌后刷新空状态（有歌词则隐藏引导）
            updateLyricsEmpty()
            updateNowLyric(-1)
            transFailedLines = emptyList()
            // 翻译请求在途时不重置 translating / 按钮，防止跨歌并发翻译导致译文串歌（1.30）
            if (!translating) {
                btnTranslate.isEnabled = true
                btnTranslate.text = getString(R.string.translate)
            }
            val speed = playbackService?.currentSpeed() ?: 1f
            btnSpeed.text = if (speed == 1f) "1x" else "${speed}x"
            applyTranslations(visibleTranslations)
            maybeAutoTranslate(song, lines)
            if (!changedSong && currentCoverKey == song?.uri?.toString()) return
            imgCd.setImageResource(R.drawable.ic_music_tinted)
            currentCoverKey = song?.uri?.toString()
            // 切歌不主动清背景（会闪纯色）；等封面回调定夺——有封面铺封面，没有则回退。
            // 与 imgCd 的行为一致：旧图留到新图加载完再替换。
            if (song != null) {
                CoverLoader.load(this@MainActivity, song.uri, coverLoadSize(), folder = song.folder, songSize = song.size) { bmp ->
                    if (song.uri.toString() == currentCoverKey) {
                        if (bmp != null) {
                            imgCd.setImageBitmap(bmp)
                            currentCoverBmp = bmp
                            // 播放页主色渐变按封面算；歌词页/播放页的封面背景一并刷新
                            applyPlayerBackground(bmp)
                        } else {
                            currentCoverBmp = null
                            applyPlayerBackground(null)
                        }
                        // 无封面的歌 → cover 为 null → 自动回退自定义背景图/纯色
                        applyPageBackground()
                    }
                }
            } else {
                currentCoverBmp = null
                applyPlayerBackground(null)
                applyPageBackground()
            }
        }

        override fun onProgress(position: Int, duration: Int, lyricIndex: Int) {
            durationMs = duration
            if (seekBar.max != duration) {
                seekBar.max = duration
            }
            if (miniSeekBar.max != duration) {
                miniSeekBar.max = duration
            }
            if (page == Page.VIDEO) {
                if (seekVideo.max != duration) seekVideo.max = duration
                if (!seekVideo.isPressed) seekVideo.progress = position
                if (!seeking) {
                    txtVideoTime.text = formatTime(position) + " / " + formatTime(duration)
                }
            }
            if (!seekBar.isPressed) {
                seekBar.progress = position
            }
            if (!miniSeekBar.isPressed) {
                miniSeekBar.progress = position
            }
            // 拖动中不刷新时间文本（保持手指预览位置，onProgressChanged 已设置）
            if (!seeking) {
                updateTime(position)
            }
            // 识别实时歌词激活时（服务里还没有该歌的正式歌词）：按已识别行本地算高亮
            var highlightIdx = lyricIndex
            if (asrRunning && asrLiveUri == lastSong?.uri?.toString() && asrLiveUri != null && asrLiveLines.isNotEmpty()) {
                highlightIdx = asrLiveLines.indexOfLast { it.startMs <= position }
            }
            updateNowLyric(highlightIdx)
            if (highlightIdx != currentLyricHighlight) {
                currentLyricHighlight = highlightIdx
                lyricAdapter.setCurrent(highlightIdx)
                scrollToLyric(highlightIdx)
            }
        }

        override fun onChannelFlipChanged(on: Boolean) {
            applyChannelFlipButton()
        }

        override fun onPlayStateChanged(playing: Boolean) {
            updatePlayButtons(playing)
            updateCdAnimation(playing)
            if (page == Page.VIDEO) {
                txtVideoHint.visibility = if (playing) View.GONE else View.VISIBLE
                findViewById<ImageButton>(R.id.btnVideoPlay).setImageResource(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play
                )
            }
        }
    }

    private val treePicker =
        registerForActivityResult(OpenTreePersistable()) { uri ->
            if (uri == null) {
                // 一键扫描的队列模式下用户取消了这一步：停下来，把剩下的告诉他（还能再点一次继续）
                if (pendingScanQueue.isNotEmpty()) {
                    val left = pendingScanQueue.size
                    pendingScanQueue = emptyList()
                    toast(getString(R.string.scan_all_undone, left))
                }
                return@registerForActivityResult
            }
            // 3.0.1：一键扫描的授权队列 —— 这一步属于队列时，授权完接着弹下一个
            val inQueue = pendingScanQueue.isNotEmpty()
            if (inQueue) pendingScanQueue = pendingScanQueue.drop(1)
            persistRead(uri)
            // 判断是不是新增的根（要在 addTreeUri 之前比）
            val isNewRoot = savedTreeUris().none { it.toString() == uri.toString() }
            addTreeUri(uri)
            // 2.1：这次选文件夹已同时申请写权限，扫描完成后把之前只能存应用内的识别歌词补写回音乐文件夹
            pendingLrcFlush = true
            if (inQueue) {
                // 队列期间不逐个重扫（会重复扫很多次），等全部授权完统一扫一次
                scanQueueDone++
                if (isNewRoot) scanQueueNew++
                launchNextScanAuth()
            } else {
                // 2.13：新增文件夹只扫新根再与已有库合并；重选已添加过的文件夹仍走全量
                if (isNewRoot) scanLibraryIncremental(uri) else scanLibrary()
            }
        }

    // ---------- 一键扫描文件库（3.0.1 · 方案 D）----------
    // 背景：Android 11+ 禁止 SAF 一次授权整个存储（内部存储根 / Download 根 / Android/data 都不行），
    // 所以「一键」只能做到「一键**发现**」——先把手机里所有含音频的文件夹列出来让用户勾，
    // 再逐个引导授权（授权时用 EXTRA_INITIAL_URI 直接定位，用户不用自己翻目录）。

    /** 待授权的候选文件夹队列（空 = 不在队列模式）。 */
    private var pendingScanQueue: List<FoundFolder> = emptyList()
    private var scanQueueTotal = 0
    private var scanQueueDone = 0
    private var scanQueueNew = 0

    /** 读取媒体库所需权限：API 33+ 是 READ_MEDIA_AUDIO，其余是 READ_EXTERNAL_STORAGE。 */
    private fun scanAllAudioPermission(): String =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_AUDIO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private val audioPermRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                showScanAllDialog()
            } else {
                // 3.0.4：拒绝后必须给出路。勾了「不再询问」时系统连弹窗都不再给，
                // 只留一句 toast 用户会以为功能坏了（粉丝原话：「根本点不进去」）。
                showScanPermHelp()
            }
        }

    /** 读媒体权限被拒后的引导：讲清用途 + 一键跳到本应用的权限页。 */
    private fun showScanPermHelp() {
        AccentDialogBuilder(this)
            .setTitle(R.string.scan_perm_title)
            .setMessage(R.string.scan_perm_msg)
            .setPositiveButton(R.string.scan_perm_go) { _, _ ->
                try {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", packageName, null)
                        )
                    )
                } catch (e: Exception) {
                    toast(getString(R.string.scan_all_need_perm))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // 混合扫描与“一键发现”使用同一项权限，但返回时只扫描已选的目录。
    private val hybridPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startLibraryScan(silent = false, hybrid = true)
        else {
            toast("未获得音频权限，改用 SAF 快速扫描")
            scanLibrary()
        }
    }

    private fun startHybridScan() {
        val perm = scanAllAudioPermission()
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startLibraryScan(silent = false, hybrid = true)
        } else {
            AccentDialogBuilder(this)
                .setTitle("允许读取系统音频索引？")
                .setMessage("只整理已授权的目录。首次建立索引，之后长期保留，优先查有变化的目录并分批轮查。若改动未被发现，可用快速扫描核对全部目录。拒绝授权仍可用 SAF 扫描。")
                .setPositiveButton("继续") { _, _ -> hybridPermission.launch(perm) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /** 入口：有权限就直接列文件夹，没有就先要权限。 */
    private fun startScanAll() {
        val perm = scanAllAudioPermission()
        val ok = try {
            checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
        if (ok) showScanAllDialog() else audioPermRequest.launch(perm)
    }

    /** 列出媒体库里含音频的文件夹（后台查库）→ 多选 → 逐个授权。 */
    private fun showScanAllDialog() {
        Thread {
            val found = FolderDiscovery.discover(this)
            runOnUiThread {
                if (found.isEmpty()) {
                    toast(getString(R.string.scan_all_none))
                    return@runOnUiThread
                }
                // 已经授权过的标出来，并且默认不勾（避免重复弹授权）
                val addedDocs = savedTreeUris().mapNotNull { t ->
                    try {
                        DocumentsContract.getTreeDocumentId(t)
                    } catch (e: Exception) {
                        null
                    }
                }
                val labels = found.map { f ->
                    val mark =
                        if (f.docId in addedDocs) "（${getString(R.string.scan_all_added)}）" else ""
                    "${f.label}  ·  ${f.count} 首$mark"
                }.toTypedArray()
                val checked = BooleanArray(found.size) { i -> found[i].docId !in addedDocs }
                AccentDialogBuilder(this)
                    .setTitle(R.string.scan_all_title)
                    .setMessage(R.string.scan_all_msg)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton(R.string.ok) { _, _ ->
                        val picks = found.filterIndexed { i, f ->
                            checked[i] && f.docId !in addedDocs
                        }
                        if (picks.isEmpty()) return@setPositiveButton
                        pendingScanQueue = picks
                        scanQueueTotal = picks.size
                        scanQueueDone = 0
                        scanQueueNew = 0
                        launchNextScanAuth()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }.start()
    }

    /** 按队列逐个弹授权（SAF 一次只能选一个目录，只能一个个来）。 */
    private fun launchNextScanAuth() {
        val next = pendingScanQueue.firstOrNull()
        if (next == null) {
            pendingScanQueue = emptyList()
            if (scanQueueNew > 0) {
                toast(getString(R.string.scan_all_done, scanQueueNew))
                scanLibrary()
            }
            return
        }
        toast(
            getString(R.string.scan_all_auth, scanQueueDone + 1, scanQueueTotal, next.label)
        )
        // 预定位到该文件夹（用户通常只需点「使用此文件夹」）
        treePicker.launch(next.docId)
    }

    /** 是否要在下次扫描完成后补写「应用内兜底」的识别歌词（重选文件夹拿到写权限时置真）。 */
    private var pendingLrcFlush = false

    /** 自定义封面选图（复制到内部存储，无需持久授权）。 */
    private var pendingCoverTarget: String? = null
    /** 单曲封面模式下的目标歌曲（取文件大小参与封面 key，2.11）。 */
    private var pendingCoverSong: Song? = null
    /** 批量封面模式：非空时 coverPicker 回调对这批歌曲批量写单曲封面。 */
    private var pendingBatchSongs: List<Song>? = null

    // ---- 歌词识别（1.33.1 实验）----
    @Volatile private var generationCancelled = false
    /** 本地翻译模型下载的取消标志（3.0）。取消后已下好的文件保留，下次接着下。 */
    @Volatile
    private var mtDownloadCancelled = false
    @Volatile
    private var asrRunning = false
    /** 正在实时显示识别歌词的歌曲 uri（边听边出）；null 表示无。 */
    @Volatile
    private var asrLiveUri: String? = null
    private var asrLiveLines: List<SubtitleLine> = emptyList()
    private lateinit var txtAsrStatus: TextView
    private lateinit var btnAsrCancel: Button
    private val asrAudioPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) startAsrTranscribe(uri, null)
        }
    /** 手动导入模型文件（Android 11+ 的 Android/data 目录文件管理器进不去）。 */
    private val asrModelPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (!uris.isNullOrEmpty()) {
                val spec = SpeechRecManager.currentSpec(this)
                val dialog = AccentDialogBuilder(this).setTitle(R.string.asr_import_model)
                    .setMessage("正在校验并导入${spec.displayName}模型…").setCancelable(false).show()
                Thread {
                    val n = SpeechRecManager.importModelFiles(applicationContext, uris, spec)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        dialog.dismiss()
                        toast(if (n > 0) getString(R.string.asr_import_done, n)
                              else getString(R.string.asr_import_none, spec.displayName))
                        showAsrDialog()
                    }
                }.start()
            }
        }
    /**
     * 封面选择（3.0.7 改）。
     *
     * ⚠️ 原先用 [ActivityResultContracts.GetContent]，它发的是 `ACTION_GET_CONTENT` ——
     * Android 13+ 上系统会把它**接管成 PhotoPicker**，部分 ROM（小米澎湃 OS）还会
     * 拦成「只能安全访问」，导致根本选不到图（粉丝 2026-11-09 反馈）。
     *
     * 改用 [ActivityResultContracts.OpenDocument]（`ACTION_OPEN_DOCUMENT`），
     * 走的是系统「文件」选择器，不经过 PhotoPicker，因此不受那层策略限制。
     * 代价是**必须传 mime 数组**（GetContent 传的是单个字符串）。
     */
    private val coverPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val target = pendingCoverTarget
        pendingCoverTarget = null
        val targetSong = pendingCoverSong
        pendingCoverSong = null
        val batch = pendingBatchSongs
        pendingBatchSongs = null
        android.util.Log.d("ShiYinCover", "coverPicker uri=$uri target=$target batch=${batch?.size}")
        if (uri == null || (target == null && batch == null)) {
                return@registerForActivityResult
            }
            // 批量模式：对勾选歌曲逐一写单曲封面
            // 批量模式：源图只复制一次，所有勾选歌曲共享（避免 content uri 一次性读取导致坏引用）
            if (batch != null) {
                val shared = CoverManager.copySharedCover(this, uri)
                var ok = 0
                if (shared != null) {
                    batch.forEach { s ->
                        CoverManager.setSongCoverInternal(this, s.uri.toString(), s.size, shared)
                        ok++
                        CoverLoader.invalidate(s.uri.toString())
                    }
                }
                if (ok > 0) {
                    toast(getString(R.string.batch_cover_done, ok))
                    refreshLibGrid()
                    refreshCdCover()
                } else {
                    toast(getString(R.string.cover_failed))
                }
                return@registerForActivityResult
            }
            // 到此处 batch 分支已 return；若 target 为空（单选模式必非空）直接放弃
            val t = target ?: return@registerForActivityResult
            val ok = if (t.startsWith("pl:")) {
                CoverManager.setPlaylistCover(this, t.removePrefix("pl:"), uri) != null
            } else {
                CoverManager.setSongCover(
                    this, t.removePrefix("song:"), targetSong?.size ?: 0L, uri
                ) != null
            }
            if (ok) {
                CoverLoader.invalidate(t.removePrefix("song:"))
                toast(getString(R.string.cover_saved))
                refreshLibGrid()
                refreshCdCover()
                // 2.14：新歌单页是独立的 adapter，封面变化要单独通知它
                refreshPlaylistsPage()
            } else {
                toast(getString(R.string.cover_failed))
            }
        }

    /**
     * 背景图选择（确认裁剪后才替换内部副本）。
     *
     * 3.0.7：与 [coverPicker] 同因改用 OpenDocument —— GetContent 在 Android 13+
     * 会被系统换成 PhotoPicker，小米澎湃下还可能被拦成「安全访问」。
     */
    private val bgPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        showBgCropDialog(this, AccentDialogBuilder(this), uri, findViewById(R.id.pageContainer)) {
            applyPageBackground()
            // 封面背景开启时提示优先级，否则用户会以为背景图没生效
            toast(getString(if (coverBgEnabled()) R.string.bg_saved_cover_bg_on else R.string.bg_saved))
        }
    }

    private var pendingLyricAudio: String? = null
    @Volatile private var lyricLinkBusy = false
    private val lyricPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pendingLyricAudio
        pendingLyricAudio = null
        if (uri == null || target == null) return@registerForActivityResult
        val audio = Uri.parse(target)
        val manual = ManualLyrics(this)
        val previous = manual.get(audio)
        lyricLinkBusy = true
        lyricTask({
            try { manual.link(audio, uri) } finally { lyricLinkBusy = false }
        }) { name ->
            // 重选同一文档不会触发偏好监听，也要重试上次失效的文件。
            if (previous == LyricRef(name, uri) && playbackService?.currentSongSafe()?.uri == audio) {
                playbackService?.reloadCurrentLyric()
            }
            toast("已关联 $name")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingLyricAudio", pendingLyricAudio)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 3.1 启动耗时打点（只记毫秒数，不记歌名 —— 便于用户反馈「慢在哪一步」）
        val tStart = System.currentTimeMillis()
        var tPrev = tStart
        fun stage(name: String) {
            val now = System.currentTimeMillis()
            PlaybackLog.log("boot $name: +${now - tPrev}ms (total ${now - tStart}ms)")
            tPrev = now
        }
        // 最先安装全局崩溃捕获（越早越好），并检测上次未读崩溃日志 → 稍后弹窗
        CrashCatcher.install(applicationContext)
        // 3.0.1：运行日志实时落盘 —— 闪退后重开时内存缓冲已清空，只有落盘才留得住崩溃前的最后几条
        // （粉丝反馈：崩过一次后重开，导出的日志里完全没有崩溃前的内容，查不到崩在哪一步）
        PlaybackLog.attach(applicationContext)
        // 3.1：后台预热 ICU 拼音转写器。
        // 不在这里同步初始化（那会阻塞首帧），也不完全等到用时才初始化
        // （那样第一次切到音乐库会卡 0.3 秒）。后台线程预热是两头都不得罪的做法。
        //
        // 3.1.2：补上**完成回调**。没有它时，若首帧渲染早于预热完成，
        // 歌单会按「退化序」（汉字按码位）排一次且再没人纠正 ——
        // 表现为「歌单顺序不对、字母导航只剩几个字母」，直到切页才自愈
        // （粉丝反馈「歌单和点开的不一样，后面自行恢复了」）。
        NameOrder.warmUpAsync {
            // 回调在主线程；触发时界面可能已销毁、曲库可能还没读完，都要让路
            if (isFinishing || isDestroyed) return@warmUpAsync
            if (library == null || !::gridAdapter.isInitialized) return@warmUpAsync
            // 重排一次：keyOf 不会缓存「退化键」，所以这次拿到的是真正的拼音序
            applyLibLayout()
        }
        val pendingCrash = CrashCatcher.takeCrashLog(this)
        // 3.1.5：识别阶段的「崩前记录」（见 [AsrStage]）。
        //
        // native 层崩溃时 [CrashCatcher] 收不到任何东西，只能靠这个反推：
        // 粉丝「点生成歌词点确定就闪退」正是这种情况。取走即清，只提示一次。
        val pendingAsrCrash = AsrStage.takePendingCrash(this)
        // 在 Activity 创建前应用保存的深色模式（进程级设置，不调用会回系统默认导致深色失效）
        applyDarkMode(prefs.getBoolean(KEY_DARK, false))
        super.onCreate(savedInstanceState)
        pendingLyricAudio = savedInstanceState?.getString("pendingLyricAudio")
        stage("pre-super")
        setContentView(R.layout.activity_main)
        stage("inflate")

        if (pendingCrash != null) {
            AccentDialogBuilder(this)
                .setTitle("崩溃日志")
                .setMessage(pendingCrash)
                .setPositiveButton("复制") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", pendingCrash))
                    toast("已复制，发给作者即可")
                }
                .setNegativeButton("知道了", null)
                .show()
        } else if (pendingAsrCrash != null && AsrStage.shouldWarn(pendingAsrCrash.step)) {
            // 3.1.5：识别中途崩溃过（Java 层抓不到堆栈的那种）。
            //
            // 只说不带误导：讲清「崩在哪一步」+「现在能做什么」，并把日志导出的入口
            // 直接摆在弹窗里 —— 让用户多走一层菜单，他多半就不发了。
            val whenText = try {
                java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(pendingAsrCrash.atMs))
            } catch (e: Exception) {
                ""
            }
            val songText = pendingAsrCrash.song?.let { "《$it》" } ?: ""
            AccentDialogBuilder(this)
                .setTitle("上次生成歌词时闪退了")
                .setMessage(
                    "上次在 $whenText$songText 生成歌词时，App 崩溃了。\n\n" +
                        "崩溃位置：" + AsrStage.describe(pendingAsrCrash.step) + "\n\n" +
                        "建议先试：设置 → 歌词 → 识别模型 → 删掉当前模型并重新下载。" +
                        "如果仍然闪退，请点下面的「导出运行日志」把内容发给作者。"
                )
                .setPositiveButton("导出运行日志") { _, _ -> showPlaybackLogDialog() }
                .setNegativeButton(R.string.close, null)
                .show()
        }

        viewDiscover = findViewById(R.id.pageDiscover)
        viewLibrary = findViewById(R.id.pageLibrary)
        viewPlaylist = findViewById(R.id.pagePlaylist)
        viewSearch = findViewById(R.id.pageSearch)
        viewPlayer = findViewById(R.id.pagePlayer)
        viewLyrics = findViewById(R.id.pageLyrics)
        playerBars = PlayerSystemBars(window, findViewById(R.id.pageContainer), viewPlayer, viewLyrics)
        syncPlayerBars()
        txtAsrStatus = findViewById(R.id.txtAsrStatus)
        btnAsrCancel = findViewById(R.id.btnAsrCancel)
        btnAsrCancel.setOnClickListener {
            if (asrRunning) {
                generationCancelled = true
                txtAsrStatus.text = "正在取消识别，保留已完成的草稿…"
                return@setOnClickListener
            }
            if (translating) {
                // 翻译中：置标志即可 —— 引擎每翻完一行检查一次，停下时已翻好的行照常写进缓存。
                // 此前这里只设 asrCancelled（识别专用标志），所以翻译中怎么点都没反应（粉丝反馈）。
                transCancelled = true
                txtAsrStatus.text = getString(R.string.trans_cancelling)
                return@setOnClickListener
            }
        }
        asrStatusRowVisible(false)
        playerHeader = findViewById(R.id.playerHeader)
        playerControlsMain = findViewById(R.id.playerControlsMain)
        playerControlsExtra = findViewById(R.id.playerControlsExtra)
        playerControlsSeek = findViewById(R.id.playerControlsSeek)
        txtImmersiveLyric = findViewById(R.id.txtImmersiveLyric)
        bottomNav = findViewById(R.id.bottomNav)
        viewFavorites = findViewById(R.id.pageFavorites)
        btnFavorite = findViewById(R.id.btnFavorite)
        recyclerFavorites = findViewById(R.id.recyclerFavorites)
        txtFavoritesEmpty = findViewById(R.id.txtFavoritesEmpty)
        btnFavorite.setOnClickListener {
            val song = playbackService?.currentSongSafe() ?: return@setOnClickListener
            val on = FavoritesManager.toggle(this, song.uri.toString())
            toast(getString(if (on) R.string.favorited else R.string.unfavorited))
            updateFavoriteButton(song)
            if (page == Page.FAVORITES) openFavorites()
        }

        // ---- 歌单列表页（2.14）----
        viewPlaylistsPage = findViewById(R.id.pagePlaylists)
        recyclerPlaylistsPage = findViewById(R.id.recyclerPlaylistsPage)
        txtPlaylistsEmpty = findViewById(R.id.txtPlaylistsEmpty)

        viewVideo = findViewById(R.id.pageVideo)
        // 视频列表页（导航栏「视频」，2.0）
        viewVideos = findViewById(R.id.pageVideos)
        recyclerVideos = findViewById(R.id.recyclerVideos)
        txtVideosEmpty = findViewById(R.id.txtVideosEmpty)
        txtVideosSubtitle = findViewById(R.id.txtVideosSubtitle)
        videoAdapter = SongAdapter(
            hasLyric = { false },
            onClick = { pos ->
                if (videoSongs.isNotEmpty()) {
                    playSong(videoSongs, pos)
                    openVideoPage()
                }
            },
            // 2.14：视频列表里也能长按删（与其它歌曲列表一致）
            onLongClick = { song -> showSongMenu(song) }
        )
        recyclerVideos.layoutManager = LinearLayoutManager(this)
        recyclerVideos.adapter = videoAdapter

        videoSurface = findViewById(R.id.videoSurface)
        txtVideoHint = findViewById(R.id.txtVideoHint)
        seekVideo = findViewById(R.id.seekVideo)
        txtVideoTime = findViewById(R.id.txtVideoTime)
        findViewById<Button>(R.id.btnVideoBack).setOnClickListener { closeVideoPage() }
        findViewById<ImageButton>(R.id.btnVideo).setOnClickListener { openVideoPage() }
        findViewById<ImageButton>(R.id.btnVideoPlay).setOnClickListener {
            playbackService?.togglePlay()
        }
        videoSurface.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                st: android.graphics.SurfaceTexture, width: Int, height: Int
            ) {
                PlaybackLog.log("video surface available ${width}x$height")
                playbackService?.attachVideoSurface(android.view.Surface(st))
                videoSurfaceAttached = true
                fitVideoSurface(width, height)
            }

            override fun onSurfaceTextureSizeChanged(
                st: android.graphics.SurfaceTexture, width: Int, height: Int
            ) {
                // 方向切换/布局变化后画面区域尺寸变了，必须重新适配（1.31）。
                // 之前留空导致沿用旧 matrix：打开视频页时系统先按竖屏布局回调 available，
                // 随即转横屏，旧 matrix 把画面缩放平移到已不存在的区域——只看到视频最上方的部分。
                fitVideoSurface(width, height)
            }

            override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                videoSurfaceAttached = false
                // surface 销毁时立即脱离画面，避免 MediaPlayer 持续向已销毁 surface 输出（跳歌/闪退）
                playbackService?.attachVideoSurface(null)
                return true
            }

            override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {
                // 新视频首帧到达：结束「等首帧」状态，显示画面（2.13）
                // 2.13：加时间门槛——切歌瞬间旧播放器可能仍有余帧在刷，若立刻判定
                // 「首帧已到」就会把旧画面当新画面显示出来（原 bug 复现）。
                // 只有「隐藏之后又过了至少一帧时长」才认账。
                if (videoFramePending && System.currentTimeMillis() >= videoFrameReadyAfter) {
                    videoFramePending = false
                    videoFrameHandler.removeCallbacksAndMessages(null)
                    videoSurface.alpha = 1f
                    PlaybackLog.log("video first frame shown")
                }
            }
        }
        videoSurface.setOnTouchListener { v, ev -> handleVideoTouch(v, ev) }
        // 2.13：布局尺寸变化后必须重新适配画面。
        // `openVideoPage` 里的 fit 是在 post 中调用，若此刻 view 刚 GONE→VISIBLE、
        // 布局尚未完成，拿到的 width/height 可能是 0 —— 而尺寸未知时只能给「不缩放」的
        // 保守矩阵，表现为画面按原始像素铺开、**只看到左上角一块**（粉丝反馈的「只显示一部分」）。
        // 布局监听可保证：无论何时布局落定，都用真实尺寸重算一次（幂等、开销极小）。
        videoSurface.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (l == ol && t == ot && r == or && b == ob) return@addOnLayoutChangeListener
            if (page == Page.VIDEO) {
                fitVideoSurface(r - l, b - t)
            }
        }
        seekVideo.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(
                sb: android.widget.SeekBar, progress: Int, fromUser: Boolean
            ) {
            }

            override fun onStartTrackingTouch(sb: android.widget.SeekBar) {
                seeking = true
            }

            override fun onStopTrackingTouch(sb: android.widget.SeekBar) {
                seeking = false
                playbackService?.seekTo(sb.progress)
            }
        })
        pageSlide = PlayerPageSlide(viewPlayer, viewLyrics)
        (viewPlayer as SwipeFrameLayout).apply {
            isCurrentPage = { page == Page.PLAYER }
            allowSwipeAt = { y -> y < seekBar.top - dp(24f) }
            onDrag = pageSlide::drag
            onRelease = { commit ->
                if (commit) showPage(Page.LYRICS) else pageSlide.settle(toLyrics = false)
            }
        }
        (viewLyrics as SwipeFrameLayout).apply {
            isCurrentPage = { page == Page.LYRICS }
            swipeLeft = false
            onDrag = pageSlide::drag
            onRelease = { commit ->
                if (commit) showPage(Page.PLAYER) else pageSlide.settle(toLyrics = true)
            }
        }
        // 播放页上下滑切歌（1.33）：上滑下一首、下滑上一首（歌词页不启用），带过渡动画
        (viewPlayer as SwipeFrameLayout).onVerticalSwipe = { dir ->
            // 3.0.2：设置里可关掉「上下滑动切歌」—— 粉丝反馈很容易误触切到下一首
            if (!prefs.getBoolean("no_swipe_switch", false)) {
                swipeSwitchSong(up = dir > 0)
            }
        }

        miniPlayer = findViewById(R.id.miniPlayer)
        txtMiniTitle = findViewById(R.id.txtMiniTitle)
        btnMiniPlay = findViewById(R.id.btnMiniPlay)
        miniSeekBar = findViewById(R.id.miniSeekBar)

        // ---- 批量操作栏（2.15）----
        batchBar = findViewById(R.id.batchBar)
        txtBatchCount = findViewById(R.id.txtBatchCount)
        findViewById<Button>(R.id.btnBatchCancel).setOnClickListener { exitBatchMode() }
        findViewById<Button>(R.id.btnBatchAll).setOnClickListener {
            val a = batchAdapter() ?: return@setOnClickListener
            if (a.selectedCount() == a.itemCount) a.clearSelection() else a.selectAll()
        }
        findViewById<Button>(R.id.btnBatchDelete).setOnClickListener { confirmBatchDelete() }
        // 3.0.6：批量加进自建歌单（粉丝反馈「只能单首添加很麻烦，不能批量」）
        findViewById<Button>(R.id.btnBatchAddTo).setOnClickListener { showBatchAddToPlaylist() }

        recyclerDiscover = findViewById(R.id.recyclerDiscover)
        searchEntry = findViewById(R.id.searchEntry)
        segPlaylists = findViewById(R.id.segPlaylists)
        segArtists = findViewById(R.id.segArtists)
        recyclerPlaylists = findViewById(R.id.recyclerPlaylists)
        recyclerArtists = findViewById(R.id.recyclerArtists)
        txtLibrarySubtitle = findViewById(R.id.txtLibrarySubtitle)

        txtPlaylistTitle = findViewById(R.id.txtPlaylistTitle)
        recyclerSongs = findViewById(R.id.recyclerSongs)

        etSearch = findViewById(R.id.etSearch)
        txtSearchHint = findViewById(R.id.txtSearchHint)
        recyclerSearch = findViewById(R.id.recyclerSearch)

        txtPlayerTitle = findViewById(R.id.txtPlayerTitle)
        txtPlayerFolder = findViewById(R.id.txtPlayerFolder)
        imgCd = findViewById(R.id.imgCd)
        imgCd.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // 使用封面容器实际尺寸（全部为 px），避免 dp/px 混算和小屏溢出。
            // 3.0.6：去掉原来的 dp(320f) 硬上限 —— 粉丝反馈「移除导航栏后能把封面显示面积
            // 顺便扩大就更好了」，而播放页已经隐藏底部导航，纵向上多出来的空间本该给封面。
            // 改为按容器短边取值（本来就不会溢出容器），只保留一个防超大屏的宽松上限。
            val coverArea = imgCd.parent as View
            val side = minOf(dp(460f), coverArea.width, coverArea.height).coerceAtLeast(0)
            val params = imgCd.layoutParams
            if (side > 0 && (params.width != side || params.height != side)) {
                params.width = side
                params.height = side
                imgCd.layoutParams = params
            }
        }
        txtPlayerTitle.setOnLongClickListener {
            playbackService?.currentSongSafe()?.let { showSongMenu(it) }
            true
        }
        imgCd.setOnLongClickListener {
            showCoverZoom()
            true
        }
        imgCd.setOnClickListener {
            if (playerImmersed) exitImmersion() else scheduleImmersion()
        }
        // 播放页任意点击：沉浸时恢复，平时重置沉浸计时
        viewPlayer.setOnClickListener {
            if (playerImmersed) exitImmersion() else scheduleImmersion()
        }
        txtNowLyric = findViewById(R.id.txtNowLyric)
        seekBar = findViewById(R.id.seekBar)
        txtTime = findViewById(R.id.txtTime)
        txtTimeTotal = findViewById(R.id.txtTimeTotal)
        btnPlayPlayer = findViewById(R.id.btnPlayPlayer)
        recyclerLyricFull = findViewById(R.id.recyclerLyricFull)
        btnTranslate = findViewById(R.id.btnTranslate)
        txtLyricsTitle = findViewById(R.id.txtLyricsTitle)
        findViewById<TextView>(R.id.lyricOrigin).setOnClickListener {
            showLyricLinks()
        }
        lyricsEmpty = findViewById(R.id.lyricsEmpty)

        // ---- 发现页 ----
        // 主推荐占第 0 项，下面的列表从第 1 项开始。
        discoverAdapter = DiscoverAdapter { pos ->
            val idx = pos + 1
            if (discoverSongs.isNotEmpty() && idx in discoverSongs.indices) {
                playSong(discoverSongs, idx)
            }
        }
        // 3.0：改为单列线性列表——概念图里「更多随机推荐」是横条卡（圆形封面 + 双行文字），
        // 不是方格；此前用 GridLayoutManager(this, 2) 与预览图不符。
        recyclerDiscover.layoutManager = LinearLayoutManager(this)
        recyclerDiscover.adapter = discoverAdapter
        // 最多七条次推荐，与主卡共用一个滚动区。按实际偏移缩放，不改测量高度。
        val scroll = findViewById<View>(R.id.discoverScroll)
        val primary = findViewById<View>(R.id.discoverPrimary)
        val frame = findViewById<View>(R.id.discoverCoverFrame)
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            if (frame.height > 0) {
                val scale = (1f - (y - primary.top).toFloat() / frame.height).coerceIn(0.35f, 1f)
                frame.pivotX = frame.width / 2f
                frame.pivotY = frame.height.toFloat()
                frame.scaleX = scale
                frame.scaleY = scale
            }
        }
        findViewById<Button>(R.id.btnRefreshDiscover).setOnClickListener { loadDiscover() }

        // ---- 音乐库页：歌单展示（默认网格大图标，设置里可切树形目录）----
        // 3.0.5：空库时的首次引导（音乐库页那块空白区域）
        findViewById<Button>(R.id.btnEmptyScan).setOnClickListener { startScanAll() }
        findViewById<Button>(R.id.btnEmptyAddFolder).setOnClickListener {
            treePicker.launch(null)
        }

        updatePlaylistSortButtons()
        findViewById<TextView>(R.id.btnPlaylistSort).setOnClickListener {
            showPlaylistSortDialog()
        }
        findViewById<TextView>(R.id.btnSortInline).setOnClickListener {
            showPlaylistSortDialog()
        }
        gridAdapter = PlaylistGridAdapter(
            // 3.1.2：点击取**适配器里显示的那一项**，不再重算一遍 playlistList()。
            // 重算会让「显示时的排序」与「点击时的排序」成为两次独立计算 ——
            // 拼音转写器后台预热刚完成时两次结果不同，于是点 A 打开 B（刷新即恢复）。
            { pos -> gridAdapter.itemAt(pos)?.let { openPlaylist(it) } },
            { pos -> gridAdapter.itemAt(pos)?.let { showPlaylistCoverMenu(it.name, virtual = pos == 0) } }
        )
        // 3.0：按住卡片左上角的≡把手才开始拖拽（长按留给「设置封面」菜单，两个手势不抢）
        gridAdapter.onStartDrag = { holder -> playlistGridTouchHelper.startDrag(holder) }
        treeAdapter = FolderTreeAdapter(
            { node -> openTreeFolder(node) },
            { pl -> openPlaylist(pl) },
            { node -> showTreeNodeMenu(node) }
        )
        txtTreePath = findViewById(R.id.txtTreePath)
        txtTreePath.setOnClickListener { backTree() }
        recyclerPlaylists.layoutManager = GridLayoutManager(this, playlistColumns())
        recyclerPlaylists.adapter = gridAdapter
        // 3.0.2.1：列数 / 列间距 / 封面高度统一交给 applyPlaylistGridDensity()（设置改了要能重建）
        applyPlaylistGridDensity()
        applyLibLayout()
        applyLibraryHeader()
        applyLibrarySegRow()

        // ---- 音乐库页：歌手 ----
        artistAdapter = ArtistAdapter { pos -> openArtistSongs(pos) }
        recyclerArtists.layoutManager = LinearLayoutManager(this)
        recyclerArtists.adapter = artistAdapter

        segPlaylists.setOnClickListener { showSegment(true) }
        segArtists.setOnClickListener { showSegment(false) }
        searchEntry.setOnClickListener { showSearchPage() }
        // 3.0：发现页的搜索入口与音乐库页走同一个搜索页（同一套结果页，不重复实现）
        findViewById<android.widget.EditText>(R.id.searchEntryDiscover)
            .setOnClickListener { showSearchPage() }

        // ---- 歌单/歌曲列表 ----
        songAdapter = SongAdapter(
            hasLyric = { song ->
                library?.let { LibraryScanner.findLyric(song, it.lyrics) != null } ?: false
            },
            onClick = { pos ->
                if (currentSongs.isNotEmpty()) {
                    playSong(currentSongs, pos)
                }
            },
            // 2.14：长按 = 菜单（删除/收藏/加歌单/封面）。原来长按是拖拽排序，
            // 加删除后两者会抢同一个手势，所以拖拽改由右侧≡把手发起（见下）。
            onLongClick = { song -> showSongMenu(song) }
        )
        // 把手按下 → 交给 ItemTouchHelper 开始拖拽（2.14）
        songAdapter.onStartDrag = { holder -> playlistTouchHelper.startDrag(holder) }
        recyclerSongs.layoutManager = LinearLayoutManager(this)
        recyclerSongs.adapter = songAdapter
        playlistTouchHelper.attachToRecyclerView(recyclerSongs)

        // ---- 全屏歌词 ----
        lyricAdapter = LyricAdapter({ pos -> onLyricClick(pos) }, { pos -> showLyricLineMenu(pos) })
        // 3.0.2：歌词全屏的进入 / 退出按钮
        findViewById<Button>(R.id.btnLyricsFullscreen).setOnClickListener {
            setLyricsFullscreen(true)
        }
        findViewById<Button>(R.id.btnLyricsExitFull).setOnClickListener {
            setLyricsFullscreen(false)
        }
        recyclerLyricFull.layoutManager = LinearLayoutManager(this)
        recyclerLyricFull.adapter = lyricAdapter
        // 用户手动滑动时记录时间（自动回位冷却；按下与移动都刷新，松手后才开始计 5 秒）
        recyclerLyricFull.setOnTouchListener { _, ev ->
            when (ev.action) {
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_MOVE ->
                    lastLyricUserScroll = System.currentTimeMillis()
            }
            false
        }

        // ---- 搜索 ----
        searchAdapter = SearchAdapter(
            hasLyric = { song ->
                library?.let { LibraryScanner.findLyric(song, it.lyrics) != null } ?: false
            },
            onPlaylistClick = { pos ->
                searchPlaylists.getOrNull(pos)?.let { openPlaylist(it) }
            },
            onSongClick = { pos ->
                if (searchSongs.isNotEmpty() && pos in searchSongs.indices) {
                    playSong(searchSongs, pos)
                }
            },
            // 2.14：搜索结果里也能长按删歌（与其它列表一致）
            onSongLongClick = { song -> showSongMenu(song) }
        )
        recyclerSearch.layoutManager = LinearLayoutManager(this)
        recyclerSearch.adapter = searchAdapter

        favoritesAdapter = SongAdapter(
            hasLyric = { s ->
                library?.let { LibraryScanner.findLyric(s, it.lyrics) != null } ?: false
            },
            onClick = { pos -> playSong(favoriteSongs, pos) },
            onLongClick = { showSongMenu(it) }
        )
        recyclerFavorites.layoutManager = LinearLayoutManager(this)
        recyclerFavorites.adapter = favoritesAdapter

        // ---- 歌单列表页（2.14）----
        playlistsPageAdapter = PlaylistGridAdapter(
            folderGrid = false,
            onClick = { pos ->
                val item = playlistsPageItems.getOrNull(pos) ?: return@PlaylistGridAdapter
                // 第一项「收藏」走原有收藏页；其余是自建歌单，进歌单详情
                if (item.name == favoritesEntryName) openFavorites() else openCustomPlaylist(item.name)
            },
            onLongClick = { pos ->
                val item = playlistsPageItems.getOrNull(pos) ?: return@PlaylistGridAdapter
                if (item.name == favoritesEntryName) {
                    // 收藏是固定项，不支持改名/删除（删了收藏页就没入口了）
                    showPlaylistCoverMenu(item.name)
                } else {
                    showCustomPlaylistMenu(item.name)
                }
            }
        )
        recyclerPlaylistsPage.layoutManager = GridLayoutManager(this, playlistColumns())
        recyclerPlaylistsPage.adapter = playlistsPageAdapter
        // 3.0.6：歌单页也支持拖动排序（粉丝反馈「歌单页面也加一个拖动排序」）。
        // 与音乐库页同一套手势约定：从≡把手起手，长按仍归菜单。
        //
        // ⚠️ 3.1.4 修：这一行原先漏了 —— 把手能显示、但按下去对不上任何回调，
        // 而本 helper 又设了 isLongPressDragEnabled=false（长按留给菜单），
        // 于是歌单页**两个拖拽入口都不通**，表现为「完全拖不动」。
        // 音乐库页（gridAdapter）有对应接线，所以那边正常 —— 正是粉丝描述的差异。
        playlistsPageAdapter.onStartDrag = { holder -> pageGridTouchHelper.startDrag(holder) }
        pageGridTouchHelper.attachToRecyclerView(recyclerPlaylistsPage)
        // 3.0.2.1：列数 / 间距 / 封面高度由 applyPlaylistGridDensity() 统一管
        applyPlaylistGridDensity()
        findViewById<Button>(R.id.btnNewPlaylist).setOnClickListener { showCreatePlaylistDialog() }

        // ---- 底部导航 ----

        // ---- 播放页控制 ----
        // 与系统返回键共用进入播放页前的浏览位置。
        findViewById<Button>(R.id.btnBackSongs).setOnClickListener { backFromPlayerPage() }
        findViewById<Button>(R.id.btnLyrics).setOnClickListener { showPage(Page.LYRICS) }
        playerToolView(TOOL_QUEUE)?.setOnClickListener { showQueueDialog() }
        playerToolView(TOOL_LYRICS)?.setOnClickListener { showPage(Page.LYRICS) }
        // 3.0.3：左右声道反转（显隐由「设置 → 主题 → 播放页工具」控制）
        playerToolView(TOOL_CHANNEL_FLIP)?.setOnClickListener {
            playbackService?.toggleChannelFlipSafe()
        }
        // 3.0.7：桌面歌词开关（粉丝：希望能直接在播放页点，不用翻设置）
        playerToolView(TOOL_DESKTOP_LYRICS)?.setOnClickListener {
            val on = !prefs.getBoolean(KEY_DESKTOP_ON, false)
            // setDesktopLyrics 自己会写 prefs、并在无悬浮窗权限时给出引导
            playbackService?.setDesktopLyrics(on)
            // 没有服务（尚未播放）时也能记账，下次起播由服务读取
            if (playbackService == null) {
                prefs.edit().putBoolean(KEY_DESKTOP_ON, on).apply()
            }
            applyDesktopLyricsButton()
        }
        applyPlayerTools()
        playerToolView(TOOL_PLAY_MODE)?.setOnClickListener {
            val mode = playbackService?.cyclePlayMode() ?: 0
            updatePlayModeButton(mode)
            toast(
                when (mode) {
                    MediaPlaybackService.MODE_SHUFFLE -> getString(R.string.play_mode_shuffle)
                    MediaPlaybackService.MODE_REPEAT_ONE -> getString(R.string.play_mode_repeat_one)
                    MediaPlaybackService.MODE_SEQUENCE_STOP -> getString(R.string.play_mode_sequence_stop)
                    MediaPlaybackService.MODE_SINGLE_STOP -> getString(R.string.play_mode_single_stop)
                    else -> getString(R.string.play_mode_sequence)
                }
            )
        }
        updatePlayModeButton(playbackService?.getPlayMode() ?: 0)
        // 歌词页与系统返回键共用逐级 / 直跳设置。
        findViewById<Button>(R.id.btnBackLyrics).setOnClickListener { backFromLyricsPage() }
        findViewById<Button>(R.id.btnGenLyric).setOnClickListener {
            // 为当前播放的歌生成歌词（需已下载识别模型；自动检测台本提升准确率）
            startAsrForCurrentSong()
        }
        // 歌词整体校准（2.2）：整体 ±0.1s / ±0.3s 偏移，写回歌词文件
        findViewById<Button>(R.id.btnLyricOffset).setOnClickListener {
            showLyricOffsetDialog()
        }
        findViewById<Button>(R.id.btnTranslate).setOnClickListener {
            translateCurrentLyric()
        }
        // 长按翻译按钮：导出歌词 / 删除翻译（3.0.8 起改成菜单，原先直接删除）
        findViewById<Button>(R.id.btnTranslate).setOnLongClickListener {
            showTranslationMenu()
            true
        }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener {
            playbackService?.playPrev()
        }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener {
            playbackService?.playNext()
        }
        playerToolView(TOOL_TIMER)?.setOnClickListener {
            showSleepDialog()
        }
        // ---- 快进退 / 倍速（1.25）----
        btnSeekBack = findViewById(R.id.btnSeekBack)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnSeekForward = findViewById(R.id.btnSeekForward)
        btnSeekBack.setOnClickListener { seekRelative(-seekStepSeconds() * 1000) }
        btnSeekForward.setOnClickListener { seekRelative(seekStepSeconds() * 1000) }
        btnSpeed.setOnClickListener { cycleSpeed() }
        updateSeekButtons()
        btnPlayPlayer.setOnClickListener {
            playbackService?.togglePlay()
        }
        btnMiniPlay.setOnClickListener {
            playbackService?.togglePlay()
        }
        miniPlayer.setOnClickListener { showPage(Page.PLAYER) }
        txtNowLyric.setOnClickListener { showPage(Page.LYRICS) }

        // 应用保存的主题色
        applyAccent()
        // 应用保存的背景图
        applyPageBackground()

        // ---- 列表页返回 ----
        findViewById<Button>(R.id.btnBackLib).setOnClickListener { showPage(Page.LIBRARY) }
        // 3.0.6：歌单页顶栏的排序入口（粉丝：排序藏在设置里「交互不合理、反直觉」）
        findViewById<Button>(R.id.btnPlaylistSortSongs)
            .setOnClickListener { showPlaylistSortDialog() }
        // 3.0.6：歌单页「添加歌曲」入口（顶栏 + 空态里各一个）。
        // 起因：空歌单里没有任何歌可长按，而加歌只能靠长按单曲 → 死路。
        findViewById<Button>(R.id.btnPlaylistAdd)
            .setOnClickListener { showPickSongsForPlaylist() }
        findViewById<Button>(R.id.btnPlaylistEmptyAdd)
            .setOnClickListener { showPickSongsForPlaylist() }
        findViewById<Button>(R.id.btnBackSearch).setOnClickListener { showPage(Page.LIBRARY) }
        // 2.15：收藏页返回 → 回歌单页（它是子页）。有「返回键级数」开关时走统一分支。
        findViewById<Button>(R.id.btnBackFav).setOnClickListener { leaveFavorites() }

        // ---- 设置 ----
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            showSettingsDialog()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    // 拖动中只预览时间，不实时 seek（高频 seek 导致解码卡顿，松手才跳转）
                    updateTime(progress)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                seeking = true
                cancelImmersion() // 按住进度条期间不进入沉浸（否则进度条被隐藏）
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                seeking = false
                playbackService?.seekTo(sb.progress)
                scheduleImmersion()
            }
        })

        miniSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {}

            override fun onStartTrackingTouch(sb: SeekBar) {
                seeking = true
                cancelImmersion()
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                seeking = false
                playbackService?.seekTo(sb.progress)
                scheduleImmersion()
            }
        })

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) {
                doSearch(s?.toString() ?: "")
            }
        })

        buildNavTabs()
        selectModule(defaultModule())
        applyAppearance()
        applyBottomDock()
        stage("buildUi")

        // 恢复上次选择的文件夹（多文件夹 KEY_TREES；savedTreeUris 兼容旧单文件夹 KEY_TREE。
        // 注意不能直接读 KEY_TREE——addTreeUri 写入 KEY_TREES 后会清掉它，读旧 key 会漏掉全部恢复）
        val roots = savedTreeUris()
        stage("readRoots")
        if (roots.isNotEmpty()) {
            if (roots.all { hasPersistRead(it) }) {
                if (prefs.getBoolean(KEY_AUTO_SCAN, false)) {
                    loadCachedLibrary { scanLibrary(silent = fullLibrary != null) }
                } else {
                    loadCachedLibrary()
                }
            } else {
                toast(getString(R.string.choose_folder_again))
            }
        }
        stage("onCreate-end")
    }

    override fun onStart() {
        super.onStart()
        bindService(
            Intent(this, MediaPlaybackService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    /**
     * 回到前台（3.1.5）。
     *
     * 弱志实测：「播放页切回桌面，过一会儿再切回来，会出现悬浮图标（本来不该有的），
     * 且会与原本的播放页图标位置冲突」。
     *
     * 根因是底部导航的显隐判定散在两处（[showPage] 有、[exitImmersion] 没有），
     * 且沉浸的淡出回调在后台不保证执行。虽然各处已经收口到
     * [syncBottomNavVisibility]，这里再加一道**回前台纠偏**：
     * 只要窗口重新可见，就按当前页面重新对一次状态。
     *
     * 为什么不在 onResume 里做更重的事情：这里跑在上一帧之后、首帧可见之前，
     * 任何 IO 都会变成能看见的卡顿。所以只做「纯内存状态对齐」这一件事。
     */
    override fun onResume() {
        super.onResume()
        if (!::bottomNav.isInitialized) return
        // 导航显隐 / 透明度对齐（防止沉浸期间被置成 VISIBLE+alpha=0 的残留）
        syncBottomNavVisibility()
        // 玻璃循环如果因为切后台或改设置停过，这里重新挂上；
        // 不停掉的话 Choreographer 在后台不派发，回前台会自动续上。
        if (glassDockEnabled() && floatDockEnabled()) {
            forceGlassRecapture()
            startGlassRefresh()
        }
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            playbackService?.setListener(null)
            unbindService(serviceConnection)
            bound = false
            playbackService = null
        }
    }

    override fun onDestroy() {
        updateQueueDialog?.invoke(null)
        translationManager.close()
        if (::pageSlide.isInitialized) pageSlide.reset()
        super.onDestroy()
        cancelImmersion()
        // 3.1：玻璃刷新循环持有 Handler，不放会一直重绘并泄漏 Activity
        stopGlassRefresh()
        cdAnimator?.cancel()
        cdAnimator = null
    }

    // ---------- 页面与导航 ----------

    // ---------- 导航（用户自定义：增删/排序/默认页） ----------
    private fun highlightModule(module: String) {
        currentModule = module
        val accent = ThemeManager.accent(this)
        navTabs.forEach { (m, v) ->
            v.setTextColor(if (m == module) accent else getColor(R.color.text_hint))
            v.typeface = if (m == module) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            v.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
                if (m == module) accent else getColor(R.color.text_hint)
            )
        }
    }

    private fun selectModule(module: String) {
        highlightModule(module)
        when (module) {
            MODULE_DISCOVER -> showPage(Page.DISCOVER)
            MODULE_LIBRARY -> { showPage(Page.LIBRARY); showSegment(true) }
            MODULE_ARTISTS -> { showPage(Page.LIBRARY); showSegment(false) }
            MODULE_FAVORITES -> openPlaylistsPage()
            MODULE_VIDEO -> openVideoList()
            else -> showPage(Page.LIBRARY)
        }
    }

    /** 按配置重建底部导航 tab。 */
    private fun buildNavTabs() {
        bottomNav.removeAllViews()
        navTabs.clear()
        navModules().forEach { m ->
            val tv = android.widget.TextView(this).apply {
                text = getString(navLabel(m))
                gravity = android.view.Gravity.CENTER
                setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
                textSize = 11f
                minHeight = dp(56f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                val icon = when (m) {
                    // 2.16：统一为专用导航图标（原先借用 ic_refresh / ic_queue 等，
                    // 尺寸与语义都不一致：ic_refresh 还是 20dp 且 fillColor 是硬编码白）
                    MODULE_DISCOVER -> R.drawable.ic_nav_discover
                    MODULE_LIBRARY -> R.drawable.ic_nav_library
                    MODULE_ARTISTS -> R.drawable.ic_nav_artists
                    MODULE_VIDEO -> R.drawable.ic_nav_videos
                    else -> R.drawable.ic_nav_playlists
                }
                setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
                compoundDrawablePadding = dp(4f)
                // 3.1：原先是 android.R.drawable.list_selector_background，
                // 它的按下态在部分 ROM 上是琥珀黄色块，按一下导航就闪黄（弱志反馈难看）。
                // 换成跟随主题色的 ripple，见 nav_tab_ripple.xml 的说明。
                background = getDrawable(R.drawable.nav_tab_ripple)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener { selectModule(m) }
            }
            navTabs[m] = tv
            bottomNav.addView(tv)
        }
    }

    private fun navModules(): List<String> {
        // 2.0 迁移：老用户已保存的自定义导航补上新模块「视频」（仅一次）
        if (!prefs.getBoolean(KEY_NAV_MIGRATED_20, false)) {
            prefs.edit().putBoolean(KEY_NAV_MIGRATED_20, true).apply()
            val saved = prefs.getString(KEY_NAV_TABS, null)
            if (saved != null && !saved.contains(MODULE_VIDEO)) {
                prefs.edit().putString(KEY_NAV_TABS, "$saved,$MODULE_VIDEO").apply()
            }
        }
        // 3.0 迁移：把老用户已保存导航里的「歌手」摘掉（仅一次）。
        // 歌手的入口已挪到音乐库页上方的分段控件；底部再留一个是重复。
        // ⚠️ 必须主动改写保存值，而不是只靠下面的 filter —— 不然后续任何一次
        // 导航设置弹窗按 order 写回时，artists 会"复活"到配置里（虽然不显示，但语义混乱）。
        if (!prefs.getBoolean(KEY_NAV_MIGRATED_30, false)) {
            prefs.edit().putBoolean(KEY_NAV_MIGRATED_30, true).apply()
            val saved = prefs.getString(KEY_NAV_TABS, null)
            if (saved != null && saved.contains(MODULE_ARTISTS)) {
                val cleaned = saved.split(",").filter { it != MODULE_ARTISTS }
                prefs.edit().putString(KEY_NAV_TABS, cleaned.joinToString(",")).apply()
            }
            // 默认启动页若正是被摘掉的「歌手」，改回第一个可用项，避免启动落到空页
            if (prefs.getString(KEY_NAV_DEFAULT, null) == MODULE_ARTISTS) {
                prefs.edit().putString(KEY_NAV_DEFAULT, MODULE_DISCOVER).apply()
            }
        }
        return (prefs.getString(KEY_NAV_TABS, DEFAULT_NAV)?.split(",") ?: emptyList())
            .filter { it in ALL_MODULES }.ifEmpty { ALL_MODULES }
    }

    private fun defaultModule(): String {
        val d = prefs.getString(KEY_NAV_DEFAULT, null)
        val list = navModules()
        return if (d != null && list.contains(d)) d else list.first()
    }

    private fun navLabel(module: String): Int = when (module) {
        MODULE_DISCOVER -> R.string.tab_discover
        MODULE_LIBRARY -> R.string.tab_library
        MODULE_ARTISTS -> R.string.nav_artists
        MODULE_VIDEO -> R.string.tab_video
        // 2.14：这个入口从「收藏」升级为「歌单」页（收藏变成里面的固定第一项）。
        // MODULE_FAVORITES 这个 key 值**保持不动**，老用户保存的导航配置才继续有效。
        else -> R.string.nav_playlists
    }

    /** 导航栏设置弹窗：开关显示、上下移动排序、默认启动页。 */
    private fun showNavDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
        }
        val order = navModules().toMutableList()
        var def = defaultModule()

        fun persist() {
            if (order.isEmpty()) order.add(MODULE_LIBRARY)
            prefs.edit().putString(KEY_NAV_TABS, order.joinToString(",")).apply()
            prefs.edit().putString(KEY_NAV_DEFAULT, def).apply()
            buildNavTabs()
            selectModule(if (navTabs.containsKey(currentModule)) currentModule else navTabs.keys.first())
        }

        fun render() {
            box.removeAllViews()
            ALL_MODULES.forEach { m ->
                val visible = order.contains(m)
                val row = android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                row.addView(android.widget.TextView(this@MainActivity).apply {
                    text = getString(navLabel(m))
                    textSize = 15f
                    setTextColor(getColor(if (visible) R.color.text_primary else R.color.text_hint))
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                if (m == def) {
                    row.addView(android.widget.TextView(this@MainActivity).apply {
                        text = getString(R.string.nav_default_mark)
                        textSize = 11f
                        setTextColor(getColor(R.color.accent))
                    })
                }
                if (visible) {
                    val idx = order.indexOf(m)
                    if (idx > 0) {
                        row.addView(android.widget.Button(this@MainActivity).apply {
                            text = getString(R.string.nav_move_up)
                            setOnClickListener {
                                val j = order.indexOf(m)
                                order.removeAt(j); order.add(j - 1, m)
                                persist(); render()
                            }
                        })
                    }
                    if (idx < order.size - 1) {
                        row.addView(android.widget.Button(this@MainActivity).apply {
                            text = getString(R.string.nav_move_down)
                            setOnClickListener {
                                val j = order.indexOf(m)
                                order.removeAt(j); order.add(j + 1, m)
                                persist(); render()
                            }
                        })
                    }
                }
                row.addView(android.widget.Switch(this@MainActivity).apply {
                    isChecked = visible
                    setOnCheckedChangeListener { _, checked ->
                        if (checked && !order.contains(m)) {
                            order.add(m)
                        } else if (!checked && order.contains(m)) {
                            order.remove(m)
                            if (def == m) def = order.firstOrNull() ?: m
                        }
                        persist(); render()
                    }
                })
                box.addView(row)
            }
            // 默认启动页
            box.addView(android.widget.TextView(this@MainActivity).apply {
                text = getString(R.string.nav_default_page)
                textSize = 16f
                setTextColor(getColor(R.color.text_primary))
                setPadding(0, dp(14f), 0, dp(10f))
                setOnClickListener {
                    val opts = order.map { getString(navLabel(it)) }.toTypedArray()
                    AccentDialogBuilder(this@MainActivity)
                        .setTitle(R.string.nav_default_page)
                        .setItems(opts) { d, which ->
                            def = order[which]
                            persist(); render()
                            d.dismiss()
                        }
                        .show()
                }
            })
        }
        render()
        AccentDialogBuilder(this)
            .setTitle(R.string.nav_title)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 应用主题色：进度条、播放按钮、tab、列表/歌词高亮、全局蓝色按钮。 */
    private fun applyAccent() {
        val a = ThemeManager.accent(this)
        val list = android.content.res.ColorStateList.valueOf(a)
        // 1.30：进度条独立配色，未设置时跟随主题色
        val sb = prefs.getInt(KEY_SEEKBAR_COLOR, SB_DEFAULT)
        val sbList = android.content.res.ColorStateList.valueOf(if (sb == SB_DEFAULT) a else sb)
        seekBar.progressTintList = sbList
        seekBar.thumbTintList = sbList
        miniSeekBar.progressTintList = sbList
        miniSeekBar.thumbTintList = sbList
        seekVideo.progressTintList = sbList
        seekVideo.thumbTintList = sbList
        // 播放键图标保持白色（背景由全局遍历 tint，图标 tint 会与背景同色消失）
        // CD 圆形底（bg_play_circle）与全局按钮跟随主题色
        imgCd.backgroundTintList = null
        txtNowLyric.setTextColor(a)
        tintAccentViews(findViewById<View>(android.R.id.content), list)
        selectModule(currentModule)
        songAdapter.notifyDataSetChanged()
        lyricAdapter.notifyDataSetChanged()
        discoverAdapter.notifyDataSetChanged()
        refreshLibGrid()
        artistAdapter.notifyDataSetChanged()
    }

    /** 递归遍历：Button 的文字、勾选框 / 开关的选中色统一 tint 为主题色。 */
    private fun tintAccentViews(view: View, list: android.content.res.ColorStateList) {
        if (view is android.widget.CheckBox) {
            // ⚠️ 必须放在 `is Button` **之前**：CheckBox 就是 Button 的子类
            // （CompoundButton extends Button），写在后面永远进不来 —— 真机上正是因此
            // 「文字被染成主题色、对勾却还是系统默认蓝」（弱志 3.0.1 复测截图）。
            view.buttonTintList = list
            view.setTextColor(list) // 文字也跟随主题色，与既有观感一致
        } else if (view is android.widget.Switch) {
            view.buttonTintList = list
            view.thumbTintList = list
            view.trackTintList = list
        } else if (view is androidx.appcompat.widget.SwitchCompat) {
            view.buttonTintList = list
            view.thumbTintList = list
            view.trackTintList = list
        } else if (view is Button) {
            view.backgroundTintList = null
            view.setTextColor(list)
        } else if (view is ImageButton && view.id == R.id.btnPlayPlayer) {
            view.backgroundTintList = list
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                tintAccentViews(view.getChildAt(i), list)
            }
        }
    }

    /** 弹窗的「确定 / 取消 / 中立」按钮文字跟随主题色（没有的按钮返回 null，忽略）。 */
    private fun tintDialogButtons(d: AlertDialog) {
        val list = android.content.res.ColorStateList.valueOf(ThemeManager.accent(this))
        for (which in intArrayOf(
            AlertDialog.BUTTON_POSITIVE,
            AlertDialog.BUTTON_NEGATIVE,
            AlertDialog.BUTTON_NEUTRAL
        )) {
            try {
                d.getButton(which)?.setTextColor(list)
            } catch (e: Exception) {
                // 该弹窗没有这个按钮 → 忽略，绝不影响弹窗本身
            }
        }
    }

    /**
     * 弹窗按钮跟随主题色的 Builder：工程里所有弹窗都用它构造。
     *
     * 为什么要在 [show] 里补一刀：AlertDialog 的按钮在**独立窗口**里，
     * `tintAccentViews(android.R.id.content)` 那趟递归遍历不到它们；而按钮颜色取自主题的
     * `colorAccent` —— 静态资源（`@color/accent` 恒为默认靛蓝），用户自选的主题色是运行时值，
     * 所以不补就永远是系统默认色（粉丝反馈：主题色换成绿色后，「取消 / 确定」还是蓝的）。
     *
     * ⚠️ **两条路都要覆盖**：多数弹窗是 `Builder(...).show()`；但**设置弹窗**这类是
     * `Builder(...).create()` 之后再 `dialog.show()` —— 那走的是 `AlertDialog.show()`，
     * 根本不经过覆写的 [show]，所以 [create] 里也得挂一次
     * （`setOnShowListener` 在 `AlertDialog` 实例上有，`AlertDialog.Builder` 上没有）。
     */
    private inner class AccentDialogBuilder(context: android.content.Context) :
        AlertDialog.Builder(context) {
        override fun create(): AlertDialog {
            val d = super.create()
            hookDialogCorners(d)
            return d
        }

        override fun show(): AlertDialog {
            val d = super.show()
            // show() 内部已经走过 onCreate，面板这时才存在
            applyDialogCorners(d)
            tintDialogButtons(d)
            return d
        }
    }

    /**
     * 把圆角逻辑挂到弹窗的 **onShow** 上。
     *
     * ## 为什么必须挂在 onShow，而不是 create/show 之后
     *
     * 这是连续几版都没修成的真正原因，值得写清楚：
     *
     * `AlertDialog.Builder.create()` 只是 `new AlertDialog(...)` + 把 builder 的
     * 参数塞进去，**不会走 `Dialog.onCreate()`**；面板（`parentPanel`）是在
     * `Dialog.show()` → `onCreate()` → `installContent()` 里才被 inflate 出来的。
     *
     * 而本工程所有弹窗的调用方式是：
     * ```
     * settingsDialog = AccentDialogBuilder(this)...create()
     * settingsDialog?.show()        // 调的是 AlertDialog 实例，不是 Builder
     * ```
     * 也就是 **Builder 的 `show()` 重写从来没被调用过**。于是：
     * - `create()` 里调 `applyDialogCorners()` → 面板还不存在 → `panel == null` → 静默 return；
     * - Builder 的 `show()` 重写不执行 → 那次也没跑。
     *
     * 结果就是「代码明明写了，界面上什么都没变」，而且失败得毫无声息 ——
     * 截图里那圈 AppCompat 默认的 16dp 白底直角就是证据。
     *
     * `setOnShowListener` 在 `onCreate()` 之后、首次绘制之前触发，正是面板
     * 已 inflate、还没上屏的时机，改背景能立刻反映到这一帧。
     */
    private fun hookDialogCorners(d: AlertDialog) {
        d.setOnShowListener {
            applyDialogCorners(d)
            tintDialogButtons(d)
        }
    }

    /**
     * 给弹窗画上圆角（3.1）。
     *
     * 三层保障，任一层成立就能出圆角：
     * 1. **窗口背景**（`bg_dialog_window`）：自带 24dp 圆角 + 12dp inset。
     *    它不依赖任何 View，只要设置成功就一定有圆角。
     * 2. **面板背景**（`bg_dialog_panel`）：面板自身再画一层圆角底，
     *    避免它默认的实心白盖住窗口圆角。
     * 3. **outline 裁切**：让面板内容（标题、列表）被裁在圆角内。
     *
     * inset 是必需的：Dialog 窗口按面板 `wrap_content` 定尺寸，背景若不占地方，
     * 窗口就正好等于面板大小，圆角紧贴窗口边界会被窗口自身裁掉 —— 看着还是直角。
     */
    private fun applyDialogCorners(d: AlertDialog) {
        try {
            d.window?.setBackgroundDrawable(
                androidx.core.content.ContextCompat.getDrawable(
                    this, R.drawable.bg_dialog_window
                )
            )
        } catch (e: Throwable) {
            PlaybackLog.log("dialog window bg failed: ${e.message}")
        }

        val panel = try {
            d.findViewById<View>(androidx.appcompat.R.id.parentPanel)
        } catch (e: Throwable) {
            null
        }
        // 实测日志：这一行就是为了避免「静默失败」再发生一次
        PlaybackLog.log("dialogCorner: panel=${panel != null}")
        if (panel == null) return

        try {
            val radius = dp(24f).toFloat()
            panel.setBackgroundResource(R.drawable.bg_dialog_panel)
            panel.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, radius)
                }
            }
            panel.clipToOutline = true
        } catch (e: Throwable) {
            // 圆角只是观感，失败绝不能影响弹窗本身可用
            PlaybackLog.log("dialog panel corner failed: ${e.message}")
        }
    }

    /** 当前生效的非当前歌词颜色（未自定义时取主题 text_normal）。 */
    private fun currentIdleColor(): Int {
        val saved = prefs.getInt(KEY_LYRIC_IDLE_COLOR, IDLE_DEFAULT)
        return if (saved == IDLE_DEFAULT) getColor(R.color.text_normal) else saved
    }

    /** 当前生效的播放中歌词颜色（未自定义时跟随主题色）。 */
    private fun currentCurColor(): Int {
        val saved = prefs.getInt(KEY_LYRIC_CUR_COLOR, CUR_DEFAULT)
        return if (saved == CUR_DEFAULT) ThemeManager.accent(this) else saved
    }

    /** 当前生效的进度条颜色（未自定义时跟随主题色）。 */
    private fun currentSeekColor(): Int {
        val saved = prefs.getInt(KEY_SEEKBAR_COLOR, SB_DEFAULT)
        return if (saved == SB_DEFAULT) ThemeManager.accent(this) else saved
    }

    /**
     * 通用色板网格弹窗（1.30 抽公共实现）：每行 3 个色块，
     * 点击回调 onPicked（保存/应用/关弹窗由调用方决定）。
     */
    private fun showColorGridDialog(titleRes: Int, colors: IntArray, onPicked: (Int) -> Unit) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val cell = (56 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        var row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        box.addView(row)
        for (i in colors.indices) {
            if (i > 0 && i % 3 == 0) {
                row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
                box.addView(row)
            }
            val v = TextView(this).apply {
                text = ""
                setBackgroundColor(colors[i])
                layoutParams = android.widget.LinearLayout.LayoutParams(cell, cell).apply {
                    marginEnd = (12 * resources.displayMetrics.density).toInt()
                    bottomMargin = (12 * resources.displayMetrics.density).toInt()
                }
            }
            row.addView(v)
        }
        val dialog = AccentDialogBuilder(this)
            .setTitle(getString(titleRes))
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .create()
        @Suppress("UsePropertyAccessSyntax")
        var idx = 0
        outer@ for (i in 0 until box.childCount) {
            val childRow = box.getChildAt(i) as android.widget.LinearLayout
            for (c in 0 until childRow.childCount) {
                val cellView = childRow.getChildAt(c)
                val color = colors[idx]
                idx++
                cellView.setOnClickListener {
                    onPicked(color)
                    dialog.dismiss()
                }
                if (idx >= colors.size) break@outer
            }
        }
        dialog.show()
    }

    /** 非当前歌词颜色选择弹窗。onPicked 供主题弹窗实时刷新圆点。 */
    private fun showLyricIdleColorDialog(onPicked: ((Int) -> Unit)? = null) {
        showColorGridDialog(R.string.lyric_idle_color_title, LYRIC_IDLE_COLORS) { color ->
            prefs.edit().putInt(KEY_LYRIC_IDLE_COLOR, color).apply()
            applyAppearance()
            onPicked?.invoke(color)
            toast(getString(R.string.lyric_idle_color_saved))
        }
    }

    /** 播放中歌词颜色选择弹窗：加宽色板，避免自定义背景下看不清（1.30）。 */
    private fun showLyricCurColorDialog(onPicked: ((Int) -> Unit)? = null) {
        showColorGridDialog(R.string.lyric_cur_color_title, PALETTE_12) { color ->
            prefs.edit().putInt(KEY_LYRIC_CUR_COLOR, color).apply()
            applyAppearance()
            onPicked?.invoke(color)
            toast(getString(R.string.lyric_cur_color_saved))
        }
    }

    /** 进度条颜色选择弹窗：12 色板，长按可恢复跟随主题色（1.30）。 */
    private fun showSeekbarColorDialog(onPicked: ((Int) -> Unit)? = null) {
        showColorGridDialog(R.string.seekbar_color_title, PALETTE_12) { color ->
            prefs.edit().putInt(KEY_SEEKBAR_COLOR, color).apply()
            applyAccent()
            onPicked?.invoke(color)
            toast(getString(R.string.seekbar_color_saved))
        }
    }

    /** 桌面歌词文字颜色选择弹窗：与非当前歌词色板同一套预设。onPicked 供设置弹窗刷新按钮态。 */
    private fun showDesktopLyricColorDialog(onPicked: ((Int) -> Unit)? = null) {
        showColorGridDialog(R.string.desktop_lyrics_color_title, LYRIC_IDLE_COLORS) { color ->
            prefs.edit().putInt(KEY_DESKTOP_COLOR, color).apply()
            playbackService?.refreshDesktopLyricsStyle()
            onPicked?.invoke(color)
            toast(getString(R.string.desktop_lyrics_color_saved))
        }
    }

    private fun showAccentDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val cell = (64 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        var row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        box.addView(row)
        val cur = ThemeManager.accent(this)
        for ((i, color) in ThemeManager.PRESETS.withIndex()) {
            if (i > 0 && i % 4 == 0) {
                val newRow = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                }
                box.addView(newRow)
                row = newRow
            }
            val v = View(this).apply {
                setBackgroundColor(color)
                layoutParams = android.widget.LinearLayout.LayoutParams(cell, cell).apply {
                    marginEnd = (12 * resources.displayMetrics.density).toInt()
                    bottomMargin = (12 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener {
                    ThemeManager.save(this@MainActivity, color)
                    applyAccent()
                    toast(getString(R.string.accent_saved))
                }
            }
            row.addView(v)
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.accent_title)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 播放页/歌词页背景统一刷新（2.12.1）。
     * 优先级：封面背景（开关开启且有当前封面）→ 用户自定义背景图 → 播放页封面主色渐变 → 纯色。
     * 注意必须在这里一次性定夺，否则歌词页刷自定义背景图时会把播放页的主色渐变冲掉。
     */
    private fun applyPageBackground() {
        val cover = if (coverBgEnabled()) currentCoverBmp else null
        val bgUri = BgManager.bgUri(this)
        if (cover != null) {
            // 两页各建一个 Drawable 实例：Drawable 的 bounds/state 是实例级的，
            // 共享同一实例在两个 View 上会互相踩（bitmap 本身仍是共享引用，不额外占内存）
            viewPlayer.background = BgManager.coverDrawable(cover)
            viewLyrics.background = BgManager.coverDrawable(cover)
        } else {
            BgManager.apply(viewPlayer, bgUri)
            BgManager.apply(viewLyrics, bgUri)
            // 未设置背景图时采用主题纯色，让封面而不是整屏渐变成为主视觉。
        }
        applyLyricTextOnCover(viewPlayer.background != null)
    }

    /** 封面背景开关（设置-主题）。 */
    private fun coverBgEnabled(): Boolean = prefs.getBoolean(KEY_COVER_BG, false)

    /**
     * 封面加载目标边长（2.12.1）。
     * CD 封面原本只要 400px，但同一张图现在要铺满整屏（1080p 上下），
     * 400px 放大会明显发糊。取屏幕长边并夹在 [COVER_LOAD_MIN, COVER_LOAD_MAX]：
     * 兼顾清晰度与内存（配合 CoverLoader 的 24MB LRU 上限）。
     */
    private fun coverLoadSize(): Int {
        val dm = resources.displayMetrics
        val longest = maxOf(dm.widthPixels, dm.heightPixels)
        return longest.coerceIn(COVER_LOAD_MIN, COVER_LOAD_MAX)
    }

    /**
     * 封面背景开启时把两页文字提亮（遮罩固定 70% 黑，文字必须始终浅色）；
     * 关闭时恢复主题色。播放页主色渐变背景已自带暗化，无需处理。
     */
    private fun applyLyricTextOnCover(onCover: Boolean) {
        val primary = if (onCover) getColor(R.color.cover_text_on_photo) else getColor(R.color.text_primary)
        val hint = if (onCover) getColor(R.color.cover_text_hint_on_photo) else getColor(R.color.text_hint)
        txtLyricsTitle.setTextColor(primary)
        findViewById<TextView>(R.id.lyricOrigin).setTextColor(primary)
        txtPlayerTitle.setTextColor(primary)
        txtPlayerFolder.setTextColor(hint)
        txtTime.setTextColor(primary)
        txtTimeTotal.setTextColor(primary)
        txtImmersiveLyric.setTextColor(primary)
        val iconTint = android.content.res.ColorStateList.valueOf(primary)
        for (id in listOf(R.id.btnPrev, R.id.btnNext, R.id.btnTimer, R.id.btnPlayMode,
            R.id.btnQueue, R.id.btnLyricsIcon, R.id.btnVideo, R.id.btnChannelFlip)) {
            // 3.0.7.1：这几项里除了前后切换，其余都能被用户在工具行面板里隐藏，
            // 隐藏后就不在视图树里了 —— 必须容忍 null，否则换主题/换背景即崩。
            findViewById<ImageButton>(id)?.imageTintList = iconTint
        }
        for (id in listOf(R.id.btnSeekBack, R.id.btnSpeed, R.id.btnSeekForward)) {
            findViewById<TextView>(id).setTextColor(hint)
        }
        // 译者行取色在适配器里，状态变了才重刷（避免每次刷背景都全量 notify）
        if (onCover != lastCoverTextState) {
            lastCoverTextState = onCover
            syncPlayerBars()
            applyAppearance()
        }
    }

    /** 背景图设置弹窗。 */
    private fun showBgDialog() {
        AccentDialogBuilder(this)
            .setTitle(R.string.bg_title)
            .setItems(
                arrayOf(getString(R.string.bg_set), getString(R.string.bg_clear))
            ) { _, which ->
                when (which) {
                    0 -> bgPicker.launch(arrayOf("image/*"))
                    1 -> {
                        BgManager.clearBg(this)
                        applyPageBackground()
                        toast(getString(R.string.bg_cleared))
                    }
                }
            }
            .show()
    }

    private fun syncPlayerBars() {
        val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        playerBars.update(page, lastCoverTextState, night)
    }

    private fun showPage(p: Page) {
        val from = page
        val switching = (from == Page.PLAYER && p == Page.LYRICS) ||
            (from == Page.LYRICS && p == Page.PLAYER)
        if ((p == Page.PLAYER || p == Page.LYRICS) && BottomNavRules.shouldShow(from)) {
            playerReturnPage = from
        }
        // 直接返回一级页也要同步高亮，不能重选模块（会重置音乐库分段）。
        val module = when (p) {
            Page.LIBRARY -> MODULE_LIBRARY
            Page.DISCOVER -> MODULE_DISCOVER
            Page.PLAYLISTS -> MODULE_FAVORITES
            Page.VIDEOS -> MODULE_VIDEO
            else -> currentModule
        }
        if (module != currentModule && module in navTabs) highlightModule(module)
        page = p
        syncPlayerBars()
        // 视频页沉浸全屏：隐藏系统栏，把画面区域让给视频，收窄四周留白（1.31 优化）
        if (p == Page.VIDEO) enterVideoImmersive() else exitVideoImmersive()
        if (p == Page.LYRICS) {
            // 进入歌词页直接定位到当前播放行（1.31）：
            // 清掉手动滑动冷却，否则刚滑过就切页会停在原处
            lastLyricUserScroll = 0
            scrollToLyric(currentLyricHighlight)
            // 2.16：进入歌词页时刷新空状态
            updateLyricsEmpty()
        }
        if (p == Page.PLAYER) {
            exitImmersion()
            scheduleImmersion()
        } else {
            cancelImmersion()
            exitImmersion()
        }
        // 切页时退出批量模式（2.15）：批量操作栏是覆盖层，不跟着页面走的话，
        // 切到别的页面它还在，点「删除」删的却是上一页的选择。
        if (batchPage != null && batchPage != p) exitBatchMode()
        val shows = listOf(
            viewDiscover to (p == Page.DISCOVER),
            viewLibrary to (p == Page.LIBRARY),
            viewPlaylist to (p == Page.PLAYLIST),
            viewSearch to (p == Page.SEARCH),
            viewPlayer to (p == Page.PLAYER),
            viewLyrics to (p == Page.LYRICS),
            viewFavorites to (p == Page.FAVORITES),
            viewPlaylistsPage to (p == Page.PLAYLISTS),
            viewVideos to (p == Page.VIDEOS),
            viewVideo to (p == Page.VIDEO)
        )
        if (switching) {
            pageSlide.settle(toLyrics = p == Page.LYRICS)
        } else {
            pageSlide.reset()
            for ((v, show) in shows) {
                if (show && v.visibility != View.VISIBLE) {
                    v.alpha = 0f
                    v.visibility = View.VISIBLE
                    v.animate().alpha(1f).setDuration(180).start()
                } else if (!show && v.visibility == View.VISIBLE) {
                    v.animate().cancel()
                    v.visibility = View.GONE
                }
            }
        }
        // 底部导航：视频页 / 播放页 / 歌词页都隐藏（它们各自是全屏内容）。
        //
        // ⚠️ 3.0.6 修：原先写的是「视频页隐藏；否则若不是播放页/歌词页才显示」——
        // 播放页落进了**两个分支都不走**的缝里，于是它保持上一页的状态：
        // 从音乐库点进播放页，底部导航还在（粉丝反馈「播放页有导航栏有点占地方」）。
        // 现在改成显式三档：全屏页隐藏、其它页显示，不留缝。
        //
        // ⚠️ 3.1.5：判定收进 [BottomNavRules]，因为 exitImmersion() 里另有一份
        // 无条件 `VISIBLE` 的写法，绕过了这里 —— 导致「播放页退出沉浸后底栏又冒出来」。
        syncBottomNavVisibility()
        // 底部迷你条显隐（与 onSongChanged 共用同一个判定，避免两处副本走样）
        updateMiniPlayerVisibility()
    }

    /**
     * 按当前 [page] 同步底部导航的显隐（3.1.5，单一判定点）。
     *
     * ## 这个函数存在的唯一理由
     *
     * 修弱志实测的那个 bug：**播放页切后台再回来，底部多出一层「悬浮」，
     * 里面糊着播放页自己的按钮**。
     *
     * 根因是判定写了两份：
     * - [showPage] 里有一份（`hideNav = VIDEO || PLAYER || LYRICS`）
     * - [exitImmersion] 里**没有判定**，直接 `bottomNav.visibility = VISIBLE`
     *
     * 「播放页 → 点一下屏幕/封面退出沉浸」这条路径就把本该隐藏的导航放回来了；
     * 而导航是玻璃背景，会把下层播放页画进自己的背景里 —— 观感就是
     * 「多了一层悬浮图标，还跟播放页的图标撞位置」。
     *
     * 现在所有「想改导航显隐」的地方都调这里，判定只有 [BottomNavRules] 一处。
     */
    private fun syncBottomNavVisibility() {
        if (!::bottomNav.isInitialized) return
        val want = BottomNavRules.shouldShow(page)
        if (want) {
            if (bottomNav.visibility != View.VISIBLE) {
                bottomNav.visibility = View.VISIBLE
                updateDockPadding()
            }
            // 透明度也要拉回来：沉浸时用 animate 把它降到 0 过，
            // 只改 visibility 会得到一个「可见但全透明」的导航 ——
            // 它仍然占位、仍然参与玻璃捕获，视觉上就是一条空带。
            if (bottomNav.alpha < 1f) bottomNav.animate().alpha(1f).setDuration(160).start()
        } else {
            if (bottomNav.visibility != View.GONE) {
                bottomNav.visibility = View.GONE
                // 3.1：导航隐藏后底部留白要收回（否则内容区白白空出一条）
                updateDockPadding()
            }
        }
    }

    /**
     * 底部迷你播放条显隐（单一判定点，2.13）。
     *
     * 播放页 / 歌词页 / **视频页**都不显示：它们各自有完整播放控件或全屏画面，
     * 再挂一条迷你条会出现「双进度条」或压在视频画面下方。
     *
     * 为什么抽成一个函数：此前 showPage() 与 onSongChanged() 各写了一份同样的判定，
     * 视频页只加进了其中一份 —— 于是「从视频列表点进视频」这条路径（先 onSongChanged
     * 再 showPage）漏判，视频页下方冒出迷你条（回归 bug）。判定只有一处就不会再走样。
     */
    /**
     * 轻回弹插值器（3.0）。
     *
     * 弱志要求「加入一定回弹效果，增加流畅感」。用 [OvershootInterpolator] 让属性值
     * 先略微冲过目标再回落——这种「落定的弹性」是 iOS/现代安卓观感的来源。
     *
     * `tension = 1.2f`（默认 2.0）：**刻意压低**。默认值在位移类动画上会明显「撞过头」，
     * 用在卡片/迷你条这类大面积元素上会显得廉价；1.2 只是"轻微一顿"，够用且克制。
     *
     * ⚠️ 只用于**位移 / 缩放**类（translationY、scaleX/Y）。
     * 不要用在 alpha 淡出淡入上：透明度会被 clamp 到 0~1，回弹算出的越界值没有表现，
     * 加了等于没加，白白多一层插值计算。
     */
    private val softBounce by lazy { OvershootInterpolator(1.2f) }

    private fun updateMiniPlayerVisibility() {
        if (!MiniPlayerRules.shouldShow(hasSong, page)) {
            if (miniPlayer.visibility != View.GONE) {
                miniPlayer.visibility = View.GONE
                // 3.1：播放条消失 → 内容区底部留白要跟着变少，否则列表底部空一块
                updateDockPadding()
            }
        } else if (miniPlayer.visibility != View.VISIBLE) {
            miniPlayer.visibility = View.VISIBLE
            miniPlayer.alpha = 0f
            miniPlayer.translationY = 40f
            miniPlayer.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(250)
                .setInterpolator(softBounce)
                .start()
            // 3.1：播放条出现会占住底部，必须让内容避开它
            miniPlayer.post { updateDockPadding() }
        }
    }

    /** 导航栏「视频」：列出库中全部视频文件，点按即播放（2.0）。 */
    private fun openVideoList() {
        refreshVideoList()
        showPage(Page.VIDEOS)
        // 兜底：库就绪时通常已预热过；万一没有（如直接加载缓存后立刻进来），这里补一次
        warmVideoFlags()
    }

    /** 用当前已知的「是否含视频轨」结果刷新视频列表（2.13）。 */
    private fun refreshVideoList() {
        // 用只查缓存的版本：列表过滤在**主线程**，不能逐首读文件头。
        // 未命中时按扩展名兜底为「是视频」→ 列表先显示、预热完成后自动收窄（只会先多后准）
        videoSongs = library?.allSongs?.filter { isVideoFileCached(it.uri) } ?: emptyList()
        videoAdapter.submit(videoSongs)
        txtVideosSubtitle.text = getString(R.string.videos_summary, videoSongs.size)
        txtVideosEmpty.visibility = if (videoSongs.isEmpty()) View.VISIBLE else View.GONE
    }

    /**
     * 后台补全「是否含视频轨」判定（2.13）。
     *
     * `isVideoFile` 要读文件头，而打开列表与切歌都在主线程，逐首探测会卡顿；
     * 这里在后台把结果填进 [videoFlagCache]，完成后回主线程刷新列表。
     * 尚未探测的文件在 [isVideoFileCached] 里按扩展名兜底为「是视频」，所以列表**只会先多后准**，
     * 不会把真视频漏掉。
     *
     * 状态都只在主线程读写（探测循环除外）：同一时刻只跑一个后台线程，
     * 期间若又请求了一次（库更新），等它结束再补跑一轮。
     */
    private fun warmVideoFlags() {
        val lib = library ?: return
        if (!videoWarmRunning.compareAndSet(false, true)) {
            videoWarmPending = true
            return
        }
        val targets = lib.allSongs.map { it.uri }.distinct()
        Thread {
            for (u in targets) {
                // 与 isVideoFile 共用同一条规则，避免两处判断走样
                if (!VideoFileRules.couldBeVideo(u.lastPathSegment)) continue
                val key = u.toString()
                if (videoFlagCache.containsKey(key)) continue
                videoFlagCache[key] = VideoFileRules.resolve(true, probeVideoTrack(u))
            }
            runOnUiThread {
                videoWarmRunning.set(false)
                if (videoWarmPending) {
                    videoWarmPending = false
                    warmVideoFlags() // 回主线程重新取库快照再跑一轮
                }
                if (!isFinishing && !isDestroyed) refreshVideoList()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun updatePlayModeButton(mode: Int) {
        // 3.0.7.1：播放模式按钮允许被用户在工具行面板里隐藏，
        // 隐藏后 findViewById 拿不到 —— 这里必须容忍 null，否则切歌即崩。
        val btn = playerToolView(TOOL_PLAY_MODE) ?: return
        val (icon, label) = when (mode) {
            MediaPlaybackService.MODE_SHUFFLE -> R.drawable.ic_shuffle to R.string.play_mode_shuffle
            MediaPlaybackService.MODE_REPEAT_ONE -> R.drawable.ic_repeat_one to R.string.play_mode_repeat_one
            MediaPlaybackService.MODE_SEQUENCE_STOP -> R.drawable.ic_repeat to R.string.play_mode_sequence_stop
            // 3.1.2：第五种模式。图标要能和「顺序播放（播完停止）」分开 ——
            // 那两个旧模式本来共用 ic_repeat，只能靠 toast 分辨。
            MediaPlaybackService.MODE_SINGLE_STOP ->
                R.drawable.ic_play_once_stop to R.string.play_mode_single_stop
            else -> R.drawable.ic_repeat to R.string.play_mode_sequence
        }
        btn.setImageResource(icon)
        btn.contentDescription = getString(label)
    }

    // ---------- 播放页上下滑切歌（1.33）----------

    private var playerSwipeAnimating = false
    private val swipeAnimHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 上下滑切歌 + 过渡动画：页面内容向滑动方向滑出淡出 → 切歌（onSongChanged
     * 同步刷新文案/封面）→ 从反方向滑入淡入。动画只作用于内容子控件，
     * 页面背景（封面渐变/主题）保持不动，不会闪底色。
     */
    private fun swipeSwitchSong(up: Boolean) {
        if (playerSwipeAnimating) return
        playerSwipeAnimating = true
        // 动画被其他动画打断时（ViewPropertyAnimator 的 withEndAction 不会回调），
        // 用固定时序 + 兜底解锁保证手势始终可用
        val unlock = Runnable { playerSwipeAnimating = false }
        val container = viewPlayer as? android.view.ViewGroup
        val children = if (container == null) {
            emptyList()
        } else {
            (0 until container.childCount).mapNotNull { container.getChildAt(it) }
                .filter { it.visibility == View.VISIBLE }
        }
        if (children.isEmpty()) {
            if (up) playbackService?.playNext() else playbackService?.playPrev()
            swipeAnimHandler.postDelayed(unlock, 300)
            return
        }
        val off = resources.displayMetrics.heightPixels * 0.22f
        val outY = if (up) -off else off
        val inY = if (up) off else -off
        // 滑出淡出（140ms）
        children.forEach { v ->
            v.animate().translationY(outY).alpha(0f).setDuration(140).start()
        }
        swipeAnimHandler.postDelayed({
            // 此刻内容已不可见：切歌（onSongChanged 在 playNext 内同步刷新界面）
            if (up) playbackService?.playNext() else playbackService?.playPrev()
            // 从反方向滑入淡入（200ms）
            children.forEach { c ->
                if (c.visibility == View.VISIBLE) {
                    c.translationY = inY
                    c.animate().translationY(0f).alpha(1f).setDuration(200).start()
                }
            }
            swipeAnimHandler.postDelayed(unlock, 260)
        }, 150)
    }

    override fun onBackPressed() {
        // 批量模式（2.15）：返回键先退出多选，而不是直接离开页面
        // （否则用户选了一半按返回，整页跳走、选择全丢）
        if (batchPage != null) {
            exitBatchMode()
            return
        }
        // 树形目录逐级进入：先返回上一级，不退出
        if (page == Page.LIBRARY && isTreeMode() && treeStack.isNotEmpty()) {
            backTree()
            return
        }
        when (page) {
            // 3.0.2：歌词页全屏时，返回键先退出全屏
            Page.LYRICS ->
                if (lyricsFullscreen) setLyricsFullscreen(false) else backFromLyricsPage()
            Page.PLAYER -> backFromPlayerPage()
            Page.VIDEO -> closeVideoPage()
            // 3.0.2：歌单返回**来源页**（从「歌单」页进来就回歌单页，不再一律回音乐库）
            Page.PLAYLIST -> showPage(playlistSourcePage)
            Page.SEARCH -> showPage(Page.LIBRARY)
            // 2.14：收藏页现在是「歌单」页的子页（从那里点进来），返回它才是对的
            // 2.15：与页内返回按钮共用 leaveFavorites()，避免两处行为漂移
            Page.FAVORITES -> leaveFavorites()
            else -> super.onBackPressed()
        }
    }

    /** 返回键是否为「逐级返回」模式（2.15，默认）。false = 直跳列表（2.12 旧行为）。 */
    private fun backIsStepwise(): Boolean =
        prefs.getInt(KEY_BACK_STEP, BACK_STEP_WISE) != BACK_STEP_JUMP

    private fun backFromLyricsPage() {
        if (backIsStepwise()) showPage(Page.PLAYER) else backFromPlayerPage()
    }

    private fun backFromPlayerPage() {
        // 直接显示进入前的实例，保留分段、目录、列表及滚动位置。切歌不改变返回目标。
        val target = playerReturnPage ?: queueSourcePage
        if (target != null) showPage(target) else selectModule(currentModule)
    }

    // ---------- 扫描与数据 ----------

    /** 已添加的扫描根目录 uri 列表（多文件夹）。 */
    private fun savedTreeUris(): List<Uri> =
        prefs.getString(KEY_TREES, null)
            ?.split(",")
            ?.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.let { s -> try { Uri.parse(s) } catch (_: Exception) { null } } }
            ?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(prefs.getString(KEY_TREE, null)?.let { try { Uri.parse(it) } catch (_: Exception) { null } })

    private fun addTreeUri(uri: Uri) {
        val list = (savedTreeUris() + uri).distinctBy { it.toString() }
        prefs.edit()
            .putString(KEY_TREES, list.joinToString(",") { it.toString() })
            .remove(KEY_TREE)
            .apply()
    }

    private fun treeUri(): Uri? = savedTreeUris().firstOrNull()

    @Volatile private var scanSequence = 0L
    private var activeRoots: List<Uri> = emptyList()
    private var activeCacheGeneration = 0L
    private var fullLibraryRoots: List<Uri>? = null
    private var showingPreview = false

    private fun scanLibrary(silent: Boolean = false) {
        startLibraryScan(silent)
    }

    private fun scanLibraryIncremental(newRoot: Uri, silent: Boolean = false) {
        startLibraryScan(silent, added = newRoot)
    }

    /** 新根授权可能在读缓存或扫描期间回来。只允许最新请求提交，与根列表一起校验。 */
    private fun startLibraryScan(silent: Boolean, added: Uri? = null, force: Boolean = false, hybrid: Boolean = false) {
        val roots = savedTreeUris()
        val generation = LibraryCache.generation
        if (added != null && roots.isNotEmpty() && added !in roots) return
        if (hybrid && roots.any { !hasPersistRead(it) }) {
            toast(getString(R.string.choose_folder_again))
            return
        }
        val sameTask = scanning && activeRoots == roots && activeCacheGeneration == generation
        if (sameTask && hybrid) {
            toast("正在扫描，请完成后再试混合扫描")
            return
        }
        if (sameTask && !silent && !force && added == null) {
            pendingManualRescan = true
            toast(getString(R.string.scan_wait_current))
            return
        }
        val old = fullLibrary?.takeIf {
            added != null && !showingPreview && it.allSongs.isNotEmpty() &&
                fullLibraryRoots == roots.filterNot { root -> root == added }
        }
        if (showingPreview && !sameTask) {
            showingPreview = false
            fullLibrary = null
            library = null
            onLibraryReady()
        }
        val id = ++scanSequence
        activeRoots = roots
        activeCacheGeneration = generation
        pendingManualRescan = false
        cacheLoading = false
        dismissScanProgress()
        if (roots.isEmpty() && (old == null || added == null)) {
            scanning = false
            return
        }
        scanning = true
        val canPreview = old == null && fullLibrary == null
        if (!silent) showScanProgress()
        val started = android.os.SystemClock.elapsedRealtime()
        fun current() = id == scanSequence && generation == LibraryCache.generation &&
            !isFinishing && !isDestroyed
        Thread {
            val scanner = LibraryScanner(applicationContext, contentResolver)
            scanner.forceRebuild = force
            scanner.hybridRequested = hybrid
            scanner.isCurrent = { current() }
            var lastProgress = -200L
            fun report(message: () -> String) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastProgress < 200L || !current()) return
                lastProgress = now
                val text = message()
                runOnUiThread {
                    if (current() && scanning) {
                        scanProgressText?.text = text
                        txtLibrarySubtitle.text = text
                    }
                }
            }
            scanner.onProgress = { folders, songs ->
                report { getString(R.string.scan_progress, folders, songs) }
            }
            scanner.onTags = { done, total, hits, errors ->
                if (done == hits || done == total) lastProgress = -200L
                report {
                    if (done == total) "正在整理曲库 · 共 $total 个文件"
                    else "读取标签 $done/$total · 复用标签 $hits · 失败 $errors"
                }
            }
            if (canPreview) scanner.onPreview = { provisional ->
                runOnUiThread {
                    if (current() && scanning && roots == savedTreeUris() && fullLibrary == null) {
                        showingPreview = true
                        fullLibrary = provisional
                        library = applyHidden(provisional)
                        dismissScanProgress()
                        onLibraryReady()
                        refreshOpenViews()
                        txtLibrarySubtitle.text = "已可播放 · 正在补充歌名和歌手"
                        PlaybackLog.log("scan preview: ${android.os.SystemClock.elapsedRealtime() - started}ms")
                    }
                }
            }
            var incomplete = false
            val lib = try {
                if (old != null && added != null) {
                    val fresh = scanner.scanOneRoot(added)
                    val existing = old.allSongs.map { it.folder }.toSet() +
                        old.lyrics.keys.map { it.substringBeforeLast('/') }
                    val incoming = fresh.songs.map { it.folder }.toSet() +
                        fresh.lyrics.keys.map { it.substringBeforeLast('/') }
                    if (LibraryScanner.needsFullRescan(existing, incoming)) scanner.scanAll(roots)
                    else scanner.mergeIncremental(old, fresh)
                } else scanner.scanAll(roots)
            } catch (e: Exception) {
                incomplete = e is LibraryScanner.IncompleteDirectory
                PlaybackLog.log("scan stopped: ${e.javaClass.simpleName}")
                null
            }
            val finished = android.os.SystemClock.elapsedRealtime()
            runOnUiThread {
                val dispatched = android.os.SystemClock.elapsedRealtime()
                if (id != scanSequence || isFinishing || isDestroyed) return@runOnUiThread
                dismissScanProgress()
                if (!current() || roots != savedTreeUris()) {
                    scanning = false
                    pendingManualRescan = false
                    if (showingPreview) {
                        fullLibrary = null
                        library = null
                        showingPreview = false
                        onLibraryReady()
                    }
                    updateLibrarySubtitle()
                    return@runOnUiThread
                }
                val stages = finishScan(lib, silent || incomplete || (hybrid && lib != null))
                if (hybrid && lib != null) toast(scanner.hybridResult)
                val ready = android.os.SystemClock.elapsedRealtime()
                if (incomplete && !silent) toast("文件夹仍在加载，曲库未更新，请稍后重新扫描")
                if (lib != null && scanner.errors > 0 && !silent) {
                    toast("有 ${scanner.errors} 个文件无法读取标签，下次扫描会重试")
                }
                window.decorView.post {
                    val now = android.os.SystemClock.elapsedRealtime()
                    PlaybackLog.log(
                        "scan UI: scan=${finished - started}ms dispatch=${dispatched - finished}ms " +
                            "ready=${ready - finished}ms total=${ready - started}ms post=${now - ready}ms $stages"
                    )
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private var scanProgressDialog: AlertDialog? = null
    private var scanProgressText: TextView? = null


    private fun showScanProgress() {
        dismissScanProgress()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20f).toInt(), dp(8f).toInt(), dp(20f).toInt(), dp(4f).toInt())
        }
        val bar = android.widget.ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(
                ThemeManager.accent(this@MainActivity)
            )
        }
        val tv = TextView(this).apply {
            text = getString(R.string.scan_progress, 0, 0)
            textSize = 14f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, dp(10f).toInt(), 0, 0)
        }
        box.addView(bar)
        box.addView(tv)
        scanProgressText = tv
        val d = AccentDialogBuilder(this)
            .setTitle(R.string.scan_progress_title)
            .setView(box)
            .setNegativeButton("后台扫描", null)
            .setCancelable(true)
            .create()
        d.show()
        scanProgressDialog = d
    }

    private fun dismissScanProgress() {
        try {
            scanProgressDialog?.dismiss()
        } catch (_: Exception) {
        }
        scanProgressDialog = null
        scanProgressText = null
    }

    /**
     * 按隐藏名单过滤曲库，返回可见曲库（2.14）。
     *
     * 过滤三处：`allSongs`（含视频列表、搜索、收藏、全部歌曲）、
     * `playlists`（文件夹歌单，含树形）、`lyrics`（隐藏内容不该还占着歌词映射）。
     *
     * 用 [HideRules] 的纯函数判定，两类隐藏：单曲 uri / 文件夹（含子文件夹）。
     */
    private fun applyHidden(full: MusicLibrary): MusicLibrary {
        val (hiddenUris, hiddenFolders) = HiddenStore.load(this)
        if (hiddenUris.isEmpty() && hiddenFolders.isEmpty()) return full

        fun visible(s: Song): Boolean = !HideRules.isSongHidden(
            s.uri.toString(), s.folder, hiddenUris, hiddenFolders
        )

        val songs = full.allSongs.filter(::visible)
        val playlists = full.playlists
            .filterNot { HideRules.isPlaylistHidden(it.name, hiddenFolders) }
            .map { pl -> Playlist(pl.name, pl.songs.filter(::visible)) }
            // 过滤后可能整张空掉（该文件夹只有被隐藏的歌）→ 不留空歌单
            .filter { it.songs.isNotEmpty() }
        // 歌词**刻意不过滤**（2.14）。
        // 歌词 key 格式是「文件夹/stem」，里面**没有音频 uri**，无法反查它属于哪一首。
        // 硬删会引入 bug：同一文件夹里同名不同格式（a1.mp3 与 a1.flac）共用同一个 key，
        // 删掉会让**没被隐藏的那首**一起丢歌词。
        // 保留也无害：被隐藏的歌已不在 allSongs 里、不会被播放，这些 key 只是占一点内存。
        // 3.0.6：文件夹封面同理原样带上 —— 不带上，只要用户隐藏过任何内容，
        // 整库的文件夹封面就全没了（applyHidden 每次都会重建 MusicLibrary）。
        return MusicLibrary(playlists, songs, full.lyrics, full.folderCovers)
    }

    /**
     * 扫描完成后的统一收尾（全量与增量共用，避免两份副本走样）。
     * 负责：写缓存、更新内存库、提示、刷新界面与服务。
     */
    private fun finishScan(lib: MusicLibrary?, silent: Boolean): String {
        val timer = ScanTiming()
        scanning = false
        when {
            lib == null -> {
                updateLibrarySubtitle()
                if (!silent) toast(getString(R.string.choose_folder_again))
            }
            else -> {
                // 已成功枚举的空目录也要替换旧快照。读取失败时则保留旧库。
                LibraryCache.save(applicationContext, lib)
                showingPreview = false
                fullLibraryRoots = savedTreeUris()
                fullLibrary = lib
                val shown = applyHidden(lib)
                val changed = library?.allSongs?.size != shown.allSongs.size ||
                    library?.playlists?.size != shown.playlists.size
                library = shown
                if (lib.allSongs.isEmpty()) {
                    if (!silent) toast(getString(R.string.no_audio))
                } else if (!silent || changed) {
                    toast(
                        getString(
                            R.string.loaded_summary,
                            shown.allSongs.size,
                            shown.playlists.size
                        )
                    )
                }
                timer.mark("publish")
                onLibraryReady()
                timer.mark("libraryReady")
                refreshOpenViews()
                timer.mark("views")
                // 刚拿到音乐文件夹写权限（重选了文件夹）：把应用内兜底的识别歌词补写回音频同目录
                if (pendingLrcFlush && lib.allSongs.isNotEmpty()) {
                    pendingLrcFlush = false
                    flushInternalLrc()
                }
                // 歌词映射同步到服务：ASR 新生成的 lrc 无需切歌立即可用（1.33.1）。
                // refreshLyricMap 走 onSongChanged 会把倍速按钮重置为 1x，需回写真实速度
                pendingQueueMetadata = playbackService == null
                playbackService?.refreshQueueMetadata(shown)
                timer.mark("queue")
                playbackService?.refreshLyricMap(shown.lyrics)
                timer.mark("lyrics")
                val spd = playbackService?.currentSpeed() ?: 1f
                btnSpeed.text = if (spd == 1f) "1x" else "${spd}x"
            }
        }
        // 3.0.6：用户在这次扫描期间点过「重新扫描」→ 现在补跑一次（不能静默丢弃）
        if (pendingManualRescan) {
            pendingManualRescan = false
            // 用 post 让当前这轮收尾彻底走完再起下一轮，避免又撞上 scanning 判定
            val id = scanSequence
            window.decorView.post {
                if (id == scanSequence && !isFinishing && !isDestroyed) scanLibrary()
            }
        }
        timer.mark("finish")
        return timer.summary()
    }

    /** 隐藏曲目也要参与同名判定。补写成功后原文件转为备份。 */
    private fun flushInternalLrc() {
        val lib = fullLibrary ?: return
        if (lib.allSongs.isEmpty()) return
        Thread {
            val n = try {
                SpeechRecManager.flushInternalLrc(this, lib.allSongs, savedTreeUris())
            } catch (e: Exception) {
                PlaybackLog.log("asr lrc flush wrapper THREW: ${e.message}")
                0
            }
            if (n > 0) runOnUiThread {
                toast(getString(R.string.asr_lrc_flushed, n))
                scanLibrary(silent = true)
            }
        }.start()
    }

    /** 扫描完成后刷新已打开的列表页，让新增/改名立即生效（1.31）。 */
    private fun refreshOpenViews() {
        if (page == Page.PLAYLIST) {
            val name = txtPlaylistTitle.text.toString()
            // 自建歌单不在 lib.playlists 里，得从自己的数据源刷新。
            // 用字段而不是按名字查——重名时按名字查会刷新错来源。
            if (playlistIsCustom) {
                openCustomPlaylist(name)
            } else {
                playlistList().firstOrNull { it.name == name }?.let { openPlaylist(it) }
            }
        } else if (page == Page.FAVORITES) {
            openFavorites()
        } else if (page == Page.PLAYLISTS) {
            refreshPlaylistsPage()
        } else if (page == Page.VIDEOS) {
            openVideoList()
        } else if (page == Page.SEARCH) {
            doSearch(etSearch.text.toString())
        }
    }

    private fun onLibraryReady() {
        // 3.0.6：把「文件夹里的图片」当封面的表下发给 CoverLoader。
        // 它是个可下发的全局表（不为 load() 加参数 —— 那有 7 处调用点，逐个加容易漏）。
        CoverLoader.setFolderCovers(library?.folderCovers ?: emptyMap())
        applyLibLayout()
        updateLibrarySubtitle()
        loadDiscover()
        artistLoaded = false
        artistGroups = emptyList()
        artistAdapter.submit(emptyList())
        ArtistLoader.invalidate(this)
        artistLoading = false
        if (segArtistsShown()) loadArtistsIfNeeded()
        videoFlagCache.clear()
        library?.allSongs?.forEach { song ->
            song.hasVideo?.let { videoFlagCache[song.uri.toString()] = it }
        }
        if (!showingPreview) {
            warmVideoFlags()
            maybeResumeLastSong()
        }
    }

    private fun segArtistsShown(): Boolean = recyclerArtists.visibility == View.VISIBLE

    /**
     * 从缓存恢复音乐库（3.1：**移到后台线程**）。
     *
     * ## 为什么必须搬走
     *
     * 1000 首歌的缓存是约几百 KB 的 JSON：解析要建 1000 个 Song 对象，
     * 过滤隐藏项又要遍历两遍。这些全在主线程做 = 首帧迟迟出不来，
     * 用户看到的就是「点了图标很久没反应」。
     *
     * 现在：JSON 解析 + 隐藏过滤都在子线程，**只有最后赋值和刷 UI 回主线程**。
     * 界面能立刻显示，列表稍后填上 —— 这比白屏 8 秒好得多。
     *
     * ⚠️ 顺序上不能提前 return：`library` 在子线程读完前是 null，
     * 期间任何读 `library` 的路径（如切页）都走它们原本的空库分支，不会崩。
     */
    private fun loadCachedLibrary(onDone: (() -> Unit)? = null) {
        val t0 = System.currentTimeMillis()
        val id = ++scanSequence
        val generation = LibraryCache.generation
        val roots = savedTreeUris()
        cacheLoading = true
        Thread {
            val cached = try {
                LibraryCache.load(this)
            } catch (e: Throwable) {
                PlaybackLog.log("cache load failed: ${e.message}")
                null
            }
            val tLoad = System.currentTimeMillis() - t0
            // 隐藏名单过滤也放后台：它要遍历全库两遍
            val shown = cached?.let {
                try {
                    applyHidden(it)
                } catch (e: Throwable) {
                    it
                }
            }
            val tTotal = System.currentTimeMillis() - t0
            PlaybackLog.log(
                "cache load: parse=${tLoad}ms total=${tTotal}ms songs=${shown?.allSongs?.size ?: 0}"
            )
            runOnUiThread {
                if (id != scanSequence || isFinishing || isDestroyed) return@runOnUiThread
                cacheLoading = false
                if (generation != LibraryCache.generation || roots != savedTreeUris()) return@runOnUiThread
                if (cached != null && shown != null) {
                    fullLibraryRoots = roots
                    fullLibrary = cached
                    library = shown
                    toast(
                        getString(
                            R.string.loaded_summary,
                            shown.allSongs.size,
                            shown.playlists.size
                        )
                    )
                    onLibraryReady()
                    refreshOpenViews()
                } else if (onDone == null) {
                    toast(getString(R.string.no_cache))
                }
                // 回调放在最后、且无论成败都调用：
                // 静默重扫不该因为「缓存读不到」就不跑 —— 那正好是最需要重扫的情况。
                onDone?.invoke()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun playlistList(): List<Playlist> {
        val lib = library ?: return emptyList()
        val lists = mutableListOf(Playlist(getString(R.string.all_songs), lib.allSongs))
        lists.addAll(lib.playlists)
        // 「全部歌曲」这一项固定排在最前（不是歌单，不该参与排序，2.13）
        return applyPlaylistSort(lists)
    }

    /**
     * 音乐库页歌单排序（2.13；3.0 接入用户拖拽顺序）。
     * - 「全部歌曲」永远排第一位，不参与排序、也不可拖动（它不是歌单）；
     * - 随机顺序用**会话级固定种子**，否则每次重绘顺序都变（用户会以为列表在跳）；
     * - 按名称用 Collator(Locale.CHINA)，中文按拼音排而不是 Unicode 码位；
     * - 默认顺序下应用用户拖拽过的顺序（[PlaylistOrderStore]），没拖过则原样。
     * 排序只影响展示，不改任何持久化数据。
     */
    private fun applyPlaylistSort(lists: List<Playlist>): List<Playlist> {
        if (lists.isEmpty()) return lists
        val head = lists.first()
        val rest = lists.drop(1)
        val mode = prefs.getString(KEY_PLAYLIST_SORT, SORT_DEFAULT) ?: SORT_DEFAULT
        val sorted = when (mode) {
            SORT_NAME -> PlaylistSorter.byName(rest)
            SORT_RECENT -> PlaylistSorter.byRecent(rest, RecentPlaylist.load(this))
            SORT_RANDOM -> PlaylistSorter.shuffledStable(rest, randomSeed)
            // 3.0.6：按文件修改时间 —— 取歌单里最新那首歌的时间，刚下新歌的文件夹浮到前面
            SORT_MODIFIED -> PlaylistSorter.byModified(rest)
            // 3.0：默认顺序 = 用户拖拽过的顺序（没拖过时 apply 原样返回，与 3.0 之前一致）
            else -> PlaylistOrderStore.apply(this, rest)
        }
        return listOf(head) + sorted
    }

    /**
     * 音乐库页歌单是否可拖动排序（3.0）。
     *
     * 只有「默认顺序」下拖动才有意义：按名称 / 按最近播放 / 随机都是**算出来的**顺序，
     * 拖完一次会被立刻重排覆盖，用户会以为「拖了没用」。所以其它模式下不开放拖动。
     */
    /**
     * 现在能不能拖歌单：用户没关掉开关 **且** 当前是默认顺序。
     *
     * 非默认顺序下拖了会被排序规则立刻覆盖，用户会以为"拖了没用"，所以整体禁用（2.13 起的约定）。
     * 3.0.4 再加一道用户开关 —— 把手、移动标志、可拖项判定三处都读这一个函数，改它即全部生效。
     */
    private fun playlistDragEnabled(): Boolean =
        prefs.getBoolean(KEY_PLAYLIST_DRAG, true) &&
            (prefs.getString(KEY_PLAYLIST_SORT, SORT_DEFAULT) ?: SORT_DEFAULT) == SORT_DEFAULT

    /**
     * 拖动结束后保存歌单新顺序（3.0）。
     *
     * 传进来的是**含首项**的完整列表（首项恒为「全部歌曲」），保存时要摘掉它——
     * 它不是歌单、不参与排序（见 [playlistList]），混进顺序表会在下次 [applyPlaylistSort]
     * 时把「全部歌曲」又摆到别处。
     */
    private fun savePlaylistOrder(newOrder: List<Playlist>) {
        if (newOrder.size <= 1) return
        PlaylistOrderStore.save(this, newOrder.drop(1).map { it.name })
    }

    /**
     * 歌单页能否拖动自建歌单（3.0.6）。
     *
     * 与音乐库页共用同一个用户开关（[KEY_PLAYLIST_DRAG]）——对用户来说「歌单能不能拖」
     * 是一个整体印象，分成两个开关反而奇怪。
     * 但不看 [KEY_PLAYLIST_SORT]：那是**音乐库页文件夹**的排序方式，
     * 自建歌单页一直是「创建顺序」，没有随机/按名称那套，所以永远可拖。
     */
    private fun customPlaylistDragEnabled(): Boolean =
        prefs.getBoolean(KEY_PLAYLIST_DRAG, true)

    /**
     * 保存歌单页的新顺序（3.0.6）。
     *
     * 传进来含首项「收藏」，保存时摘掉——它不是自建歌单，混进顺序表会在
     * 下次 [CustomPlaylistOrderStore.apply] 时把「收藏」摆到别处。
     */
    private fun saveCustomPlaylistOrder(newOrder: List<Playlist>) {
        if (newOrder.size <= 1) return
        CustomPlaylistOrderStore.save(this, newOrder.drop(1).map { it.name })
    }

    /** 歌单排序弹窗（点库页「歌单」右侧的下拉箭头触发）。 */
    /**
     * 排序弹窗（3.0.6 扩展）。
     *
     * 弱志反馈：「我在下箭头页面没有找到改最近修改的排序，后面才发现在设置里，
     * 交互不合理、反直觉」—— 原来这里只管**歌单列表**的排序，
     * 而「歌曲」的排序（修改时间/收录时间）藏在设置里，同一个「排序」概念被拆成两处。
     *
     * 现在合成一个弹窗：
     * 1. 歌单排序（默认顺序 / 按名称 / 按最近播放 / 随机）
     * 2. 歌曲排序（不排序 / 标题 / 修改时间 / 收录时间）+ 倒序开关
     * 两段各自独立，选完立即生效。
     */
    private fun showPlaylistSortDialog() {
        val plValues = arrayOf(SORT_DEFAULT, SORT_NAME, SORT_RECENT, SORT_MODIFIED, SORT_RANDOM)
        val plLabels = arrayOf(
            getString(R.string.sort_default),
            getString(R.string.sort_name),
            getString(R.string.sort_recent),
            getString(R.string.sort_modified),
            getString(R.string.sort_random)
        )
        val songLabels = arrayOf(
            getString(R.string.song_sort_none),
            getString(R.string.song_sort_name),
            getString(R.string.song_sort_modified),
            getString(R.string.song_sort_added)
        )
        val curPl = prefs.getString(KEY_PLAYLIST_SORT, SORT_DEFAULT) ?: SORT_DEFAULT
        val curSong = songSortMode()
        // 带 ✓ 标记当前值：这个弹窗已经不能靠单选圈的勾选状态表达了
        // （两组互不相关的单选混在一起，setSingleChoiceItems 只允许一个勾）。
        fun mark(on: Boolean, s: String) = if (on) "✓  $s" else "     $s"
        val labels = mutableListOf<String>()
        labels.add(getString(R.string.playlist_sort))
        labels.addAll(plLabels.mapIndexed { i, s -> mark(plValues[i] == curPl, s) })
        labels.add(getString(R.string.song_sort))
        labels.addAll(songLabels.mapIndexed { i, s -> mark(SongSorter.ALL[i] == curSong, s) })
        labels.add(
            mark(
                songSortDesc(),
                getString(
                    if (songSortDesc()) R.string.song_sort_desc_on else R.string.song_sort_desc_off
                )
            )
        )

        AccentDialogBuilder(this)
            .setTitle(R.string.playlist_sort)
            .setItems(labels.toTypedArray()) { d, which ->
                d.dismiss()
                when (which) {
                    0, 6 -> return@setItems   // 分组标题，不可点
                    in 1..5 -> {
                        val chosen = plValues[which - 1]
                        if (chosen == SORT_RECENT && RecentPlaylist.load(this).isEmpty()) {
                            toast(getString(R.string.sort_recent_empty))
                            return@setItems
                        }
                        prefs.edit().putString(KEY_PLAYLIST_SORT, chosen).apply()
                        if (chosen == SORT_RANDOM) randomSeed = System.currentTimeMillis()
                        updatePlaylistSortButtons()
                        applyLibLayout()
                        toast(getString(R.string.sort_applied, plLabels[which - 1]))
                    }
                    in 7..10 -> {
                        prefs.edit().putString(KEY_SONG_SORT, SongSorter.ALL[which - 7]).apply()
                        refreshCurrentPlaylistSongs()
                        toast(getString(R.string.sort_applied, songLabels[which - 7]))
                    }
                    11 -> {
                        val now = !songSortDesc()
                        prefs.edit().putBoolean(KEY_SONG_SORT_DESC, now).apply()
                        refreshCurrentPlaylistSongs()
                        toast(
                            getString(
                                if (now) R.string.song_sort_desc_on else R.string.song_sort_desc_off
                            )
                        )
                    }
                    else -> return@setItems
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun updatePlaylistSortButtons() {
        val mode = when (prefs.getString(KEY_PLAYLIST_SORT, SORT_DEFAULT)) {
            SORT_NAME -> R.string.sort_name
            SORT_RECENT -> R.string.sort_recent
            SORT_MODIFIED -> R.string.sort_modified
            SORT_RANDOM -> R.string.sort_random
            else -> R.string.sort_default
        }
        val label = getString(mode)
        for (id in intArrayOf(R.id.btnPlaylistSort, R.id.btnSortInline)) {
            findViewById<TextView>(id).apply {
                text = getString(R.string.playlist_sort_button, label)
                contentDescription = getString(R.string.playlist_sort_current, label)
            }
        }
    }

    // ---------- 发现页 ----------

    /**
     * 发现页副标题：随机挑一句激励文案（3.0）。
     *
     * 弱志：「发现下的小字部分，可以来几句随机的激励的话，多些人味」。
     * 此前是固定的「随机推荐」——功能上没毛病，但没有温度。
     *
     * 用 `nextInt` 而不是 `shuffled().first()`：这里只要一条、也无所谓"稳定"，
     * 且**连续两次随机到同一条时应尽量避开**——刚换一批却看到同一句话，会显得没生效。
     * 文案数组见 `res/values/arrays.xml` 的 `discover_subtitles`。
     */
    /**
     * 音乐库页副标题：显示「N 个文件夹 · M 首歌曲」（3.0）。
     *
     * 为什么加它：发现页头部是「标题 → 副标题 → 搜索栏」三行，而音乐库页只有两行，
     * 切页时搜索栏会上下跳 50px（弱志反馈）。目标稿两个面板的头部本就统一，
     * 故补齐中间那行——顺带把「已加载 N 首」这个信息从 toast 挪到常驻位置，
     * 用户不用等 toast 就知道库里有多少东西。
     */
    private fun updateLibrarySubtitle() {
        if (!::txtLibrarySubtitle.isInitialized) return
        val lib = library
        txtLibrarySubtitle.text = if (lib == null || lib.allSongs.isEmpty()) {
            getString(R.string.library_summary_empty)
        } else {
            getString(R.string.library_summary, lib.playlists.size, lib.allSongs.size)
        }
    }

    private fun updateDiscoverSubtitle() {
        // 3.0.5：空库时别再说「挑一首让此刻安静下来」—— 一首都没有，应该说去哪加
        if (library?.allSongs.isNullOrEmpty()) {
            findViewById<TextView>(R.id.txtDiscoverSubtitle)
                ?.text = getString(R.string.empty_guide_discover)
            return
        }
        val arr = resources.getStringArray(R.array.discover_subtitles)
        if (arr.isEmpty()) return
        val tv = findViewById<TextView>(R.id.txtDiscoverSubtitle) ?: return
        val current = tv.text?.toString()
        var pick = arr[kotlin.random.Random.nextInt(arr.size)]
        // 只有一条时不必避让；多条时若撞上当前这条就再取一条（数组长度至少 2 才有意义）
        if (arr.size > 1 && pick == current) {
            pick = arr[(arr.indexOf(pick) + 1 + kotlin.random.Random.nextInt(arr.size - 1)) % arr.size]
        }
        tv.text = pick
    }

    private fun loadDiscover() {
        val lib = library ?: return
        discoverSongs = lib.allSongs.shuffled().take(8)
        // 3.0：副标题换成随机的一句话（每次进页/换一批都会换）
        updateDiscoverSubtitle()
        findViewById<View>(R.id.discoverScroll).scrollTo(0, 0)
        val primary = discoverSongs.firstOrNull()
        findViewById<View>(R.id.discoverPrimary).visibility =
            if (primary != null) View.VISIBLE else View.GONE
        findViewById<View>(R.id.txtDiscoverMore).visibility =
            if (discoverSongs.size > 1) View.VISIBLE else View.GONE
        if (primary != null) {
            findViewById<TextView>(R.id.txtPrimaryTitle).text = primary.title
            findViewById<TextView>(R.id.txtPrimaryArtist).text =
                primary.artist.ifBlank { primary.folder }
            val cover = findViewById<ImageView>(R.id.imgPrimaryCover)
            // 3.0：无封面时给稳定的彩色渐变底（与下方「更多随机推荐」、音乐库歌单同一套色板）。
            // 主推荐卡是 20dp 圆角矩形（bg_cover 的形状），故用圆角版而非圆形版。
            cover.setBackground(
                PlaylistGradient.drawable(this, primary.uri.toString(), 20f)
            )
            cover.setImageResource(R.drawable.ic_music_tinted)
            CoverLoader.load(
                this, primary.uri, 400,
                folder = primary.folder, songSize = primary.size
            ) { bmp ->
                if (bmp != null) cover.setImageBitmap(bmp)
            }
            findViewById<View>(R.id.discoverPrimary).setOnClickListener {
                if (discoverSongs.isNotEmpty()) playSong(discoverSongs, 0)
            }
        }
        discoverAdapter.submit(discoverSongs.drop(1))
        // 2.16：主推荐也要跟随字号设置，否则用户把字号调大后主推荐反而比次推荐还小
        updateDiscoverPrimaryTextSize()
    }

    /**
     * 2.16：主推荐卡片字号跟随「界面字号」设置。
     *
     * 保持层级：标题比次推荐大 4sp、歌手比次推荐小 2sp。
     * 默认字号 15 → 标题 19sp / 歌手 13sp，与设计稿一致。
     */
    private fun updateDiscoverPrimaryTextSize() {
        val ui = prefs.getInt(KEY_UI_SIZE, 15)
        findViewById<TextView>(R.id.txtPrimaryTitle)?.setTextSize(ui + 4f)
        findViewById<TextView>(R.id.txtPrimaryArtist)?.setTextSize(ui - 2f)
    }

    // ---------- 音乐库分段 ----------

    private fun showSegment(songs: Boolean) {
        segPlaylists.setBackgroundResource(if (songs) R.drawable.bg_segment_active else 0)
        segPlaylists.setTextColor(getColor(if (songs) R.color.text_primary else R.color.text_hint))
        segArtists.setBackgroundResource(if (songs) 0 else R.drawable.bg_segment_active)
        segArtists.setTextColor(getColor(if (songs) R.color.text_hint else R.color.text_primary))
        recyclerPlaylists.visibility = if (songs) View.VISIBLE else View.GONE
        recyclerArtists.visibility = if (songs) View.GONE else View.VISIBLE
        // 排序入口只对歌单视图有意义（2.13）
        findViewById<View>(R.id.btnPlaylistSort).visibility =
            if (songs) View.VISIBLE else View.GONE
        if (!songs) {
            loadArtistsIfNeeded()
            refreshAlphaIndex(artistGroups.map { it.first }, skipFirst = false)
        } else {
            refreshFolderIndex()
        }
    }

    private fun loadArtistsIfNeeded() {
        if (artistLoaded || artistLoading) return
        val lib = library ?: return
        artistLoading = true
        ArtistLoader.loadArtists(this, lib.allSongs) { groups ->
            artistLoading = false
            artistLoaded = true
            artistGroups = groups
            val pairs = groups.map { it.first to it.second.size }
            artistAdapter.submit(pairs)
            refreshAlphaIndex(pairs.map { it.first }, skipFirst = false)
        }
    }

    private fun openArtistSongs(position: Int) {
        val (name, songs) = artistGroups.getOrNull(position) ?: return
        txtPlaylistTitle.text = name
        dragEnabled = false
        currentSongs = songs
        songAdapter.submit(songs)
        showPage(Page.PLAYLIST)
    }

    // ---------- 歌单/搜索 ----------

    /**
     * 进入歌单详情前所在的页面（3.0.2）。
     *
     * 粉丝反馈「在歌单页面返回上级会到音乐库」——歌单既可能从音乐库进，也可能从「歌单」页进，
     * 返回应该回**来源页**，而不是一律回音乐库。若已经在歌单页里再打开另一个歌单，
     * 沿用上一次的来源（避免把 PLAYLIST 记成来源后返回原地打转）。
     */
    private var playlistSourcePage: Page = Page.LIBRARY

    private fun openPlaylist(playlist: Playlist) {
        bindPlaylist(playlist)
        if (page != Page.PLAYLIST) playlistSourcePage = page
        showPage(Page.PLAYLIST)
    }

    /** 只填充歌单页数据（标题/列表），不切页——恢复播放等后台场景用。 */
    private fun bindPlaylist(playlist: Playlist, isCustom: Boolean = false) {
        playlistIsCustom = isCustom
        txtPlaylistTitle.text = playlist.name
        dragEnabled = true
        currentSongs = applySongSort(applyPlaylistOrder(playlist.songs, playlist.name))
        songAdapter.submit(currentSongs)
        updatePlaylistEmpty()
    }

    /**
     * 刷新歌单页的空态与「添加歌曲」按钮（3.0.6）。
     *
     * 三个可见性一起管，因为它们是一件事：
     * - 空态块：`currentSongs` 为空时显示（此前只有一句一闪而过的 toast）
     * - 顶栏「添加歌曲」：非空且是自建歌单时显示（文件夹歌单是扫描结果，只读）
     * - 空态里的按钮：只要是自建歌单就显示（空的时候正是最需要它的时候）
     */
    private fun updatePlaylistEmpty() {
        val box = findViewById<View>(R.id.playlistEmptyBox) ?: return
        val empty = currentSongs.isEmpty()
        box.visibility = if (empty) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btnPlaylistAdd).visibility =
            if (!empty && playlistIsCustom) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btnPlaylistEmptyAdd).visibility =
            if (playlistIsCustom) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.txtPlaylistEmptyHint).text = getString(
            if (playlistIsCustom) R.string.playlist_empty_hint else R.string.playlist_songs_empty
        )
    }

    // ---------- 浏览式选歌器（3.0.6）----------
    //
    // 弱志的设计：「打开一个类似音乐库的界面，在里面可以对某个歌单长按进入多选状态，
    // 能选好几个歌单；如果不长按，单击则是打开某个歌单，对歌单内歌曲进行选取。」
    //
    // 为什么不做成一个「全库多选框」：库里几千首，平铺出来根本没法挑，
    // 而且丢掉了「按文件夹找歌」这个用户本来就熟悉的路径。

    private var pickerDialog: AlertDialog? = null
    private var pickerAdapter: SongPickerAdapter? = null
    private var pickerTarget = ""
    private val pickerStack = mutableListOf<TreeNode>()
    /** 已勾选的歌曲 uri。 */
    private val pickerChecked = mutableSetOf<String>()
    /** 文件夹多选模式下已勾选的文件夹 path。 */
    private val pickerFolderChecked = mutableSetOf<String>()
    private var pickerFolderMode = false
    private var pickerRoots: List<TreeNode> = emptyList()

    /** 打开选歌器，把歌加进当前自建歌单。 */
    private fun showPickSongsForPlaylist() {
        val name = txtPlaylistTitle.text.toString()
        if (!playlistIsCustom) {
            toast(getString(R.string.playlist_readonly))
            return
        }
        val lib = library
        if (lib == null || lib.playlists.isEmpty()) {
            toast(getString(R.string.playlist_pick_no_library))
            return
        }
        pickerTarget = name
        pickerStack.clear()
        pickerFolderChecked.clear()
        pickerFolderMode = false
        // 用**真实扫描到的歌单**建树。不能用 playlistList()：它首项是虚拟的「全部歌曲」，
        // 那项自己就含全库歌曲，混进来会出现「全部歌曲」+各个文件夹的重复入口。
        pickerRoots = LibraryTree.build(lib.playlists, sortMode = LibraryTree.SORT_NAME)
        // 已在该歌单里的预勾上 —— 取消勾选即从歌单移除
        pickerChecked.clear()
        pickerChecked.addAll(CustomPlaylistStore.uris(this, name))

        val view = layoutInflater.inflate(R.layout.dialog_song_picker, null)
        val ad = SongPickerAdapter(
            onClick = { pos -> onPickerClick(pos) },
            onLongClick = { pos -> onPickerLongClick(pos) }
        )
        ad.applyUiSize(prefs.getInt(KEY_UI_SIZE, 15))
        val rv = view.findViewById<RecyclerView>(R.id.recyclerPicker)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = ad
        pickerAdapter = ad

        view.findViewById<Button>(R.id.btnPickerCancel).setOnClickListener {
            pickerDialog?.dismiss()
        }
        view.findViewById<Button>(R.id.btnPickerDone).setOnClickListener { commitPicker() }
        view.findViewById<Button>(R.id.btnPickerAll).setOnClickListener { selectAllInPicker() }
        // 点路径 = 回上一级（这个界面是全屏的，没有系统返回键可用）
        view.findViewById<TextView>(R.id.txtPickerPath).setOnClickListener {
            if (pickerFolderMode) {
                pickerFolderMode = false
                pickerFolderChecked.clear()
            } else if (pickerStack.isNotEmpty()) {
                pickerStack.removeAt(pickerStack.size - 1)
            }
            refreshPicker()
        }

        pickerDialog = AccentDialogBuilder(this).setView(view).create()
        pickerDialog?.setOnShowListener {
            // setOnShowListener 只能挂一个：这里会覆盖 AccentDialogBuilder.create()
            // 里那个负责给按钮上主题色的监听，所以下面要补调一次 tintDialogButtons。
            pickerDialog?.window?.setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            pickerDialog?.let { tintDialogButtons(it) }
        }
        pickerDialog?.show()
        refreshPicker()
    }

    /** 按当前路径与勾选状态重建选歌器列表。 */
    private fun refreshPicker() {
        val d = pickerDialog ?: return
        val ad = pickerAdapter ?: return
        val cur = pickerStack.lastOrNull()
        val items = mutableListOf<PickerItem>()
        if (cur == null) {
            pickerRoots.forEach {
                items.add(PickerItem.Folder(it, it.path in pickerFolderChecked))
            }
        } else {
            // 本层歌曲在前（进文件夹就能直接挑），子文件夹在后
            cur.playlist?.songs?.forEach {
                items.add(PickerItem.Track(it, it.uri.toString() in pickerChecked))
            }
            cur.children.forEach {
                items.add(PickerItem.Folder(it, it.path in pickerFolderChecked))
            }
        }
        ad.setFolderSelectMode(pickerFolderMode)
        ad.submit(items)

        d.findViewById<TextView>(R.id.txtPickerTitle)?.text =
            getString(R.string.picker_title, pickerTarget)
        d.findViewById<TextView>(R.id.txtPickerPath)?.text = if (pickerFolderMode) {
            getString(R.string.picker_folder_mode, pickerFolderChecked.size)
        } else {
            val p = if (pickerStack.isEmpty()) {
                getString(R.string.root_dir)
            } else {
                "‹ " + pickerStack.joinToString(" > ") { it.name }
            }
            p + "  ·  " + getString(R.string.picker_selected, pickerChecked.size)
        }
        // 没有子项时给一句说明，避免一片空白
        d.findViewById<TextView>(R.id.txtPickerPath)?.let {
            it.contentDescription = if (items.isEmpty()) getString(R.string.picker_empty) else ""
        }
    }

    private fun onPickerClick(pos: Int) {
        val item = pickerAdapter?.itemAt(pos) ?: return
        when (item) {
            is PickerItem.Folder -> {
                if (pickerFolderMode) {
                    // 文件夹多选态：点 = 勾选/取消，不进入
                    if (!pickerFolderChecked.remove(item.node.path)) {
                        pickerFolderChecked.add(item.node.path)
                    }
                } else {
                    pickerStack.add(item.node)
                }
            }
            is PickerItem.Track -> {
                val u = item.song.uri.toString()
                if (!pickerChecked.remove(u)) pickerChecked.add(u)
            }
        }
        refreshPicker()
    }

    private fun onPickerLongClick(pos: Int) {
        val item = pickerAdapter?.itemAt(pos) ?: return
        if (item is PickerItem.Folder) {
            // 长按文件夹 = 进入「文件夹多选」，并顺手勾上这一个
            pickerFolderMode = true
            pickerFolderChecked.add(item.node.path)
            refreshPicker()
        }
    }

    /** 全选：文件夹多选态全选当前层文件夹；浏览态全选当前层（含子树）的歌曲。 */
    private fun selectAllInPicker() {
        val cur = pickerStack.lastOrNull()
        if (pickerFolderMode) {
            val folders = if (cur == null) pickerRoots else cur.children
            val allOn = folders.isNotEmpty() && folders.all { it.path in pickerFolderChecked }
            if (allOn) folders.forEach { pickerFolderChecked.remove(it.path) }
            else folders.forEach { pickerFolderChecked.add(it.path) }
        } else {
            val songs = if (cur == null) {
                pickerRoots.flatMap { collectSongs(it) }
            } else {
                collectSongs(cur)
            }
            val uris = songs.map { it.uri.toString() }
            if (uris.isNotEmpty() && uris.all { it in pickerChecked }) {
                pickerChecked.removeAll(uris.toSet())
            } else {
                pickerChecked.addAll(uris)
            }
        }
        refreshPicker()
    }

    /** 收集某个节点及其所有子孙的歌曲。 */
    private fun collectSongs(node: TreeNode): List<Song> {
        val out = mutableListOf<Song>()
        fun walk(n: TreeNode) {
            n.playlist?.songs?.let { out.addAll(it) }
            n.children.forEach { walk(it) }
        }
        walk(node)
        return out
    }

    private fun findNode(roots: List<TreeNode>, path: String): TreeNode? {
        for (n in roots) {
            if (n.path == path) return n
            findNode(n.children, path)?.let { return it }
        }
        return null
    }

    /** 确定：把勾选结果同步进歌单（增量增删，各落盘一次）。 */
    private fun commitPicker() {
        val name = pickerTarget
        // 文件夹多选态：勾中的文件夹（含子文件夹）里的歌全部并入
        if (pickerFolderMode) {
            for (p in pickerFolderChecked.toList()) {
                findNode(pickerRoots, p)?.let { n ->
                    collectSongs(n).forEach { pickerChecked.add(it.uri.toString()) }
                }
            }
        }
        val cur = CustomPlaylistStore.uris(this, name).toHashSet()
        val toAdd = pickerChecked.filter { it !in cur }
        val toRemove = cur.filter { it !in pickerChecked }
        if (toAdd.isNotEmpty()) CustomPlaylistStore.addAll(this, name, toAdd)
        if (toRemove.isNotEmpty()) CustomPlaylistStore.removeAll(this, name, toRemove)
        pickerDialog?.dismiss()
        openCustomPlaylist(name)
        toast(getString(R.string.picker_added, name, CustomPlaylistStore.uris(this, name).size))
    }

    /**
     * 当前歌单页展示的是否为**自建歌单**（2.14）。
     *
     * 为什么用字段而不是 `isCustomPlaylist(歌单名)` 现查：自建歌单和文件夹歌单允许重名
     * （用户可能建一个也叫「Music」的歌单）。按名字查会误判成自建，
     * 于是拖拽排序把顺序写进了 CustomPlaylistStore——而文件夹歌单的顺序本该写 prefs，
     * 结果是「排序当场生效、重进就还原」。
     * 由打开方显式声明来源，就不存在这种歧义。
     */
    private var playlistIsCustom = false

    // ---------- 歌单手动排序 ----------

    /**
     * 是否允许歌单页拖拽排序（普通歌单 true，歌手页/搜索结果/收藏 false）。
     *
     * 2.14：拖拽**改由右侧≡把手发起**（长按已让给菜单），所以这个标志同时控制
     * 把手显隐。用 setter 自动同步而不是在三处赋值点各写一次——漏掉一处就会出现
     * 「歌手页还显示把手」（点了没反应）或「歌单页没有把手」（拖不动）。
     */
    private var dragEnabled = false
        set(value) {
            field = value
            if (::songAdapter.isInitialized) songAdapter.setDragHandleVisible(value)
        }

    private val playlistTouchHelper by lazy {
        ItemTouchHelper(object : ItemTouchHelper.Callback() {
            /**
             * **关闭长按拖拽**（2.14）。
             *
             * 长按这个手势现在归「打开歌曲菜单」（删除/收藏/加歌单/封面），
             * 拖拽改由列表项右侧的≡把手触发（见 SongAdapter.onStartDrag）。
             * 这是弱志当场指出的冲突：原来长按 = 拖拽，删除也只能长按，两者会打架。
             */
            override fun isLongPressDragEnabled() = false
            override fun isItemViewSwipeEnabled() = false
            override fun getMovementFlags(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Int = makeMovementFlags(
                // 仍要给出可上下移动的 flags，否则 startDrag（把手触发）不会生效。
                // 不可排序的页面（歌手/搜索/收藏）由 dragEnabled 拦掉。
                if (dragEnabled) ItemTouchHelper.UP or ItemTouchHelper.DOWN else 0,
                0
            )
            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from >= 0 && to >= 0) {
                    // 关键：用 adapter 返回的新列表同步 currentSongs——
                    // 否则排序只改了界面，保存的仍是旧顺序、播放队列也不跟随
                    currentSongs = songAdapter.move(from, to)
                }
                return true
            }
            override fun onSwiped(
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) {
            }
            override fun clearView(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                saveCurrentPlaylistOrder()
            }
        })
    }

    /** 保存当前歌单（按标题名）的自定义顺序到本地。 */
    private fun saveCurrentPlaylistOrder() {
        val name = txtPlaylistTitle.text.toString()
        if (name.isEmpty() || !dragEnabled) return
        val uris = currentSongs.map { it.uri.toString() }
        // 2.14：自建歌单的顺序写回它自己的数据源；文件夹歌单仍走 prefs。
        // 两者数据源不同，不能混写（用字段而不是按名字查——重名时会写错地方）。
        if (playlistIsCustom) {
            // 不能直接覆盖：currentSongs 是**解析后**的列表，库中临时找不到的 uri
            // （扫描未完成、文件被移走）会被 resolveUris 跳过。直接覆盖＝那些歌被
            // 永久移出歌单。所以把这些 uri 原序追加到末尾，只调整看得见的顺序。
            val kept = CustomPlaylistStore.uris(this, name)
            val visible = uris.toHashSet()
            val merged = uris + kept.filter { it !in visible }
            CustomPlaylistStore.replaceSongs(this, name, merged)
            return
        }
        prefs.edit()
            .putString("playlist_order_$name", uris.joinToString("\n"))
            .apply()
    }

    /** 有自定义顺序则按顺序重排，否则原样返回。 */
    private fun applyPlaylistOrder(songs: List<Song>, name: String): List<Song> {
        // 2.14：自建歌单的顺序直接存在 Store 里（openCustomPlaylist 已按序取回），不读 prefs
        if (playlistIsCustom) return songs
        val saved = prefs.getString("playlist_order_$name", null) ?: return songs
        val uriOrder = saved.split("\n").filter { it.isNotEmpty() }
        if (uriOrder.size != songs.size) return songs // 歌单内容变了，顺序失效
        val byUri = songs.associateBy { it.uri.toString() }
        val reordered = uriOrder.mapNotNull { byUri[it] }
        return if (reordered.size == songs.size) reordered else songs
    }

    private fun showSearchPage() {
        etSearch.setText("")
        showPage(Page.SEARCH)
    }

    private fun doSearch(query: String) {
        val q = query.trim()
        val lib = library
        if (q.isEmpty() || lib == null) {
            searchPlaylists = emptyList()
            searchSongs = emptyList()
            searchAdapter.submit(emptyList(), emptyList())
            txtSearchHint.visibility = View.VISIBLE
            txtSearchHint.text = getString(R.string.search_prompt)
            return
        }
        val result = LibrarySearch.find(lib, q)
        searchPlaylists = result.playlists
        searchSongs = result.songs
        searchAdapter.submit(searchPlaylists, searchSongs, result.exactPlaylists, result.exactSongs)
        val empty = searchPlaylists.isEmpty() && searchSongs.isEmpty()
        txtSearchHint.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty) {
            txtSearchHint.text = getString(R.string.search_none)
        } else {
            recyclerSearch.scrollToPosition(0)
        }
    }

    // ---------- 播放（委托服务） ----------

    private fun maybeResumeLastSong() {
        // 每次会话只恢复一次：后台静默重扫替换 library 时不能再拉起播放（1.31）
        // 缓存可能先于服务绑定完成。等重绑确认没有在播队列后才能恢复历史记录。
        val svc = playbackService ?: return
        if (resumedLastSong || pendingStart != null || svc.currentSongSafe() != null) return
        val lib = library ?: return
        resumedLastSong = true
        val sp = getSharedPreferences("play_state", Context.MODE_PRIVATE)
        val uriStr = sp.getString(MediaPlaybackService.KEY_LAST_URI, null) ?: return
        val pos = sp.getInt(MediaPlaybackService.KEY_LAST_POS, 0)
        val song = lib.allSongs.firstOrNull { it.uri.toString() == uriStr } ?: return
        val folderPlaylist = lib.playlists.firstOrNull { pl ->
            pl.name == song.folder && pl.songs.any { it.uri == song.uri }
        }
        val resumeSongs = folderPlaylist?.songs ?: lib.allSongs
        val idx = resumeSongs.indexOfFirst { it.uri == song.uri }
        if (idx < 0) return
        // 恢复的队列来自某个文件夹歌单：后台把歌单页数据也填好（不切页），
        // 只有没有浏览入口时才用队列来源兜底
        if (folderPlaylist != null) {
            bindPlaylist(folderPlaylist)
            queueSourcePage = Page.PLAYLIST
        } else {
            queueSourcePage = null
        }
        ensureService()
        svc.startPlaylist(resumeSongs, idx, lib.lyrics, pos)
        toast(getString(R.string.resumed_playback))
    }

    private fun playSong(songs: List<Song>, index: Int) {
        // 提前在预览列表点歌时，最终曲库到达不能用上一次播放记录替换当前队列。
        resumedLastSong = true
        requestNotificationPermission()
        ensureService()
        val svc = playbackService
        if (svc != null) {
            svc.startPlaylist(songs, index, library?.lyrics ?: emptyMap())
        } else {
            pendingStart = songs.toList() to index
        }
        // 记录队列来源页：只有「列表页发起」才记
        if (page in queueSourcePages) queueSourcePage = page
        // 记录该歌单的最近播放时刻（2.13，「按最近播放排序」用）。
        // 用当前歌曲所属歌单名反查，而不是调用方的列表——同一个歌单可能从搜索/收藏进入。
        recordPlaylistPlayed(songs.getOrNull(index))
        showPage(Page.PLAYER)
    }

    /** 记下该歌所属歌单的播放时刻（2.13）。找不到对应歌单则忽略（如全库队列）。 */
    private fun recordPlaylistPlayed(song: Song?) {
        val s = song ?: return
        val name = library?.playlists
            ?.firstOrNull { it.songs.any { it.uri == s.uri } }
            ?.name ?: return
        RecentPlaylist.markPlayed(this, name)
    }

    /** 可作为播放队列来源、返回时可重新展示的列表页。 */
    private val queueSourcePages =
        setOf(Page.PLAYLIST, Page.SEARCH, Page.FAVORITES, Page.DISCOVER, Page.VIDEOS)

    private fun ensureService() {
        val intent = Intent(this, MediaPlaybackService::class.java)
        ContextCompat.startForegroundService(this, intent)
        serviceStarted = true
        if (!bound) {
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    private fun onLyricClick(pos: Int) {
        val line = lyricLines.getOrNull(pos) ?: return
        if (line.startMs < 0) {
            toast(getString(R.string.lyric_no_time))
            return
        }
        playbackService?.seekToAndPlay(line.startMs)
        currentLyricHighlight = pos
        lyricAdapter.setCurrent(pos)
        // 3.0.2：点击歌词后**把这一行滚到屏幕正中**（粉丝建议，对齐 QQ 音乐）。
        // 不能走 scrollToLyric —— 它有「手动滑动后 5 秒不自动回位」的冷却，
        // 而点击是用户主动操作，必须立刻居中。
        centerLyricRow(pos)
        updateNowLyric(pos)
    }

    // ---------- 长按歌词行：手动纠错（3.1.1） ----------

    /**
     * 长按歌词行弹出的菜单：改原文 / 改译文 / 重翻这一行。
     *
     * 为什么要这个：识别难免有错字、断句错，而「整首重新识别」不保证更准，
     * 常常修好一行坏掉两行。让用户把已经正确的部分固定下来，才是越用越好的做法。
     */
    private fun showLyricLineMenu(pos: Int) {
        if (pos !in lyricLines.indices) return
        if (asrRunning && asrLiveUri == lastSong?.uri?.toString()) {
            toast("当前显示识别草稿，请在完成或取消后编辑")
            return
        }
        val translations = currentTranslations()
        val hasTrans = !translations[pos].isNullOrBlank()
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        labels.add(getString(R.string.lyric_edit_original))
        actions.add { showLyricTextEditor(pos, isTranslation = false) }

        labels.add(getString(R.string.lyric_edit_translation))
        actions.add { showLyricTextEditor(pos, isTranslation = true) }

        // 有译文时叫「重翻」，没译文时叫「翻译」—— 同一个动作，标签要说实话
        labels.add(
            getString(
                if (hasTrans) R.string.lyric_edit_retranslate
                else R.string.lyric_edit_translate_line
            )
        )
        actions.add { retranslateLine(pos) }

        val song = lastSong
        if (song != null && translationProvider() == TranslationProvider.LOCAL) {
            val key = song.uri.toString()
            val undo = LocalMtPairUndo.find(key, lastLyricName, pos, lyricLines, translations)
            if (undo != null) {
                labels.add("撤销两行合译")
                actions.add { showLocalMtPair(song, undo, undoing = true) }
            } else {
                val pair = LocalMtPair.suggest(key, lastLyricName, pos, lyricLines, translations)
                if (pair != null) {
                    labels.add("与下一行一起翻译（预览）")
                    actions.add { showLocalMtPair(song, pair) }
                }
            }
        }

        AccentDialogBuilder(this)
            .setTitle(R.string.lyric_edit_title)
            .setItems(labels.toTypedArray()) { _, which ->
                // 长按后弹菜单会吃掉点击，顺手把这一行滚到中间，用户不会失去参照
                centerLyricRow(pos)
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLocalMtPair(song: Song, pair: LocalMtPair, undoing: Boolean = false) {
        val pos = pair.pos
        fun stillCurrent(): Boolean {
            if (isFinishing || isDestroyed) return false
            if (translating || asrRunning) {
                toast(getString(if (translating) R.string.trans_busy else R.string.asr_busy_running))
                return false
            }
            if (translationProvider() == TranslationProvider.LOCAL && lastSong?.uri == song.uri &&
                lastLyricName == pair.source) {
                val values = currentTranslations()
                if (undoing) {
                    if (LocalMtPairUndo.find(pair.songKey, pair.source, pos, lyricLines, values) == pair) return true
                } else if (pair.matches(lyricLines, values)) return true
            }
            toast("歌曲、歌词或译文已变化，请重新长按")
            return false
        }
        if (!stillCurrent()) return
        if (undoing) {
            val first = pair.oldFirst ?: "（无译文）"
            val second = pair.oldSecond ?: "（无译文）"
            AccentDialogBuilder(this)
                .setTitle("撤销两行合译？")
                .setMessage("恢复合译前的两行译文\n\n$first\n$second")
                .setPositiveButton("撤销合译") { _, _ ->
                    if (stillCurrent()) {
                        saveTranslatedPair(song, pos, pair.oldFirst, pair.oldSecond)
                        LocalMtPairUndo.forget(pair)
                        toast("已恢复合译前的状态")
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        if (!hasTranslationConfig()) {
            toast("请先在翻译设置中下载本地模型")
            return
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val cfg = translationConfig { cancelled.get() }
        val progress = AccentDialogBuilder(this)
            .setMessage("正在本地生成逐行译文和合译…")
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled.set(true) }
            .setOnCancelListener { cancelled.set(true) }
            .show()
        Thread {
            val result = try {
                LocalMtEngine.translate(pair.inputs(), cfg)
            } catch (_: Exception) {
                EngineTranslationResult(emptyMap(), "本地翻译失败，请稍后再试")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || cancelled.get() || !progress.isShowing) return@runOnUiThread
                progress.dismiss()
                if (!stillCurrent()) return@runOnUiThread
                val rows = result.translations
                val combined = rows[2].orEmpty().trim()
                val warning = result.error ?: pair.warning(rows)
                val message = buildString {
                    appendLine("逐行对照")
                    appendLine(pair.first.text)
                    appendLine(pair.oldFirst ?: rows[0] ?: "（暂无译文）")
                    appendLine(pair.second.text)
                    appendLine(pair.oldSecond ?: rows[1] ?: "（暂无译文）")
                    appendLine("\n两行合译")
                    appendLine(combined.ifBlank { "（暂无译文）" })
                    append("\n")
                    append(warning ?: "采用后会替换这两行的译文，只在第一行显示。原文和时间不变。本次运行可长按任一行撤销。")
                }
                val dialog = AccentDialogBuilder(this)
                    .setTitle("本地合译预览")
                    .setMessage(message)
                    .setNegativeButton(if (warning == null) "取消" else "关闭", null)
                if (warning == null) {
                    dialog.setPositiveButton("采用合译") { _, _ ->
                        if (stillCurrent()) {
                            saveTranslatedPair(song, pos, combined, "")
                            LocalMtPairUndo.remember(pair, combined)
                            transFailedLines = transFailedLines.filterNot { it.first == pos || it.first == pos + 1 }
                            toast("已合译，长按任一行可撤销")
                        }
                    }
                }
                dialog.show()
            }
        }.start()
    }

    /**
     * 弹出编辑框，改原文（写回歌词文件）或改译文（写进译文缓存）。
     *
     * @param isTranslation true = 改译文；false = 改原文
     */
    private fun showLyricTextEditor(pos: Int, isTranslation: Boolean) {
        val line = lyricLines.getOrNull(pos) ?: return
        val song = lastSong ?: return
        val current = if (isTranslation) {
            currentTranslations()[pos].orEmpty()
        } else {
            line.text
        }
        // 改不了原文时要说清**真实原因**，别一律甩「内嵌」—— 见 [LyricEditRules.reasonOf]。
        // 粉丝「载着余晖的小船」：明明没有内嵌歌词也被这么告知，改不了还一头雾水。
        if (!isTranslation) {
            if (ManualLyrics(this).get(song.uri) != null) {
                toast("手动关联期间原文只读，可导出副本或解除关联")
                return
            }
            when (LyricEditRules.reasonOf(lastLyricName)) {
                LyricEditRules.Reason.EMBEDDED -> {
                    toast(getString(R.string.lyric_edit_readonly))
                    return
                }
                // vtt/srt/txt 与 lrc 的格式不同，[LyricEditRules] 只懂方括号时间戳
                LyricEditRules.Reason.NOT_LRC -> {
                    toast(getString(R.string.lyric_edit_not_lrc))
                    return
                }
                // NO_SOURCE / null：需要实际读文件才知道，交给 saveOriginalLine 处理
                else -> Unit
            }
        }
        val et = android.widget.EditText(this).apply {
            hint = getString(
                if (isTranslation) R.string.lyric_edit_hint_translation
                else R.string.lyric_edit_hint_original
            )
            setText(current)
            setSelection(current.length)
            // 原文一行可能很长，允许两行显示；lrc 不允许真换行，保存时会压成空格
            maxLines = 3
        }
        val box = android.widget.FrameLayout(this).apply {
            val m = dp(20f)
            setPadding(m, dp(8f), m, 0)
            addView(
                et,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = AccentDialogBuilder(this)
            .setTitle(if (isTranslation) R.string.lyric_edit_translation else R.string.lyric_edit_original)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
        if (isTranslation) {
            dialog.setPositiveButton(R.string.ok) { _, _ ->
                if (lastSong?.uri != song.uri || lyricLines.getOrNull(pos) != line) {
                    toast("歌曲或歌词已更新，请重新选择")
                } else saveTranslatedLine(song, pos, et.text.toString().trim())
            }.show()
        } else {
            withLyricSource(song) { store, source ->
                if (source == null) {
                    toast("无法确认当前歌词文件，请刷新曲库或检查授权")
                    return@withLyricSource
                }
                if (!source.writable) dialog.setMessage("文件只读或由同名音频共用，修改将另存为副本。")
                dialog.setPositiveButton(if (source.writable) "保存" else "另存副本") { _, _ ->
                    saveOriginalLine(song, pos, line, et.text.toString().trim(), store, source)
                }.show()
            }
        }
    }

    /** 校对结果与原文绑定，留空删除当前行译文。 */
    private fun saveTranslatedLine(song: Song, pos: Int, text: String) {
        val sheet = translationPage?.takeIf { it.uri == song.uri.toString() && pageIsCurrent(it) } ?: return
        sheet.edit(pos, text)
        transFailedLines = transFailedLines.filter { it.first != pos }
        refreshTranslations(sheet)
        toast(getString(if (text.isEmpty()) R.string.trans_deleted else R.string.lyric_edit_saved))
    }

    private fun withLyricSource(
        song: Song, ready: (LyricStore, LyricStore.Source?) -> Unit
    ) {
        if (asrRunning) {
            toast("识别预览期间请先等待完成或取消识别")
            return
        }
        val ticket = ++lyricSourceTicket
        val label = lastLyricName
        val lines = lyricLines
        val lib = library
        val store = LyricStore(this, song.uri, savedTreeUris(), song)
        lyricTask({
            val ref = lib?.let { LibraryScanner.findLyric(song, it.lyrics) }
            val source = runCatching { store.source(label, ref) }.getOrNull()
            if (source != null) {
                val extra = LyricOffset.load(this, song.uri.toString())
                check(LyricOffset.applyToLines(SubtitleParser.parse(source.text), extra) == lines) {
                    "歌词已变化，请刷新后重试"
                }
            }
            source
        }) { source ->
            if (ticket == lyricSourceTicket && !LyricOffset.saving && !asrRunning &&
                lastSong?.uri == song.uri && lastLyricName == label && lyricLines === lines) {
                ready(store, source)
            }
        }
    }

    private fun saveOriginalLine(
        song: Song, pos: Int, line: SubtitleLine, text: String,
        store: LyricStore, source: LyricStore.Source
    ) {
        if (text.isEmpty()) {
            toast(getString(R.string.lyric_edit_empty))
            return
        }
        if (asrRunning || lastSong?.uri != song.uri || lastLyricName != source.name ||
            lyricLines.getOrNull(pos) != line) {
            toast("歌曲或歌词已更新，请重新选择")
            return
        }
        lyricTask({
            val src = source.text
            val entries = SubtitleParser.lrcEntries(SubtitleParser.normalizeBrackets(src))
            val entry = entries.getOrNull(pos)
            val extra = LyricOffset.load(this, song.uri.toString())
            check(entry != null && entry.startMs + extra == line.startMs && entry.text == line.text) {
                "歌词位置已变化，请重新选择这一行"
            }
            val bytes = source.document.editLine(entry.lineIndex, text)
            if (source.writable) {
                store.replace(source, bytes)
                getString(R.string.lyric_edit_saved)
            } else "已另存到${store.copy(bytes)}"
        }) { message ->
            if (source.writable && playbackService?.currentSongSafe()?.uri == song.uri) {
                playbackService?.reloadCurrentLyric()
            }
            toast(message)
        }
    }

    /**
     * 只重翻这一行（3.1.1）。
     *
     * 走与整首翻译完全相同的引擎与配置，只是 `lines` 里只有这一行 ——
     * 译文写回同一个缓存位置（行号 [pos]），所以其它行的译文完全不受影响。
     */
    private fun retranslateLine(pos: Int) {
        val line = lyricLines.getOrNull(pos) ?: return
        if (lastSong == null) return
        if (!hasTranslationConfig()) {
            toast(getString(R.string.trans_no_key))
            showTransSettingsDialog()
            return
        }
        if (translating) {
            toast(getString(R.string.trans_busy))
            return
        }
        if (line.text.isBlank()) return
        val sheet = translationPage ?: return
        translating = true
        btnTranslate.isEnabled = false
        btnTranslate.text = getString(R.string.translating)
        val payload = listOf(pos to line.text)
        val engine = translationEngine()
        val cfg = translationConfig()
        Thread {
            val result = try {
                engine.translate(payload, cfg)
            } catch (e: Exception) {
                EngineTranslationResult(emptyMap(), e.message ?: "未知错误")
            }
            runOnUiThread {
                translating = false
                if (::btnTranslate.isInitialized) {
                    btnTranslate.isEnabled = true
                    btnTranslate.text = getString(R.string.translate)
                }
                val got = result.translations[pos]
                if (got.isNullOrBlank()) {
                    toast(getString(R.string.lyric_retranslate_failed, result.error ?: ""))
                    return@runOnUiThread
                }
                if (!pageIsCurrent(sheet)) return@runOnUiThread
                sheet.merge(mapOf(pos to got), replace = true)
                refreshTranslations(sheet)
                // 该行原先在失败表里的话要移出去，否则下次整首翻译会再翻一遍
                transFailedLines = transFailedLines.filter { it.first != pos }
                toast(getString(R.string.lyric_retranslate_ok))
            }
        }.start()
    }

    /** 把某一行歌词滚到可视区域正中（点击歌词时用）。 */
    private fun centerLyricRow(pos: Int) {
        val lm = recyclerLyricFull.layoutManager as? LinearLayoutManager ?: return
        recyclerLyricFull.post {
            val h = lm.findViewByPosition(pos)?.height ?: dp(48f)
            val offset = ((recyclerLyricFull.height - h) / 2).coerceAtLeast(0)
            lm.scrollToPositionWithOffset(pos, offset)
            lastLyricUserScroll = System.currentTimeMillis()
        }
    }

    // ---------- 歌词页全屏（3.0.2）----------

    /** 歌词页是否处于全屏（隐藏标题与工具栏，让歌词占满）。 */
    private var lyricsFullscreen = false

    private fun showLyricLinks() {
        if (lyricLinkBusy) return toast("正在读取字幕，请稍候")
        val song = lastSong ?: return toast("请先播放要关联歌词的音轨")
        val manual = ManualLyrics(this)
        val linked = manual.get(song.uri)
        val choices = mutableListOf(
            if (linked == null) "选择歌词或字幕文件…" else "更换关联文件…",
            "草稿与备份"
        )
        if (linked != null) choices.add("解除关联，恢复自动匹配")
        AccentDialogBuilder(this)
            .setTitle("歌词与字幕 · " + song.title +
                (linked?.let { "\n已关联（只读）：" + it.displayName } ?: ""))
            .setItems(choices.toTypedArray()) { _, index ->
                when (index) {
                    0 -> {
                        pendingLyricAudio = song.uri.toString()
                        try {
                            // 文件提供方常把 LRC/VTT 标为通用二进制类型，选回后再校验。
                            lyricPicker.launch(arrayOf("*/*"))
                        } catch (_: android.content.ActivityNotFoundException) {
                            pendingLyricAudio = null
                            toast("系统文件选择器不可用")
                        }
                    }
                    1 -> showLyricRecovery(song)
                    2 -> lyricTask({ manual.unlink(song.uri) }) { toast("已恢复自动匹配") }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLyricOrigin() {
        val name = lastLyricName
        val label = when {
            lastSong == null -> "暂无歌曲"
            asrRunning && lastSong?.uri?.toString() == asrLiveUri -> "正在识别"
            playbackService?.lyricsLoading() == true -> "正在读取歌词"
            name?.startsWith(ManualLyrics.PREFIX) == true ->
                "手动 " + name.substringAfterLast('.').uppercase(Locale.ROOT) + " · 只读"
            lastSong?.let { ManualLyrics(this).get(it.uri) } != null ->
                if (name == null) "关联失效 · 暂无歌词" else "关联失效 · 已回退"
            name == LyricSourceRules.EMBEDDED_LABEL -> "内嵌歌词 · 只读"
            name == "识别歌词" -> "识别歌词 · 本机"
            name.isNullOrBlank() -> "暂无歌词"
            else -> "外置 " + name.substringAfterLast('.', "字幕").uppercase(Locale.ROOT)
        }
        findViewById<TextView>(R.id.lyricOrigin).apply {
            isEnabled = lastSong != null
            text = if (isEnabled) "$label  ·  关联字幕 / 草稿与备份  ›" else label
            contentDescription = listOfNotNull(name, text.toString()).distinct().joinToString("，")
        }
    }

    /** 进入/退出歌词全屏；退出入口是返回键与右下角浮动按钮。 */
    private fun setLyricsFullscreen(on: Boolean) {
        findViewById<View>(R.id.lyricOrigin).visibility = if (on) View.GONE else View.VISIBLE
        lyricsFullscreen = on
        findViewById<View>(R.id.lyricsHeaderRow).visibility =
            if (on) View.GONE else View.VISIBLE
        findViewById<View>(R.id.lyricsToolsRow).visibility =
            if (on) View.GONE else View.VISIBLE
        findViewById<View>(R.id.btnLyricsExitFull).visibility =
            if (on) View.VISIBLE else View.GONE
    }

    // ---------- 播放页 CD / 歌词 ----------

    private fun updateNowLyric(lyricIndex: Int) {
        if (playerImmersed) {
            currentLyricHighlight = lyricIndex
            updateImmersiveLyric()
            return
        }
        val newText: CharSequence = if (lyricIndex >= 0 && lyricIndex < lyricLines.size) {
            buildNowLyricText(lyricIndex)
        } else if (lyricLines.isNotEmpty() && lyricLines[0].startMs < 0) {
            // 静态歌词（无时间戳）：显示第一句，引导去全屏歌词页
            buildNowLyricText(0)
        } else {
            getString(R.string.no_lyric_now)
        }
        if (txtNowLyric.text?.toString() != newText.toString()) {
            txtNowLyric.text = newText
            txtNowLyric.alpha = 0f
            txtNowLyric.animate().alpha(1f).setDuration(220).start()
        }
    }

    private fun currentTranslations(): Map<Int, String> = visibleTranslations

    /**
     * 播放页中间那行：原文 + 译文两行（3.0.6）。
     *
     * 粉丝（B 站）：「中间的歌词显示，歌词识别功能+翻译后也只会显示日语，也看不懂
     * 感觉着实鸡肋啊，加个开关或者显示翻译后的歌词就好了」。
     *
     * 根因不是缺开关 —— 译文一直只给了**歌词页**的 LyricAdapter，
     * 播放页这行和沉浸歌词压根没查过译文缓存。这里补上。
     *
     * 有译文就显示（不必再要一个开关）：翻译本身已经是用户主动点的动作，
     * 翻完了却看不到等于白点。
     */
    private fun buildNowLyricText(idx: Int): CharSequence {
        val original = lyricLines.getOrNull(idx)?.text ?: return ""
        val trans = currentTranslations()[idx]
        if (trans.isNullOrBlank()) return original
        val sb = SpannableStringBuilder(original)
        sb.append("\n")
        val start = sb.length
        sb.append(trans)
        sb.setSpan(
            ForegroundColorSpan(getColor(R.color.text_hint)),
            start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.setSpan(
            RelativeSizeSpan(0.78f),
            start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    /**
     * 译文变化后刷新所有显示译文的位置（3.0.6）。
     *
     * 三个地方共用同一份译文：歌词页列表、播放页中间行、沉浸歌词。
     * 以前只刷第一个，所以粉丝看到的永远是「翻译好了但还是日语」。
     */
    private fun applyTranslations(map: Map<Int, String>) {
        visibleTranslations = map
        lyricAdapter.setTranslations(map)
        updateNowLyric(currentLyricHighlight)
    }

    private fun updateCdAnimation(playing: Boolean) {
        // 方形封面保持静止，避免旋转后裁切和阅读干扰。
        cdAnimator?.cancel()
        cdAnimator = null
        imgCd.rotation = 0f
    }

    private fun scrollToLyric(idx: Int) {
        if (idx < 0) return
        // 用户手动滑动后的冷却期内不自动回位（避免卡手，5 秒）
        if (System.currentTimeMillis() - lastLyricUserScroll < 5000) return
        val lm = recyclerLyricFull.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (idx < first || idx > last) {
            val target = idx
            recyclerLyricFull.post {
                // 平滑滚动回当前行（不再瞬时跳转）
                val scroller = object : androidx.recyclerview.widget.LinearSmoothScroller(this@MainActivity) {
                    override fun getVerticalSnapPreference(): Int =
                        androidx.recyclerview.widget.LinearSmoothScroller.SNAP_TO_START
                }
                scroller.targetPosition = target
                lm.startSmoothScroll(scroller)
            }
        }
    }

    // ---------- 播放页沉浸模式 ----------

    private fun scheduleImmersion() {
        if (page != Page.PLAYER) return
        immersionHandler.removeCallbacks(immersionRunnable)
        if (!prefs.getBoolean(KEY_IMMERSION_ENABLED, true)) return
        val seconds = prefs.getInt(KEY_IMMERSION_SECONDS, 5).coerceIn(3, 120)
        immersionHandler.postDelayed(immersionRunnable, seconds * 1000L)
    }

    private fun cancelImmersion() {
        immersionHandler.removeCallbacks(immersionRunnable)
    }

    /** 沉浸：隐藏顶部栏/进度/控制行，只留封面与歌词，封面放大；同时隐藏系统栏去除白边。 */
    private fun enterImmersion() {
        if (playerImmersed || page != Page.PLAYER) return
        playerImmersed = true
        for (v in listOf(playerHeader, seekBar, txtTime, txtTimeTotal, playerControlsMain, playerControlsExtra, playerControlsSeek)) {
            v.animate().alpha(0f).setDuration(250).withEndAction {
                if (playerImmersed) v.visibility = View.INVISIBLE
            }
        }
        imgCd.animate().scaleX(1.22f).scaleY(1.22f).setDuration(320).setInterpolator(softBounce).start()
        // 隐藏系统状态栏/导航栏，消除上下白边
        try {
            androidx.core.view.WindowCompat.getInsetsController(window, viewPlayer)?.apply {
                systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        } catch (_: Exception) {
        }
        // 3.1.4：沉浸时保持屏幕常亮（B站「厍子Sama」）。
        //
        // 用 FLAG_KEEP_SCREEN_ON 而不是 WakeLock：前者只在本窗口可见时生效、
        // 退出页面/切后台自动失效，不需要权限，也不会因为忘记释放而漏电。
        applyKeepScreenOn(true)
        // 切换为多行沉浸歌词
        txtNowLyric.visibility = View.GONE
        txtImmersiveLyric.visibility = View.VISIBLE
        updateImmersiveLyric()
        // 隐藏底部导航（发现/音乐库）
        //
        // ⚠️ 3.1.5：不再依赖 `animate().withEndAction { GONE }`。
        //
        // 那个回调在 Activity 不可见时（切后台、分屏、转屏）不保证执行 ——
        // 于是导航会停在「VISIBLE 但 alpha=0」的状态，回前台再随便点一下就翻回可见，
        // 这就是「切回桌面再回来，底部多出一层悬浮」的另一半原因。
        // 现在淡出照旧（观感不变），但 GONE 由 [syncBottomNavVisibility] 保证执行。
        bottomNav.animate().alpha(0f).setDuration(250).start()
        syncBottomNavVisibility()
    }

    /** 退出沉浸：恢复全部控件与系统栏。 */
    private fun exitImmersion() {
        if (!playerImmersed) return
        playerImmersed = false
        for (v in listOf(playerHeader, seekBar, txtTime, txtTimeTotal, playerControlsMain, playerControlsExtra, playerControlsSeek)) {
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).setDuration(200).start()
        }
        imgCd.animate().scaleX(1f).scaleY(1f).setDuration(250).setInterpolator(softBounce).start()
        // 3.1.4：退出沉浸即恢复系统熄屏策略
        applyKeepScreenOn(false)
        try {
            androidx.core.view.WindowCompat.getInsetsController(window, viewPlayer)
                ?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } catch (_: Exception) {
        }
        txtImmersiveLyric.visibility = View.GONE
        txtNowLyric.visibility = View.VISIBLE
        // ⚠️ 3.1.5：不能无条件 `bottomNav.visibility = VISIBLE`。
        //
        // 沉浸只发生在播放页，而播放页本来就不该有底部导航（见 [BottomNavRules]）。
        // 原来这行会把导航强行放回来，且它是玻璃背景 —— 会把下层的播放页控件
        // 糊进自己的背景里，看起来就是「多出一层悬浮图标、和播放页图标撞位置」。
        // 现在交给统一判定：该显示才显示。
        syncBottomNavVisibility()
    }

    /**
     * 沉浸时是否保持屏幕常亮（3.1.4，B站「厍子Sama」）。
     *
     * 用窗口 [android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON] 而不是 WakeLock：
     * - 只需本窗口可见即生效，切后台/退出页面自动失效，**不需要权限**
     * - 不需要成对释放，也不存在「忘记 release 导致一直亮屏耗电」的风险
     *
     * @param on true = 进入沉浸时按设置决定是否常亮；false = 无条件清除
     */
    private fun applyKeepScreenOn(on: Boolean) {
        val keep = on && prefs.getBoolean(KEY_IMMERSION_KEEP_SCREEN_ON, true)
        try {
            if (keep) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 沉浸歌词：显示当前行 ± 前后一行（共三行）。
     *
     * 3.0：**当前行做突出显示**。此前三行只是 `joinToString("\n")` 拼在一个 TextView 里，
     * 全行同色同样式，看不出正在唱哪一句（弱志反馈「当前播放歌词没有进行突出显示，观感不好」）。
     * 改用 [SpannableStringBuilder] 逐行上样式：当前行 = 主题色 + 加粗 + 字号放大，
     * 上下两行 = 次级灰（[R.color.text_normal]）不抢焦点。
     */
    /**
     * 刷新「声道反转」按钮的显隐与选中态（3.0.3）。
     *
     * 显隐读设置（默认隐藏）；选中态读共享开关 —— 开启时用主题色标出来，
     * 否则和普通工具按钮同色，用户看不出当前是「已反转」还是「没反」。
     */
    /** 列表少于此数时不显示索引条（几条歌单用不着导航，白占地方）。 */
    private val alphaIndexMinItems = 8

    /**
     * 取首字母规则（3.1：与排序**同源**）。
     *
     * ## 为什么不再用 AlphabeticIndex
     *
     * 3.0.8 用的是 `android.icu.text.AlphabeticIndex` 分桶，而排序走 `Collator` ——
     * 两套规则对「汉字该排在哪」的判断相反（实测：Collator 把汉字全排在拉丁字母之后，
     * 而 AlphabeticIndex 把「爱」分到 A 区）。于是滑动索引条只能在汉字那一小段里跳，
     * 「排在最下面的字母首字符定位不到」（爱发电用户反馈）。
     *
     * 现在两者都从 [NameOrder] 的拼音排序键派生：先转拼音 → 取首字母。
     * 排序按这个键比较，索引条按这个键取字母，**物理上不可能再不一致**。
     *
     * 单测里 [NameOrder.pinyinProvider] 为 null 时退化为原串，中文全归 `#`，
     * 此时 [AlphaIndexRules.hasUsefulIndex] 会判否、不显示索引条（可接受）。
     */
    private fun sortedLetterOf(): (String) -> Char {
        return { name -> NameOrder.letterOf(name) }
    }

    /**
     * 刷新右边缘的首字母索引条（3.0.4）。
     *
     * @param names 列表里显示的名字（顺序与 adapter 一致）
     * @param skipFirst 首项是否为「虚拟固定项」——歌单网格首项恒为「全部歌曲」，
     *        它不是歌单，不该参与分桶，但它的存在会让真实歌单的下标整体 +1。
     */
    private fun refreshAlphaIndex(
        names: List<String>,
        skipFirst: Boolean,
        forceRecycler: RecyclerView? = null
    ) {
        val bar = findViewById<AlphaIndexBar>(R.id.alphaIndexBar)
        val bubble = findViewById<TextView>(R.id.alphaBubble)
        // 树形模式下强制用 recyclerPlaylists（此时歌手列表不可见，不能按 seg 判断）
        val rv = forceRecycler
            ?: if (segArtistsShown()) recyclerArtists else recyclerPlaylists
        bubble.visibility = View.GONE
        // 3.0.4：开关默认关（弱志：默认加上观感不好）。
        // 3.0.6：树形目录不再整体禁用 —— 弱志 2026-11-04：「树形歌单按名称排序也可以加上字母导航」。
        // 树形是层级浏览，但**当前这一层**若按名称排，字母表对它是有效的（跳到该字母的节点）。
        // 由 refreshTree() 传当前层节点名驱动；是否显示仍由下面的「按名称排序」门控决定。
        if (!prefs.getBoolean(KEY_ALPHA_INDEX, false)) {
            bar.visibility = View.GONE
            applyAlphaPadding(rv, false)
            return
        }
        // 3.0.6：歌单网格 / 树形目录**只在「按名称排序」下**显示字母导航。
        //
        // 弱志 2026-11-04：「明明有按名称排序，没必要给默认排序加字母导航，应该给按名称排序加才对」。
        // 这是对的 —— 四种排序里只有「按名称」是真的字母序：
        //   默认顺序 = 用户拖过的顺序（拖过就不是名字序了）
        //   按最近播放 = 按时间
        //   随机 = 随机
        // 后三者挂字母条都是「点 Z 跳过去看到别的名字」，自相矛盾（3.0.5 已在随机下隐藏，现补齐）。
        // 歌手列表按名字排，始终有效，不做限制。
        if (!segArtistsShown()) {
            val sortMode = prefs.getString(KEY_PLAYLIST_SORT, SORT_DEFAULT) ?: SORT_DEFAULT
            if (sortMode != SORT_NAME) {
                bar.visibility = View.GONE
                applyAlphaPadding(rv, false)
                return
            }
        }
        val offset = if (skipFirst) 1 else 0
        val pool = if (skipFirst) names.drop(1) else names
        if (pool.size < alphaIndexMinItems) {
            bar.visibility = View.GONE
            applyAlphaPadding(rv, false)
            return
        }
        val letterOf = sortedLetterOf()
        val index = AlphaIndexRules.buildIndex(pool, letterOf)
        if (!AlphaIndexRules.hasUsefulIndex(index)) {
            bar.visibility = View.GONE
            applyAlphaPadding(rv, false)
            return
        }
        // 记住「第几个字母 → 列表下标」，拖动回调里按它滚动
        val targets = index.map { it.second + offset }
        bar.setLetters(
            index.map { it.first },
            ThemeManager.accent(this),
            getColor(R.color.text_hint)
        )
        bar.contentDescription = getString(R.string.alpha_index)
        bar.onLetterChange = { i, letter ->
            // 微信式：拖动经过就跳转 + 中央气泡显示当前字母
            bubble.text = letter.toString()
            bubble.visibility = View.VISIBLE
            targets.getOrNull(i)?.let { target ->
                (rv.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(target, 0) ?: rv.scrollToPosition(target)
            }
        }
        bar.onTouchStateChange = { active ->
            if (!active) bubble.visibility = View.GONE
        }
        bar.visibility = View.VISIBLE
        applyAlphaPadding(rv, true)
    }

    /**
     * 索引条可见时的处理（3.0.8 改）。
     *
     * ⚠️ 3.0.8 之前这里会 `setPadding(..., paddingEnd = 22dp)` 给字母条腾地方，
     * 结果粉丝反馈「开启首字母导航会把网格图标往左边挤，看着不太美观」——
     * 列表可用宽度一变，GridLayoutManager 重新均分，卡片变窄；
     * 而 [GridSpacingDecoration] 把间距全留在卡片之间（最后一列右侧为 0），
     * 于是整个网格缩到左边，右边空出一条 padding。
     *
     * 现在改成**不动列表布局**：字母条是浮层，[AlphaIndexBar] 自带半透明底，
     * 压在卡片上也看得清 —— 这也是微信通讯录 / salt player 的做法。
     * 网格位置与卡片尺寸完全不受字母条影响。
     */
    private fun applyAlphaPadding(rv: RecyclerView, indexed: Boolean) {
        // 3.0.8 起字母条是浮层，**不再改动列表布局**，所以这里只做一件事：
        // 清理历史残留。3.0.8 之前装过的用户，列表上可能还留着旧版加的
        // 22dp paddingEnd —— 不清掉的话网格始终偏左（开着索引条时也要清，
        // 因为现在已经不需要为字母条腾位置了）。
        if (rv.paddingEnd != 0) {
            rv.setPadding(rv.paddingLeft, rv.paddingTop, 0, rv.paddingBottom)
            applyPlaylistGridDensity()
        }
    }

    /**
     * 应用「显示歌单/歌手切换栏」开关（3.0.4）。
     *
     * 关掉时要做两件补偿，否则会丢功能：
     * 1. 强制切回歌单视图 —— 歌手列表的唯一入口就是这条切换栏；
     * 2. 把排序入口从切换栏里挪到搜索行（[R.id.btnSortInline]），
     *    否则整行隐藏后用户再也打不开「歌单排序」。
     */
    private fun applyLibrarySegRow() {
        val row = findViewById<View>(R.id.libSegRow) ?: return
        val show = prefs.getBoolean(KEY_LIB_SEG_ROW, true)
        row.visibility = if (show) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnSortInline).visibility =
            if (show) View.GONE else View.VISIBLE
        if (!show && segArtistsShown()) {
            // 歌手列表不可达了：切回歌单，避免停在一个再也进不去的视图上
            showSegment(true)
        }
    }

    /** 封面是否完整显示（3.0.5）：false = 裁满（默认），true = fitCenter 不裁切。 */
    private fun coverFullImage(): Boolean = prefs.getBoolean(KEY_COVER_FIT, false)

    /** 歌曲排序方式（3.0.6）。返回值见 [SongSorter]。 */
    private fun songSortMode(): String =
        prefs.getString(KEY_SONG_SORT, SongSorter.NONE) ?: SongSorter.NONE

    /** 歌曲排序是否倒序（3.0.6）。 */
    private fun songSortDesc(): Boolean = prefs.getBoolean(KEY_SONG_SORT_DESC, false)

    /**
     * 对歌曲列表应用用户选择的排序（3.0.6）。
     *
     * 只作用在**展示层**，不改任何持久化数据：
     * - 文件夹歌单的拖拽顺序（`playlist_order_*`）仍是原始依据，排序只是换个看法；
     * - 想让拖拽顺序生效，把排序设成「不排序」即可。
     */
    private fun applySongSort(songs: List<Song>): List<Song> {
        val mode = songSortMode()
        if (mode == SongSorter.NONE) return songs
        return SongSorter.sort(songs, mode, songSortDesc(), AddedTimeStore.load(this))
    }

    /**
     * 把「封面上显示歌曲数」开关下发到两处歌单网格（3.0.6）。
     *
     * 音乐库页的网格与「歌单」tab 的网格共用同一套偏好 —— 用户对这个的印象是一个整体。
     */
    private fun applyCoverCountBadge() {
        val on = prefs.getBoolean(KEY_COVER_COUNT, true)
        if (::gridAdapter.isInitialized) gridAdapter.setShowCount(on)
        if (::playlistsPageAdapter.isInitialized) playlistsPageAdapter.setShowCount(on)
    }

    /**
     * 设置里改了排序后，当前正开着的歌单立刻重排（3.0.6）。
     *
     * 不重绑的话，用户点完「确定」回到歌单页发现顺序没变，会以为设置没生效
     * （下次进歌单才变 —— 这种"要退出去再进来"的体验很劝退）。
     */
    private fun refreshCurrentPlaylistSongs() {
        if (page != Page.PLAYLIST) return
        val name = txtPlaylistTitle.text.toString()
        if (name.isEmpty()) return
        if (playlistIsCustom) {
            bindPlaylist(Playlist(name, resolveUris(CustomPlaylistStore.uris(this, name))), isCustom = true)
        } else {
            val pl = library?.playlists?.firstOrNull { it.name == name } ?: return
            bindPlaylist(pl, isCustom = false)
        }
    }

    /** 顶部标题栏档位：0 完整（默认）/ 1 精简 / 2 极简。 */
    private fun libHeaderStyle(): Int = prefs.getInt(KEY_LIB_HEADER, 0).coerceIn(0, 2)

    /**
     * 按档位调整音乐库顶部栏（3.0.4）。
     *
     * 粉丝反馈「最上方的固定栏占据面积太大，明显挤压了文件夹的显示」。
     * 三档只改「标题 / 副标题 / 边距」，**搜索行与其右侧的设置按钮永远保留** ——
     * 设置弹窗全工程只有 btnSettings 这一处入口，藏掉就再也进不去设置。
     */
    private fun applyLibraryHeader() {
        if (!::txtLibrarySubtitle.isInitialized) return
        val title = findViewById<TextView>(R.id.txtLibraryTitle)
        val searchRow = findViewById<android.widget.LinearLayout>(R.id.libSearchRow)
        val pageView = findViewById<android.widget.LinearLayout>(R.id.pageLibrary)
        fun setRowTopMargin(px: Int) {
            val lp = searchRow.layoutParams as android.widget.LinearLayout.LayoutParams
            lp.topMargin = px
            searchRow.layoutParams = lp
        }
        when (libHeaderStyle()) {
            0 -> {
                title.visibility = View.VISIBLE
                title.textSize = 30f
                txtLibrarySubtitle.visibility = View.VISIBLE
                setRowTopMargin(dp(16f))
                pageView.setPadding(dp(20f), dp(20f), dp(20f), dp(20f))
            }
            1 -> {
                title.visibility = View.VISIBLE
                title.textSize = 22f
                txtLibrarySubtitle.visibility = View.GONE
                setRowTopMargin(dp(8f))
                pageView.setPadding(dp(16f), dp(10f), dp(16f), dp(12f))
            }
            else -> {
                title.visibility = View.GONE
                txtLibrarySubtitle.visibility = View.GONE
                setRowTopMargin(0)
                pageView.setPadding(dp(16f), dp(6f), dp(16f), dp(12f))
            }
        }
        searchRow.requestLayout()
        pageView.requestLayout()
    }

    /**
     * 声道反转按钮的**选中态**（3.0.3 / 3.0.7 改）。
     *
     * 显隐不再由这里决定 —— 3.0.7 起工具行的「有哪些、什么顺序」统一由
     * [applyPlayerTools] 按用户自定义配置重建，这里只负责上色。
     */
    private fun applyChannelFlipButton() {
        val btn = playerToolView(TOOL_CHANNEL_FLIP) ?: return
        val on = prefs.getBoolean(MediaPlaybackService.KEY_CHANNEL_FLIP, false)
        btn.imageTintList = android.content.res.ColorStateList.valueOf(
            if (on) ThemeManager.accent(this) else getColor(R.color.text_normal)
        )
    }

    /** 桌面歌词按钮的选中态（3.0.7）。 */
    private fun applyDesktopLyricsButton() {
        val btn = playerToolView(TOOL_DESKTOP_LYRICS) ?: return
        val on = prefs.getBoolean(KEY_DESKTOP_ON, false)
        btn.imageTintList = android.content.res.ColorStateList.valueOf(
            if (on) ThemeManager.accent(this) else getColor(R.color.text_normal)
        )
    }

    // ---------- 播放页工具行自定义（3.0.7）----------
    //
    // 弱志 2026-11-09：「播放页图标这条，我记得之前更新声道反转的时候跟你说过
    // 做成导航栏那种的，但是你只是做成了个开关」—— 那次只给了声道反转一个总开关，
    // 不是他要求的「像导航栏一样可自定义」。这里按 [showNavDialog] 同一套模式补上：
    // 勾选有哪些、上下调整顺序，配置存 prefs。

    /**
     * 工具项视图缓存（3.0.7.1）。
     *
     * 重建工具行靠「全部移除 + 按序 addView」，但按钮一旦被移出视图树，
     * findViewById 就再也找不到它了。所以首次（还在树里时）必须抓下来长期持有。
     */
    private val playerToolViews = mutableMapOf<String, ImageButton>()

    /**
     * 取工具按钮（3.0.7.1）。
     *
     * 一律走缓存：按钮被移出视图树后 findViewById 就失效了，而工具行
     * 自定义面板允许用户把任意一项取消勾选（也就是彻底移出树）。
     * 走缓存才能保证「用户隐藏了某个按钮」时，切换播放模式、切歌等
     * 后续刷新逻辑不会因为拿到 null 而崩溃。
     */
    private fun playerToolView(tool: String): ImageButton? {
        playerToolViews[tool]?.let { return it }
        val v = findViewById<ImageButton>(playerToolViewId(tool)) ?: return null
        playerToolViews[tool] = v
        return v
    }

    /** 工具项 id（存 prefs 用，顺序即显示顺序）。 */
    private val playerToolIds = listOf(
        TOOL_TIMER, TOOL_PLAY_MODE, TOOL_QUEUE, TOOL_LYRICS,
        TOOL_VIDEO, TOOL_CHANNEL_FLIP, TOOL_DESKTOP_LYRICS
    )

    private fun playerToolViewId(tool: String): Int = when (tool) {
        TOOL_TIMER -> R.id.btnTimer
        TOOL_PLAY_MODE -> R.id.btnPlayMode
        TOOL_QUEUE -> R.id.btnQueue
        TOOL_LYRICS -> R.id.btnLyricsIcon
        TOOL_VIDEO -> R.id.btnVideo
        TOOL_CHANNEL_FLIP -> R.id.btnChannelFlip
        else -> R.id.btnDesktopLyrics
    }

    private fun playerToolLabel(tool: String): Int = when (tool) {
        TOOL_TIMER -> R.string.timer
        TOOL_PLAY_MODE -> R.string.tool_play_mode
        TOOL_QUEUE -> R.string.queue
        TOOL_LYRICS -> R.string.tool_lyrics
        TOOL_VIDEO -> R.string.video_btn
        TOOL_CHANNEL_FLIP -> R.string.tool_channel_flip
        else -> R.string.desktop_lyrics_label
    }

    /**
     * 当前工具行配置（有序）。
     *
     * 未设置过（老用户）时：保留 3.0.7 之前的表现 —— 定时/播放模式/队列/歌词四个常显，
     * 声道反转沿用旧开关 [KEY_SHOW_CHANNEL_FLIP]，视频按钮仍在、但只对视频文件显示。
     * **桌面歌词默认不显示**（新增项，不能突然挤进老用户的工具行）。
     */
    private fun playerToolOrder(): MutableList<String> {
        val saved = prefs.getString(KEY_PLAYER_TOOLS, null)
        if (saved != null) {
            return saved.split(",").filter { it in playerToolIds }.toMutableList()
        }
        val def = mutableListOf(TOOL_TIMER, TOOL_PLAY_MODE, TOOL_QUEUE, TOOL_LYRICS, TOOL_VIDEO)
        if (prefs.getBoolean(KEY_SHOW_CHANNEL_FLIP, false)) def.add(TOOL_CHANNEL_FLIP)
        return def
    }

    private fun savePlayerTools(order: List<String>) {
        prefs.edit().putString(KEY_PLAYER_TOOLS, order.joinToString(",")).apply()
        // 老开关同步一次：面板里取消勾选声道反转后，旧键也该跟着关，
        // 否则下次（未保存过配置的机型）还会按旧键显示出来。
        prefs.edit()
            .putBoolean(KEY_SHOW_CHANNEL_FLIP, order.contains(TOOL_CHANNEL_FLIP))
            .apply()
    }

    /**
     * 按配置重建工具行（3.0.7）。
     *
     * 做法与导航栏一致：**全部移除再按顺序加回**。
     * 直接改 visibility 做不到「换顺序」，而 LinearLayout 里的子 View 顺序就是显示顺序。
     *
     * ⚠️ 用 [android.widget.LinearLayout.LayoutParams] 显式给 `weight=1`：
     * 这是 `PlayerTool` 样式的核心（`layout_width=0dp` + `weight=1` 才能均分整行），
     * 重新 addView 时若用默认 params 会全部挤在左边。
     */
    private fun applyPlayerTools() {
        val row = findViewById<android.widget.LinearLayout>(R.id.playerControlsExtra) ?: return
        val order = playerToolOrder()
        // ⚠️ 必须先抓视图、再清空（3.0.7 真机「点一下立马闪退」的根因）。
        // 顺序反过来就是死局：removeAllViews 之后这些按钮已经不在视图树里，
        // findViewById 全部返回 null —— 一个按钮都加不回去，onCreate 随后
        // 去查 btnPlayMode 也拿到 null，直接 NPE 崩在启动。
        //
        // ⚠️ 3.0.7.2：这里**不能**用 `playerToolViews.isEmpty()` 当守卫。
        // onCreate 里先给队列/歌词/声道反转/桌面歌词绑监听时，[playerToolView]
        // 已经预热了一部分缓存；轮到本函数时缓存非空、守卫直接跳过，于是
        // 「定时」「播放模式」「视频」这三项永远抓不到 —— 被 removeAllViews
        // 摘掉后再也加不回来，界面上就是「面板里勾着、工具行上没有」
        // （粉丝 2026-11-10 反馈「定时播放没了」）。改为逐项补缺。
        for (tool in playerToolIds) {
            if (playerToolViews[tool] == null) {
                findViewById<ImageButton>(playerToolViewId(tool))?.let { playerToolViews[tool] = it }
            }
        }
        row.removeAllViews()
        for (tool in order) {
            val v = playerToolViews[tool] ?: continue
            (v.parent as? android.view.ViewGroup)?.removeView(v)
            row.addView(
                v,
                android.widget.LinearLayout.LayoutParams(0, dp(48f), 1f)
            )
            // 视频按钮的顺序由用户定，但「是否对当前歌显示」仍由文件类型决定
            v.visibility = if (tool == TOOL_VIDEO) {
                if (isVideoFile(lastSong?.uri)) View.VISIBLE else View.GONE
            } else {
                View.VISIBLE
            }
        }
        applyChannelFlipButton()
        applyDesktopLyricsButton()
    }

    /**
     * 只刷新视频按钮的显隐（3.0.7）。
     *
     * 为什么要单独一个函数：切歌时要知道「这首歌是不是视频」，
     * 但这个判断**不能**直接写 visibility —— 用户可能压根没把视频按钮加进工具行。
     * 所以先看配置里有没有，再看文件类型。
     */
    private fun updateVideoToolVisibility() {
        // 3.0.7.1：同样要容忍「用户把视频按钮从工具行里去掉」的情况
        val btn = playerToolView(TOOL_VIDEO) ?: return
        val wanted = playerToolOrder().contains(TOOL_VIDEO)
        btn.visibility = if (wanted && isVideoFile(lastSong?.uri)) View.VISIBLE else View.GONE
    }

    /**
     * 工具行自定义面板（3.0.7）。交互与「导航栏」弹窗完全一致：
     * 每项一行，右侧开关控制显隐，勾上后可用 ↑↓ 调整顺序。
     */
    private fun showPlayerToolsDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
        }
        val order = playerToolOrder()

        fun render() {
            box.removeAllViews()
            playerToolIds.forEach { tool ->
                val visible = order.contains(tool)
                val row = android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                row.addView(android.widget.TextView(this@MainActivity).apply {
                    text = getString(playerToolLabel(tool))
                    textSize = 15f
                    setTextColor(getColor(if (visible) R.color.text_primary else R.color.text_hint))
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                if (visible) {
                    val idx = order.indexOf(tool)
                    if (idx > 0) {
                        row.addView(android.widget.Button(this@MainActivity).apply {
                            text = getString(R.string.nav_move_up)
                            setOnClickListener {
                                val j = order.indexOf(tool)
                                order.removeAt(j); order.add(j - 1, tool)
                                savePlayerTools(order); applyPlayerTools(); render()
                            }
                        })
                    }
                    if (idx < order.size - 1) {
                        row.addView(android.widget.Button(this@MainActivity).apply {
                            text = getString(R.string.nav_move_down)
                            setOnClickListener {
                                val j = order.indexOf(tool)
                                order.removeAt(j); order.add(j + 1, tool)
                                savePlayerTools(order); applyPlayerTools(); render()
                            }
                        })
                    }
                }
                row.addView(android.widget.Switch(this@MainActivity).apply {
                    isChecked = visible
                    setOnCheckedChangeListener { _, checked ->
                        if (checked && !order.contains(tool)) {
                            order.add(tool)
                        } else if (!checked && order.contains(tool)) {
                            order.remove(tool)
                        }
                        savePlayerTools(order); applyPlayerTools(); render()
                    }
                })
                box.addView(row)
            }
            box.addView(android.widget.TextView(this@MainActivity).apply {
                text = getString(R.string.player_tools_hint)
                textSize = 12f
                setTextColor(getColor(R.color.text_hint))
                setPadding(0, dp(10f), 0, 0)
            })
        }
        render()
        AccentDialogBuilder(this)
            .setTitle(R.string.player_tools_title)
            .setView(box)
            .setNegativeButton(R.string.close, null)
            .show()
    }

    /** 沉浸歌词显示几行：1（默认，只看当前）或 3（当前 + 上下各一）。 */
    private fun immersionLines(): Int =
        if (prefs.getInt(KEY_IMMERSION_LINES, 1) >= 3) 3 else 1

    private fun updateImmersiveLyric() {
        if (lyricLines.isEmpty()) {
            txtImmersiveLyric.text = ""
            return
        }
        val idx = currentLyricHighlight.coerceIn(0, lyricLines.size - 1)
        val sb = SpannableStringBuilder()
        val accent = ThemeManager.accent(this)
        // 3.0.3：`idleColor` 以前硬写 getColor(R.color.text_normal) —— 用户自设的
        // 「非当前歌词颜色」在沉浸里完全不起作用（粉丝报的就是这个）。
        // 现在：用户显式设过 → 用他的；没设过且封面背景开启 → 用提亮色（压 70% 黑遮罩才看得清）。
        val savedIdle = prefs.getInt(KEY_LYRIC_IDLE_COLOR, IDLE_DEFAULT)
        val idleColor = when {
            savedIdle != IDLE_DEFAULT -> savedIdle
            coverBgEnabled() && currentCoverBmp != null ->
                getColor(R.color.cover_lyric_idle_on_photo)
            else -> getColor(R.color.text_normal)
        }
        // 3.0.3：行数可设（粉丝反馈三行看着难受）；1 行时只渲染当前行
        val span = if (immersionLines() == 1) 0 else 1
        var first = true
        for (i in idx - span..idx + span) {
            if (i !in lyricLines.indices) continue
            if (!first) sb.append("\n")
            first = false
            val text = lyricLines[i].text
            val start = sb.length
            sb.append(text)
            val end = sb.length
            if (end <= start) continue
            if (i == idx) {
                // 当前行：主题色 + 加粗 + 放大 —— 三者叠加，任何主题色下都拉得开层次
                sb.setSpan(
                    ForegroundColorSpan(accent), start, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    StyleSpan(Typeface.BOLD), start, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    RelativeSizeSpan(1.12f), start, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else {
                sb.setSpan(
                    ForegroundColorSpan(idleColor), start, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            // 3.0.6：译文单独一行、小一号、用提示色 —— 粉丝反馈沉浸里也只看得到日语
            val tr = currentTranslations()[i]
            if (!tr.isNullOrBlank()) {
                sb.append("\n")
                val ts = sb.length
                sb.append(tr)
                sb.setSpan(
                    ForegroundColorSpan(transColor()), ts, sb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    RelativeSizeSpan(if (i == idx) 0.82f else 0.78f), ts, sb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        txtImmersiveLyric.text = sb
    }

    /** 译文颜色（3.0.6）：封面背景开启时用提亮色，否则用提示色。 */
    private fun transColor(): Int =
        if (coverBgEnabled() && currentCoverBmp != null) {
            getColor(R.color.cover_text_hint_on_photo)
        } else {
            getColor(R.color.text_hint)
        }

    /** 视频页全屏：隐藏系统状态栏/导航栏，画面区域最大化（1.31 收窄视频四周留白）。 */
    private fun enterVideoImmersive() {
        if (videoImmersive) return
        videoImmersive = true
        try {
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)?.apply {
                systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        } catch (_: Exception) {
        }
    }

    /** 离开视频页：恢复系统栏。 */
    private fun exitVideoImmersive() {
        if (!videoImmersive) return
        videoImmersive = false
        try {
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                ?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } catch (_: Exception) {
        }
    }

    // ---------- 定时 / 设置 ----------

    private fun showSleepDialog() {
        val options = arrayOf(
            getString(R.string.sleep_15),
            getString(R.string.sleep_30),
            getString(R.string.sleep_45),
            getString(R.string.sleep_60),
            getString(R.string.sleep_90),
            getString(R.string.sleep_120),
            getString(R.string.sleep_cancel)
        )
        val minutes = intArrayOf(15, 30, 45, 60, 90, 120, 0)
        AccentDialogBuilder(this)
            .setTitle(R.string.sleep_title)
            .setItems(options) { _, which ->
                val m = minutes[which]
                val svc = playbackService ?: return@setItems
                if (m <= 0) {
                    svc.cancelSleepTimer()
                    toast(getString(R.string.sleep_cancelled))
                } else {
                    svc.setSleepTimer(m)
                    toast(getString(R.string.sleep_set, m))
                }
            }
            .show()
    }

    private fun scanFolderLabel(root: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(root) }.getOrNull()
            ?: return root.toString()
        val volume = id.substringBefore(':')
        val storage = when {
            root.authority != "com.android.externalstorage.documents" -> return "${root.authority} / $id"
            volume == "primary" -> getString(R.string.scan_folder_internal)
            else -> volume
        }
        val path = id.substringAfter(':', "").trim('/')
        return if (path.isEmpty()) storage else "$storage / $path"
    }

    private fun showScanFoldersDialog() {
        val roots = savedTreeUris()
        val builder = AccentDialogBuilder(this)
            .setTitle(R.string.manage_scan_folders)
            .setNegativeButton(R.string.close, null)
        if (roots.isEmpty()) {
            builder.setMessage(R.string.manage_scan_folders_empty).show()
            return
        }
        val content = layoutInflater.inflate(R.layout.dialog_scan_folders, null)
        val rows = content.findViewById<android.widget.LinearLayout>(R.id.scanFolderRows)
        val dialog = builder.setView(content)
            .setNeutralButton(R.string.remove_scan_folders_all, null)
            .create()

        fun confirmRemoval(root: Uri?) {
            val message = if (root == null) {
                getString(R.string.remove_scan_folders_confirm, roots.size)
            } else {
                getString(R.string.remove_scan_folder_confirm, scanFolderLabel(root))
            }
            val action = if (root == null) R.string.remove_scan_folders_all else R.string.remove_scan_folder
            AccentDialogBuilder(this)
                .setTitle(R.string.manage_scan_folders)
                .setMessage(message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(action) { _, _ ->
                    // 歌手加载完成也会把旧库的数据写回列表。
                    if (scanning || cacheLoading || artistLoading) {
                        toast(getString(R.string.manage_scan_folders_busy))
                        return@setPositiveButton
                    }
                    dialog.dismiss()
                    if (savedTreeUris() != roots) {
                        showScanFoldersDialog()
                        return@setPositiveButton
                    }
                    val remaining = if (root == null) emptyList() else roots.filterNot { it == root }
                    applyScanFolderRemoval(remaining)
                }
                .show()
        }

        for (root in roots) {
            val row = layoutInflater.inflate(R.layout.item_scan_folder, rows, false)
            val path = scanFolderLabel(root)
            row.findViewById<TextView>(R.id.txtScanFolderPath).text = path
            row.findViewById<Button>(R.id.btnRemoveScanFolder).apply {
                contentDescription = getString(R.string.remove_scan_folder_named, path)
                setOnClickListener { confirmRemoval(root) }
            }
            rows.addView(row)
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { confirmRemoval(null) }
    }

    private fun applyScanFolderRemoval(remaining: List<Uri>) {
        val editor = prefs.edit().remove(KEY_TREE)
        if (remaining.isEmpty()) editor.remove(KEY_TREES)
        else editor.putString(KEY_TREES, remaining.joinToString(","))
        editor.apply()
        LibraryCache.clearAsync(applicationContext)

        // 先清掉旧库，避免剩余目录为空或扫描失败时仍能从旧列表进入已移除的歌曲。
        fullLibrary = null
        library = null
        if (segArtistsShown()) showSegment(true)
        onLibraryReady()
        discoverSongs = emptyList()
        discoverAdapter.submit(emptyList())
        findViewById<View>(R.id.discoverPrimary).visibility = View.GONE
        findViewById<View>(R.id.txtDiscoverMore).visibility = View.GONE
        updateDiscoverSubtitle()
        etSearch.setText("")
        currentSongs = emptyList()
        songAdapter.submit(emptyList())
        favoriteSongs = emptyList()
        favoritesAdapter.submit(emptyList())
        refreshPlaylistsPage()
        refreshVideoList()
        queueSourcePage = null

        if (remaining.isEmpty()) toast(getString(R.string.scan_folders_removed))
        else scanLibrary()
    }

    private fun showSettingsDialog() {
        val view = layoutInflater.inflate(R.layout.settings_dialog, null)
        // 弹窗不在 Activity view tree 内，单独应用主题色（BtnStyle 按钮背景）
        tintAccentViews(view, android.content.res.ColorStateList.valueOf(ThemeManager.accent(this)))
        val chkAutoScan = view.findViewById<CheckBox>(R.id.chkAutoScan)
        val chkAutoTrans = view.findViewById<CheckBox>(R.id.chkAutoTrans)
        view.findViewById<Button>(R.id.btnLinkLyrics).setOnClickListener { showLyricLinks() }
        val chkLyricEmbeddedFirst = view.findViewById<CheckBox>(R.id.chkLyricEmbeddedFirst)
        val chkTitleFromFilename = view.findViewById<CheckBox>(R.id.chkTitleFromFilename)
        val rgLyric = view.findViewById<RadioGroup>(R.id.rgLyricSize)
        val rgUi = view.findViewById<RadioGroup>(R.id.rgUiSize)
        val rgFont = view.findViewById<RadioGroup>(R.id.rgFont)

        chkAutoScan.isChecked = prefs.getBoolean(KEY_AUTO_SCAN, false)
        chkAutoTrans.isChecked = prefs.getBoolean(KEY_AUTO_TRANS, false)
        // 3.1.5：内嵌歌词优先（默认关 = 外置优先，老行为不变）
        chkLyricEmbeddedFirst.isChecked =
            prefs.getBoolean(LyricSourceRules.KEY_EMBEDDED_FIRST, false)
        chkLyricEmbeddedFirst.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(LyricSourceRules.KEY_EMBEDDED_FIRST, checked).apply()
            // 立即生效：重载当前歌的歌词并按新优先级重选来源。
            // 不要求用户「改完设置再切一首歌才看到效果」—— 歌词来源是最容易
            // 让人以为「设置没生效」的地方（两边的歌词肉眼看着都像对的）。
            playbackService?.reloadCurrentLyric()
        }
        chkTitleFromFilename.isChecked = prefs.getBoolean(KEY_TITLE_FROM_FILENAME, false)
        checkByTag(rgLyric, prefs.getInt(KEY_LYRIC_SIZE, 18))
        checkByTag(rgUi, prefs.getInt(KEY_UI_SIZE, 15))
        checkByTag(rgFont, prefs.getInt(KEY_LYRIC_FONT, 0))

        // ---- 词幕（状态栏歌词）开关 ----
        val chkLyricon = view.findViewById<CheckBox>(R.id.chkLyricon)
        chkLyricon.isChecked = prefs.getBoolean(MediaPlaybackService.KEY_LYRICON, false)
        chkLyricon.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(MediaPlaybackService.KEY_LYRICON, checked).apply()
            playbackService?.setLyriconEnabled(checked)
        }

        // ---- 桌面歌词 ----
        val chkDesktopLyrics = view.findViewById<CheckBox>(R.id.chkDesktopLyrics)
        val lyricsGroup = view.findViewById<View>(R.id.lyricsGroup)
        val rgDesktopSize = view.findViewById<RadioGroup>(R.id.rgDesktopSize)
        val rgDesktopAlpha = view.findViewById<RadioGroup>(R.id.rgDesktopAlpha)
        val chkLyricsLocked = view.findViewById<CheckBox>(R.id.chkLyricsLocked)
        val chkDesktopCenter = view.findViewById<CheckBox>(R.id.chkDesktopCenter)
        val chkDesktopThreeLines = view.findViewById<CheckBox>(R.id.chkDesktopThreeLines)
        val chkNoSwipe = view.findViewById<CheckBox>(R.id.chkNoSwipeSwitch)
        chkNoSwipe.isChecked = prefs.getBoolean("no_swipe_switch", false)
        val chkMixAudio = view.findViewById<CheckBox>(R.id.chkMixAudio)
        chkMixAudio.isChecked = prefs.getBoolean(KEY_MIX_AUDIO, false)
        val chkPerSong = view.findViewById<CheckBox>(R.id.chkPerSong)
        chkPerSong.isChecked = prefs.getBoolean(MediaPlaybackService.KEY_PER_SONG, false)
        val rgLibLayout = view.findViewById<RadioGroup>(R.id.rgLibLayout)
        checkByTag(rgLibLayout, if (prefs.getString(KEY_LIB_LAYOUT, "grid") == "tree") 1 else 0)
        val rgPlaylistCols = view.findViewById<RadioGroup>(R.id.rgPlaylistCols)
        checkByTag(rgPlaylistCols, playlistColumns())
        val rgLibHeader = view.findViewById<RadioGroup>(R.id.rgLibHeader)
        checkByTag(rgLibHeader, libHeaderStyle())
        val chkPlaylistDrag = view.findViewById<CheckBox>(R.id.chkPlaylistDrag)
        chkPlaylistDrag.isChecked = prefs.getBoolean(KEY_PLAYLIST_DRAG, true)
        val chkLibSegRow = view.findViewById<CheckBox>(R.id.chkLibSegRow)
        chkLibSegRow.isChecked = prefs.getBoolean(KEY_LIB_SEG_ROW, true)
        val chkAlphaIndex = view.findViewById<CheckBox>(R.id.chkAlphaIndex)
        chkAlphaIndex.isChecked = prefs.getBoolean(KEY_ALPHA_INDEX, false)
        val rgCoverFit = view.findViewById<RadioGroup>(R.id.rgCoverFit)
        checkByTag(rgCoverFit, if (coverFullImage()) 1 else 0)
        // 3.0.6：歌曲排序（两组单选拼成一个语义上的 4 选 1）
        val rgSongSort = view.findViewById<RadioGroup>(R.id.rgSongSort)
        val rgSongSort2 = view.findViewById<RadioGroup>(R.id.rgSongSort2)
        val sortNow = songSortMode()
        val sortIdx = SongSorter.ALL.indexOf(sortNow).coerceAtLeast(0)
        checkByTag(rgSongSort, sortIdx)
        checkByTag(rgSongSort2, sortIdx)
        val chkSongSortDesc = view.findViewById<CheckBox>(R.id.chkSongSortDesc)
        chkSongSortDesc.isChecked = prefs.getBoolean(KEY_SONG_SORT_DESC, false)
        // 两组互斥：点了其中一组，另一组跟着换（否则会同时高亮两个）
        rgSongSort.setOnCheckedChangeListener { _, id ->
            val i = view.findViewById<android.widget.RadioButton>(id)
                ?.tag?.toString()?.toIntOrNull()
            if (i != null) {
                checkByTag(rgSongSort2, i)
                currentSongSort = i
            }
        }
        rgSongSort2.setOnCheckedChangeListener { _, id ->
            val i = view.findViewById<android.widget.RadioButton>(id)
                ?.tag?.toString()?.toIntOrNull()
            if (i != null) {
                checkByTag(rgSongSort, i)
                currentSongSort = i
            }
        }
        currentSongSort = sortIdx
        val chkCoverCount = view.findViewById<CheckBox>(R.id.chkCoverCount)
        chkCoverCount.isChecked = prefs.getBoolean(KEY_COVER_COUNT, true)
        val rgSeekStep = view.findViewById<RadioGroup>(R.id.rgSeekStep)
        checkByTag(rgSeekStep, prefs.getInt(KEY_SEEK_STEP, 10))
        // 2.15：返回键级数（0 逐级 / 1 直跳）
        val rgBackStep = view.findViewById<RadioGroup>(R.id.rgBackStep)
        checkByTag(rgBackStep, prefs.getInt(KEY_BACK_STEP, BACK_STEP_WISE))
        val rgVideoTapZone = view.findViewById<RadioGroup>(R.id.rgVideoTapZone)
        checkByTag(rgVideoTapZone, prefs.getInt(KEY_VIDEO_TAP_ZONE, VIDEO_TAP_ZONE_DEFAULT))
        val chkAlarmPlay = view.findViewById<CheckBox>(R.id.chkAlarmPlay)
        chkAlarmPlay.isChecked = prefs.getBoolean(MediaPlaybackService.KEY_ALARM_ON, false)
        val chkAlarmOnce = view.findViewById<CheckBox>(R.id.chkAlarmOnce)
        chkAlarmOnce.isChecked = prefs.getBoolean(MediaPlaybackService.KEY_ALARM_ONCE, false)
        chkAlarmPlay.setOnClickListener { showAlarmPicker(chkAlarmPlay) }
        chkDesktopLyrics.isChecked = prefs.getBoolean(KEY_DESKTOP_ON, false)
        lyricsGroup.visibility =
            if (chkDesktopLyrics.isChecked) View.VISIBLE else View.GONE
        checkByTag(rgDesktopSize, prefs.getInt(KEY_DESKTOP_SIZE, 1))
        checkByTag(rgDesktopAlpha, prefs.getInt(KEY_DESKTOP_ALPHA, 1))
        chkLyricsLocked.isChecked = prefs.getBoolean(KEY_DESKTOP_LOCKED, false)
        chkDesktopCenter.isChecked = prefs.getBoolean(KEY_DESKTOP_CENTER, false)
        // 3.1.5：上下句浮动歌词（默认开）
        chkDesktopThreeLines.isChecked =
            prefs.getBoolean(DesktopLyricsOverlay.KEY_THREE_LINES, true)
        chkDesktopThreeLines.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(DesktopLyricsOverlay.KEY_THREE_LINES, checked).apply()
            // 立即生效：悬浮窗已经显示时，下一次进度回调就会按新模式重排，
            // 但内容是靠「文本变了才刷新」判断的 —— 切换模式时文字可能没变，
            // 所以这里主动踢一次样式刷新，让用户在关掉对话框前就看到变化。
            playbackService?.refreshDesktopLyricsStyle()
        }
        // 桌面歌词文字颜色：短按选色（即时生效），长按恢复默认白色
        val btnDesktopColor = view.findViewById<Button>(R.id.btnDesktopColor)
        btnDesktopColor.setOnClickListener {
            showDesktopLyricColorDialog()
        }
        btnDesktopColor.setOnLongClickListener {
            prefs.edit().putInt(KEY_DESKTOP_COLOR, DESKTOP_COLOR_DEFAULT).apply()
            playbackService?.refreshDesktopLyricsStyle()
            toast(getString(R.string.desktop_lyrics_color_reset))
            true
        }
        // 勾选/取消即时生效（含悬浮窗权限引导），避免用户忘了点确定
        chkDesktopLyrics.setOnCheckedChangeListener { _, checked ->
            lyricsGroup.visibility = if (checked) View.VISIBLE else View.GONE
            prefs.edit().putBoolean(KEY_DESKTOP_ON, checked).apply()
            if (checked) {
                if (playbackService == null) {
                    toast(getString(R.string.desktop_lyrics_later))
                } else {
                    playbackService?.setDesktopLyrics(true)
                }
            } else {
                playbackService?.setDesktopLyrics(false)
            }
        }

        chkAutoTrans.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                AccentDialogBuilder(this)
                    .setTitle(R.string.auto_trans_confirm_title)
                    .setMessage(R.string.auto_trans_confirm_msg)
                    .setPositiveButton(R.string.enable) { _, _ ->
                        prefs.edit().putBoolean(KEY_AUTO_TRANS, true).apply()
                        toast(getString(R.string.auto_trans_ok))
                    }
                    .setNegativeButton(R.string.cancel) { _, _ ->
                        chkAutoTrans.isChecked = false
                    }
                    .show()
            } else {
                prefs.edit().putBoolean(KEY_AUTO_TRANS, false).apply()
            }
        }

        settingsDialog = AccentDialogBuilder(this)
            .setTitle(R.string.settings)
            .setView(view)
            .setPositiveButton(R.string.ok) { _, _ ->
                val titleFromFileNameChanged =
                    prefs.getBoolean(KEY_TITLE_FROM_FILENAME, false) != chkTitleFromFilename.isChecked
                prefs.edit()
                    .putBoolean(KEY_AUTO_SCAN, chkAutoScan.isChecked)
                    .putBoolean(KEY_AUTO_TRANS, chkAutoTrans.isChecked)
                    .putBoolean(KEY_TITLE_FROM_FILENAME, chkTitleFromFilename.isChecked)
                    .putInt(KEY_LYRIC_SIZE, tagOf(rgLyric))
                    .putInt(KEY_UI_SIZE, tagOf(rgUi))
                    .putInt(KEY_LYRIC_FONT, tagOf(rgFont))
                    .putInt(KEY_DESKTOP_SIZE, tagOf(rgDesktopSize))
                    .putInt(KEY_DESKTOP_ALPHA, tagOf(rgDesktopAlpha))
                    .putBoolean(KEY_DESKTOP_LOCKED, chkLyricsLocked.isChecked)
                    .putBoolean(KEY_DESKTOP_CENTER, chkDesktopCenter.isChecked)
                    .putBoolean(
                        DesktopLyricsOverlay.KEY_THREE_LINES,
                        chkDesktopThreeLines.isChecked
                    )
                    .putBoolean("no_swipe_switch", chkNoSwipe.isChecked)
                    .putBoolean(KEY_MIX_AUDIO, chkMixAudio.isChecked)
                    .putBoolean(MediaPlaybackService.KEY_PER_SONG, chkPerSong.isChecked)
                    .putBoolean(MediaPlaybackService.KEY_ALARM_ONCE, chkAlarmOnce.isChecked)
                    .putString(KEY_LIB_LAYOUT, if (tagOf(rgLibLayout) == 1) "tree" else "grid")
                    .putInt("playlist_columns", tagOf(rgPlaylistCols))
                    .putInt(KEY_LIB_HEADER, tagOf(rgLibHeader))
                    .putBoolean(KEY_PLAYLIST_DRAG, chkPlaylistDrag.isChecked)
                    .putBoolean(KEY_LIB_SEG_ROW, chkLibSegRow.isChecked)
                    .putBoolean(KEY_ALPHA_INDEX, chkAlphaIndex.isChecked)
                    .putBoolean(KEY_COVER_FIT, tagOf(rgCoverFit) == 1)
                    .putString(KEY_SONG_SORT, SongSorter.ALL[currentSongSort.coerceIn(0, 3)])
                    .putBoolean(KEY_SONG_SORT_DESC, chkSongSortDesc.isChecked)
                    .putBoolean(KEY_COVER_COUNT, chkCoverCount.isChecked)
                    .putInt(KEY_SEEK_STEP, tagOf(rgSeekStep))
                    .putInt(KEY_BACK_STEP, tagOf(rgBackStep))
                    .putInt(KEY_VIDEO_TAP_ZONE, tagOf(rgVideoTapZone))
                    .apply()
                applyAppearance()
                applyCoverCountBadge()
                applyLibLayout()
                refreshCurrentPlaylistSongs()
                applyLibraryHeader()
                applyLibrarySegRow()
                refreshFolderIndex()
                updateSeekButtons()
                playbackService?.refreshDesktopLyricsStyle()
                // 标题显示来源变了：重新扫描让歌名立即切换（标签标题 ↔ 文件名）
                if (titleFromFileNameChanged) scanLibrary(silent = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        settingsDialog?.show()
        // 弹窗高度必须钉死（3.0 修复：粉丝红米 K70 反馈「工具」那一排按钮只露出半行、滚不动）。
        // 根因：AlertDialog 的 window 是 wrap_content，内容比屏幕高时会被系统夹进屏幕内，
        // 而里面这个 ScrollView 已按「完整内容高度」测量 → 滚动范围算出来是 0，
        // 底部内容进了视口也在窗口外，永远看不到。固定窗口高度后 ScrollView 才真的能滚。
        settingsDialog?.window?.let { w ->
            val dm = resources.displayMetrics
            w.setLayout(
                (dm.widthPixels * 0.92f).toInt(),
                (dm.heightPixels * 0.86f).toInt()
            )
        }

        // ---- 3.0.5：一级分类页 ↔ 二级详情页 ----
        // 37 项设置原本全摊在一页里，粉丝反馈「打开设置第一眼要能看明白什么是什么」。
        // 现在一级页只放 6 个分类入口，点进去才是详情。
        // ⚠️ 只切换可见性：所有控件的读取/保存逻辑与之前完全一致（原 id 一个没改），
        //    所以「确定」按钮那套 putXxx 不需要任何改动。
        val settingsHome = view.findViewById<View>(R.id.settingsHome)
        val settingsScroll =
            view.findViewById<android.widget.ScrollView>(R.id.settingsScroll)
        val pageIds = intArrayOf(
            R.id.settingsPageLibrary, R.id.settingsPageLyrics, R.id.settingsPageDesktop,
            R.id.settingsPagePlayback, R.id.settingsPageAppearance, R.id.settingsPageTools
        )
        val backIds = intArrayOf(
            R.id.btnBackLibrary, R.id.btnBackLyrics, R.id.btnBackDesktop,
            R.id.btnBackPlayback, R.id.btnBackAppearance, R.id.btnBackTools
        )
        val rowIds = intArrayOf(
            R.id.rowGroup0, R.id.rowGroup1, R.id.rowGroup2,
            R.id.rowGroup3, R.id.rowGroup4, R.id.rowGroup5
        )

        /** pageId = 0 表示回到一级分类页。 */
        fun showSettingsPage(pageId: Int) {
            settingsHome.visibility = if (pageId == 0) View.VISIBLE else View.GONE
            for (id in pageIds) {
                view.findViewById<View>(id)?.visibility =
                    if (id == pageId) View.VISIBLE else View.GONE
            }
            // 换页回到顶部：二级页内容比一级页长，不滚回顶部会直接落到页面中段
            settingsScroll?.scrollTo(0, 0)
        }

        // 「返回」文字跟随用户自选的主题色（@color/accent 是静态资源，不会自动变）
        val accentList =
            android.content.res.ColorStateList.valueOf(ThemeManager.accent(this))
        for (i in pageIds.indices) {
            view.findViewById<View>(rowIds[i])?.setOnClickListener {
                showSettingsPage(pageIds[i])
            }
            view.findViewById<TextView>(backIds[i])?.apply {
                setTextColor(accentList)
                setOnClickListener { showSettingsPage(0) }
            }
        }
        showSettingsPage(0)

        view.findViewById<Button>(R.id.btnRescanNow).setOnClickListener {
            settingsDialog?.dismiss()
            if (treeUri() == null) {
                treePicker.launch(null)
            } else {
                AccentDialogBuilder(this)
                    .setTitle("重新扫描音乐库")
                    .setItems(arrayOf(
                        "混合扫描（实验） · 优先查变动目录",
                        "快速扫描 · 查全部目录和歌词",
                        "强制重建 · 重读全部标签"
                    )) { _, which ->
                        when (which) {
                            0 -> startHybridScan()
                            1 -> scanLibrary()
                            else -> startLibraryScan(silent = false, force = true)
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        view.findViewById<Button>(R.id.btnChangeFolder).setOnClickListener {
            settingsDialog?.dismiss()
            treePicker.launch(null)
        }
        // 3.0.1：一键扫描文件库（方案 D）——先列出手机里所有含音频的文件夹，再逐个引导授权
        view.findViewById<Button>(R.id.btnScanAll).setOnClickListener {
            settingsDialog?.dismiss()
            startScanAll()
        }
        view.findViewById<Button>(R.id.btnManageFolders).setOnClickListener {
            showScanFoldersDialog()
        }
        view.findViewById<Button>(R.id.btnChangeFolder).setOnLongClickListener {
            showScanFoldersDialog()
            true
        }
        view.findViewById<Button>(R.id.btnAsrEntry).setOnClickListener {
            settingsDialog?.dismiss()
            showAsrDialog()
        }
        view.findViewById<Button>(R.id.btnExportLog).setOnClickListener {
            showPlaybackLogDialog()
        }
        // 2.14：查看/恢复已删除（隐藏）的内容
        view.findViewById<Button>(R.id.btnHidden).setOnClickListener {
            settingsDialog?.dismiss()
            showHiddenDialog()
        }
        view.findViewById<Button>(R.id.btnAbout).setOnClickListener {
            settingsDialog?.dismiss()
            showAboutDialog()
        }
        view.findViewById<Button>(R.id.btnTranslationManager).setOnClickListener {
            settingsDialog?.dismiss()
            showTranslationManager()
        }
        view.findViewById<Button>(R.id.btnTransSettings).setOnClickListener {
            settingsDialog?.dismiss()
            showTransSettingsDialog()
        }
        view.findViewById<Button>(R.id.btnEqSettings).setOnClickListener {
            settingsDialog?.dismiss()
            showEqualizerDialog()
        }
        // 3.0.5：扫描入口在一级页最前面（新用户第一件事就是让它找到音乐）
        view.findViewById<Button>(R.id.btnScanHome).setOnClickListener {
            settingsDialog?.dismiss()
            startScanAll()
        }
        // 3.0.5：主题设置已内嵌进「外观与主题」页，不再弹三级窗口
        view.findViewById<android.widget.LinearLayout>(R.id.themeSettingsBox)
            ?.addView(buildThemeSettingsBox())
    }

    /**
     * 主题设置项（3.0.5）：主题色 + 背景图 + 封面背景 + 三种歌词/进度条颜色 + 深色模式
     * + 导航栏 + 沉浸模式 + 沉浸行数 + 沉浸时间 + 声道反转按钮。
     *
     * 返回一个可直接内嵌的容器 —— 以前它是独立弹窗（`showThemeDialog`），
     * 但从设置二级页点进来还要再点一次「主题」才能设置，等于三级菜单，
     * 弱志反馈「不合理」。现在直接摊进「外观与主题」页里。
     */
    /**
     * 玻璃参数滑块行（3.1）。
     *
     * 拖动过程中**只更新右上角数值**，松手才写入 prefs 并重建背景。
     * 原因：一个 100 格的拖动若每格都写盘就是 100 次磁盘 IO，而背景重建
     * （重新捕获 + 模糊）更贵。松手生效对观感完全够 —— 本来就是「调一下看看」的操作。
     */
    private fun buildDockSliderRow(
        prefKey: String,
        titleRes: Int,
        hintRes: Int,
        maxValue: Int,
        defValue: Int,
        unit: String
    ): android.widget.LinearLayout {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val head = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(12f), 0, 0)
        }
        head.addView(android.widget.TextView(this).apply {
            text = getString(titleRes)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        val valueView = android.widget.TextView(this).apply {
            text = "${prefs.getInt(prefKey, defValue)}$unit"
            textSize = 14f
            setTextColor(ThemeManager.accent(this@MainActivity))
        }
        head.addView(valueView)
        row.addView(head)

        val bar = android.widget.SeekBar(this).apply {
            max = maxValue
            progress = prefs.getInt(prefKey, defValue).coerceIn(0, maxValue)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    sb: android.widget.SeekBar?, p: Int, fromUser: Boolean
                ) {
                    valueView.text = "$p$unit"
                }

                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}

                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    prefs.edit().putInt(prefKey, sb?.progress ?: 0).apply()
                    // 重建背景：模糊强度变了必须重新捕获（旧缓存是按旧半径算的）
                    applyGlassToDock()
                }
            })
        }
        row.addView(bar)
        row.addView(android.widget.TextView(this).apply {
            text = getString(hintRes)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, 0, 0, dp(6f))
        })
        return row
    }

    private fun buildThemeSettingsBox(): android.widget.LinearLayout {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16f), 0, dp(16f), dp(8f))
        }

        // 主题色行（带当前色圆点）
        val accentRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(14f), 0, dp(14f))
            setOnClickListener { showAccentDialog() }
        }
        val dot = View(this).apply {
            setBackgroundColor(ThemeManager.accent(this@MainActivity))
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(18f), dp(18f))
        }
        accentRow.addView(dot)
        accentRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.accent_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(dp(12f), 0, 0, 0)
        })
        box.addView(accentRow)

        // 背景图行
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.bg_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, dp(14f))
            setOnClickListener { showBgDialog() }
        })

        // 封面背景开关（2.12.1）：歌词页/播放页用当前音声封面铺满作背景
        box.addView(android.widget.Switch(this).apply {
            isChecked = coverBgEnabled()
            text = getString(R.string.cover_bg_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, dp(4f))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_COVER_BG, checked).apply()
                // 两种状态都要重刷：开启 → 立刻换封面；关闭 → 立刻退回背景图/纯色
                applyAppearance()
                applyPageBackground()
            }
        })
        // 说明小字：讲清与上面「背景图」的回退关系，免得出「设了背景图没反应」的误报
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.cover_bg_hint)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, 0, 0, dp(6f))
        })

        // 3.1：底部悬浮（默认开）+ 玻璃质感（默认关，依赖悬浮）
        box.addView(android.widget.Switch(this).apply {
            isChecked = floatDockEnabled()
            text = getString(R.string.float_dock_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, dp(4f))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_FLOAT_DOCK, checked).apply()
                applyBottomDock()
                // 关掉悬浮时玻璃就没有载体了，一并把界面对齐（不改用户存的值，
                // 以便重新打开悬浮时玻璃设置还在）
                applyGlassToDock()
            }
        })
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.float_dock_hint)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, 0, 0, dp(6f))
        })
        box.addView(android.widget.Switch(this).apply {
            isChecked = glassDockEnabled()
            text = getString(R.string.glass_dock_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, dp(4f))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_GLASS_DOCK, checked).apply()
                applyGlassToDock()
            }
        })
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.glass_dock_hint)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, 0, 0, dp(6f))
        })
        // 3.1：玻璃的两个可调参数（弱志：预览图里就有的滑块，3.1 漏了）
        box.addView(
            buildDockSliderRow(
                prefKey = KEY_GLASS_ALPHA,
                titleRes = R.string.glass_alpha_title,
                hintRes = R.string.glass_alpha_hint,
                maxValue = 100,
                defValue = 62,
                unit = "%"
            )
        )
        box.addView(
            buildDockSliderRow(
                prefKey = KEY_GLASS_BLUR,
                titleRes = R.string.glass_blur_title,
                hintRes = R.string.glass_blur_hint,
                maxValue = 60,
                defValue = 26,
                unit = "px"
            )
        )

        // 非当前歌词颜色行（带当前色圆点；长按恢复默认）
        val idleRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(14f), 0, dp(14f))
        }
        val idleDot = View(this).apply {
            setBackgroundColor(currentIdleColor())
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(18f), dp(18f))
        }
        idleRow.addView(idleDot)
        idleRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.lyric_idle_color_label)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(dp(12f), 0, 0, 0)
        })
        idleRow.setOnClickListener { showLyricIdleColorDialog { c -> idleDot.setBackgroundColor(c) } }
        idleRow.setOnLongClickListener {
            prefs.edit().putInt(KEY_LYRIC_IDLE_COLOR, IDLE_DEFAULT).apply()
            applyAppearance()
            idleDot.setBackgroundColor(currentIdleColor())
            toast(getString(R.string.lyric_idle_color_reset))
            true
        }
        box.addView(idleRow)

        // 播放中歌词颜色行（带当前色圆点；长按恢复跟随主题色，1.30）
        val curRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(14f), 0, dp(14f))
        }
        val curDot = View(this).apply {
            setBackgroundColor(currentCurColor())
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(18f), dp(18f))
        }
        curRow.addView(curDot)
        curRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.lyric_cur_color_label)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(dp(12f), 0, 0, 0)
        })
        curRow.setOnClickListener { showLyricCurColorDialog { c -> curDot.setBackgroundColor(c) } }
        curRow.setOnLongClickListener {
            prefs.edit().putInt(KEY_LYRIC_CUR_COLOR, CUR_DEFAULT).apply()
            applyAppearance()
            curDot.setBackgroundColor(currentCurColor())
            toast(getString(R.string.lyric_cur_color_reset))
            true
        }
        box.addView(curRow)

        // 进度条颜色行（带当前色圆点；长按恢复跟随主题色，1.30）
        val sbRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(14f), 0, dp(14f))
        }
        val sbDot = View(this).apply {
            setBackgroundColor(currentSeekColor())
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(18f), dp(18f))
        }
        sbRow.addView(sbDot)
        sbRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.seekbar_color_label)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(dp(12f), 0, 0, 0)
        })
        sbRow.setOnClickListener { showSeekbarColorDialog { c -> sbDot.setBackgroundColor(c) } }
        sbRow.setOnLongClickListener {
            prefs.edit().putInt(KEY_SEEKBAR_COLOR, SB_DEFAULT).apply()
            applyAccent()
            sbDot.setBackgroundColor(currentSeekColor())
            toast(getString(R.string.seekbar_color_reset))
            true
        }
        box.addView(sbRow)

        // 深色模式开关（即时应用）
        box.addView(android.widget.Switch(this).apply {
            isChecked = prefs.getBoolean(KEY_DARK, false)
            text = getString(R.string.dark_mode)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, dp(14f))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_DARK, checked).apply()
                applyDarkMode(checked)
            }
        })

        // 导航栏自定义
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.nav_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, 0)
            setOnClickListener { showNavDialog() }
        })

        // 沉浸模式开关（默认开启）
        box.addView(android.widget.Switch(this).apply {
            isChecked = prefs.getBoolean(KEY_IMMERSION_ENABLED, true)
            text = getString(R.string.immersion_enabled_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(14f), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_IMMERSION_ENABLED, checked).apply()
                if (!checked) {
                    cancelImmersion()
                    if (playerImmersed) exitImmersion()
                } else {
                    if (page == Page.PLAYER) scheduleImmersion()
                }
            }
        })

        // 沉浸时屏幕常亮（3.1.4，B站「厍子Sama」）
        //
        // 放在「沉浸模式」正下方：它只在沉浸里生效，离远了会被当成全局设置。
        // 勾选状态改变时若正在沉浸，立即生效，不用退出再进。
        box.addView(android.widget.Switch(this).apply {
            isChecked = prefs.getBoolean(KEY_IMMERSION_KEEP_SCREEN_ON, true)
            text = getString(R.string.immersion_keep_screen_on)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(10f), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_IMMERSION_KEEP_SCREEN_ON, checked).apply()
                if (playerImmersed) applyKeepScreenOn(true)
            }
        })
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.immersion_keep_screen_on_hint)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(dp(2f), 0, 0, dp(6f))
        })

        // 播放页工具行自定义（3.0.7）
        //
        // 弱志 2026-11-09：「播放页图标这条，我记得之前更新声道反转的时候跟你说过
        // 做成导航栏那种的，但是你只是做成了个开关」。
        // 这里原先是「显示声道反转按钮」一个 Switch —— 只解决了一个按钮，
        // 而他要的是像导航栏那样整体可勾选、可排序。改成入口按钮。
        box.addView(android.widget.Button(this).apply {
            text = getString(R.string.player_tools_title)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setTextColor(getColor(R.color.accent))
            textSize = 16f
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(12f), 0, dp(4f))
            setOnClickListener { showPlayerToolsDialog() }
        })
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.player_tools_hint)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, 0, 0, dp(6f))
        })

        // 沉浸歌词行数（3.0.3，紧随「沉浸模式」开关）：粉丝反馈三行看着难受，默认只显当前行
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.immersion_lines_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(10f), 0, 0)
            setOnClickListener {
                val options = arrayOf(
                    getString(R.string.immersion_lines_one),
                    getString(R.string.immersion_lines_three)
                )
                val values = intArrayOf(1, 3)
                val cur = immersionLines()
                val idx = values.indexOf(cur).coerceAtLeast(0)
                AccentDialogBuilder(this@MainActivity)
                    .setTitle(R.string.immersion_lines_title)
                    .setSingleChoiceItems(options, idx) { d, which ->
                        prefs.edit().putInt(KEY_IMMERSION_LINES, values[which]).apply()
                        d.dismiss()
                        // 正在沉浸时立即重绘，不用退出再进
                        if (playerImmersed) updateImmersiveLyric()
                        toast(getString(R.string.saved))
                    }
                    .show()
            }
        })
        box.addView(android.widget.TextView(this).apply {
            text = if (immersionLines() == 1) {
                getString(R.string.immersion_lines_one)
            } else {
                getString(R.string.immersion_lines_three)
            }
            textSize = 13f
            setTextColor(getColor(R.color.text_hint))
            setPadding(dp(2f), dp(2f), 0, dp(2f))
        })

        // 沉浸进入时间（开关开启时生效）
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.immersion_seconds_title)
            textSize = 16f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, dp(10f), 0, 0)
            setOnClickListener {
                val options = arrayOf("5 秒", "10 秒", "15 秒", "30 秒")
                val values = intArrayOf(5, 10, 15, 30)
                val cur = prefs.getInt(KEY_IMMERSION_SECONDS, 5)
                val idx = values.indexOf(cur).coerceAtLeast(0)
                AccentDialogBuilder(this@MainActivity)
                    .setTitle(R.string.immersion_seconds_title)
                    .setSingleChoiceItems(options, idx) { d, which ->
                        prefs.edit().putInt(KEY_IMMERSION_SECONDS, values[which]).apply()
                        d.dismiss()
                        toast(getString(R.string.saved))
                    }
                    .show()
            }
        })
        // 提示文案
        box.addView(android.widget.TextView(this).apply {
            text = getString(R.string.immersion_hint)
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, dp(6f), 0, dp(2f))
        })

        return box
    }

    // ---------- 播放列表 ----------

    private fun queueAdapterFor(songs: List<Song>, dialog: AlertDialog) = SongAdapter(
        hasLyric = { song ->
            library?.let { LibraryScanner.findLyric(song, it.lyrics) != null } ?: false
        },
        onClick = { pos ->
            val song = songs.getOrNull(pos)
            if (song != null && dialog.isShowing) {
                playbackService?.playQueueItem(pos, song.uri)?.let(::recordPlaylistPlayed)
            }
        }
    ).apply { submit(songs) }

    private fun showQueueDialog() {
        val service = playbackService
        if (service == null || service.queueSnapshot().isEmpty()) {
            toast(getString(R.string.queue_empty))
            return
        }
        val rv = layoutInflater.inflate(R.layout.dialog_queue, null) as RecyclerView
        rv.layoutManager = LinearLayoutManager(this)
        val dialog = AccentDialogBuilder(this)
            .setTitle(R.string.queue)
            .setView(rv)
            .setPositiveButton(R.string.close, null)
            .show()
        var displayed = service.queueSnapshot()
        var adapter = queueAdapterFor(displayed, dialog)
        rv.adapter = adapter
        val update: (MediaPlaybackService?) -> Unit = { svc ->
            val songs = svc?.queueSnapshot().orEmpty()
            if (svc == null || songs.isEmpty()) {
                dialog.dismiss()
            } else {
                // 同一队列切歌只更新高亮。新快照的点击回调必须对应它自己的行。
                if (displayed !== songs) {
                    displayed = songs
                    adapter = queueAdapterFor(songs, dialog)
                    rv.adapter = adapter
                }
                adapter.setCurrentIndex(svc.currentIndex())
            }
        }
        updateQueueDialog = update
        dialog.setOnDismissListener { if (updateQueueDialog === update) updateQueueDialog = null }
        update(service)
    }

    // ---------- 定时开始播放 ----------

    private fun showAlarmPicker(chk: CheckBox) {
        // 取消勾选 → 关闭定时
        if (!chk.isChecked) {
            cancelAlarmPlay()
            toast(getString(R.string.alarm_play_off))
            return
        }
        // 默认时间 = 当前时间 + 2 分钟（避免误设成上次的旧时间）
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.MINUTE, 2)
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val minute = cal.get(java.util.Calendar.MINUTE)
        val dialog = TimePickerDialog(this, { _, h, m ->
            val trigger = scheduleAlarmPlay(h, m)
            val todayEnd = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 23)
                set(java.util.Calendar.MINUTE, 59)
                set(java.util.Calendar.SECOND, 59)
            }.timeInMillis
            val dayLabel = if (trigger > todayEnd) "明天 " else ""
            toast(String.format("已设定 %s%02d:%02d 自动播放", dayLabel, h, m))
        }, hour, minute, true)
        dialog.setOnCancelListener { chk.isChecked = false }
        dialog.show()
    }

    private fun scheduleAlarmPlay(hour: Int, minute: Int): Long {
        prefs.edit()
            .putBoolean(KEY_ALARM_ON, true)
            .putInt(KEY_ALARM_HOUR, hour)
            .putInt(KEY_ALARM_MINUTE, minute)
            .apply()
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, hour)
            set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
        }
        // 闹钟直达服务（去掉广播跳转，减少失败点）；setAlarmClock 触发时系统允许后台启动前台服务
        val pi = PendingIntent.getService(
            this, 100,
            Intent(this, MediaPlaybackService::class.java)
                .setAction(MediaPlaybackService.ACTION_ALARM_PLAY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // showIntent：点击状态栏闹钟图标时打开 App
        val showPi = PendingIntent.getActivity(
            this, 101,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.setAlarmClock(AlarmManager.AlarmClockInfo(cal.timeInMillis, showPi), pi)
        return cal.timeInMillis
    }

    private fun cancelAlarmPlay() {
        prefs.edit().putBoolean(KEY_ALARM_ON, false).apply()
        val pi = PendingIntent.getService(
            this, 100,
            Intent(this, MediaPlaybackService::class.java)
                .setAction(MediaPlaybackService.ACTION_ALARM_PLAY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        (getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi)
    }

    // ---------- 歌词 AI 翻译 ----------

    private fun showTransSettingsDialog() {
        val view = layoutInflater.inflate(R.layout.trans_dialog, null)
        val providerSpinner = view.findViewById<android.widget.Spinner>(R.id.spTransProvider)
        val providerIndex = when (translationProvider()) {
            TranslationProvider.OPENAI -> 0
            TranslationProvider.BAIDU -> 1
            TranslationProvider.YOUDAO -> 2
            TranslationProvider.LOCAL -> 3
        }
        val etBase = view.findViewById<android.widget.EditText>(R.id.etTransBase)
        val etKey = view.findViewById<android.widget.EditText>(R.id.etTransKey)
        val etModel = view.findViewById<android.widget.EditText>(R.id.etTransModel)
        // 本地离线模型区块（3.0）：仅当 provider 选到「本地离线」时显示
        val localMtRow = view.findViewById<View>(R.id.localMtRow)
        val txtMtStatus = view.findViewById<android.widget.TextView>(R.id.txtMtStatus)
        val btnMtDownload = view.findViewById<android.widget.Button>(R.id.btnMtDownload)
        val btnMtDelete = view.findViewById<android.widget.Button>(R.id.btnMtDelete)
        // 解码质量开关（3.0）：关=贪心(1)、开=beam(4)
        val swMtBeams = view.findViewById<android.widget.Switch>(R.id.swMtBeams)
        // 训练侧评估口径用的就是 beam=4，故「高质量」取 4，与评估一致（见复读根因报告）
        swMtBeams.isChecked = prefs.getInt(KEY_MT_BEAMS, 1) > 1

        // 刷新本地模型状态（下载中/下载完成后都会调用；由调用方保证在主线程）
        fun refreshMtStatus() {
            val ready = MtModelManager.readyCount(this)
            val total = MtModelManager.totalCount()
            txtMtStatus.text = when {
                ready >= total -> getString(R.string.mt_status_ready)
                ready == 0 -> getString(R.string.mt_status_missing, total)
                else -> getString(R.string.mt_status_partial, ready, total)
            }
            // 已齐就不给「下载」按钮（避免误点重下 216 MB）；没有模型时才允许删
            btnMtDownload.isEnabled = ready < total
            btnMtDelete.isEnabled = ready > 0
        }

        btnMtDownload.setOnClickListener { startMtModelDownload(::refreshMtStatus) }
        btnMtDelete.setOnClickListener {
            AccentDialogBuilder(this)
                .setMessage(R.string.mt_delete_confirm)
                .setPositiveButton(R.string.delete) { _, _ ->
                    val ok = MtModelManager.deleteModel(this)
                    refreshMtStatus()
                    toast(getString(if (ok) R.string.mt_deleted else R.string.mt_delete_failed))
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        refreshMtStatus()

        var loadedProvider = translationProvider()
        val drafts = mutableMapOf<TranslationProvider, Triple<String, String, String>>()
        fun stashProviderFields(provider: TranslationProvider) {
            drafts[provider] = Triple(
                etBase.text.toString().trim(),
                etKey.text.toString().trim(),
                etModel.text.toString().trim()
            )
        }
        fun loadProviderFields(provider: TranslationProvider) {
            val prefix = provider.id
            val draft = drafts[provider]
            etBase.setText(draft?.first ?: prefs.getString("${prefix}_base", if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_BASE, "") else ""))
            etKey.setText(draft?.second ?: prefs.getString("${prefix}_key", if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_KEY, "") else ""))
            etModel.setText(draft?.third ?: prefs.getString("${prefix}_model", if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_MODEL, "") else ""))
            etBase.hint = getString(
                when (provider) {
                    TranslationProvider.OPENAI -> R.string.trans_base_hint
                    TranslationProvider.BAIDU -> R.string.trans_baidu_app_id
                    TranslationProvider.YOUDAO -> R.string.trans_youdao_app_id
                    TranslationProvider.LOCAL -> R.string.trans_local_hint
                }
            )
            etKey.hint = getString(
                when (provider) {
                    TranslationProvider.OPENAI -> R.string.trans_key_hint
                    TranslationProvider.BAIDU -> R.string.trans_baidu_secret
                    TranslationProvider.YOUDAO -> R.string.trans_youdao_secret
                    TranslationProvider.LOCAL -> R.string.trans_local_hint
                }
            )
            etModel.visibility = if (provider == TranslationProvider.OPENAI) View.VISIBLE else View.GONE
            // 本地模型区块只对「本地离线」有意义，其余 provider 下隐藏（避免误导）
            localMtRow.visibility = if (provider == TranslationProvider.LOCAL) View.VISIBLE else View.GONE
        }
        providerSpinner.setSelection(providerIndex)
        loadProviderFields(translationProvider())
        providerSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, item: View?, position: Int, id: Long) {
                val provider = when (position) {
                    1 -> TranslationProvider.BAIDU
                    2 -> TranslationProvider.YOUDAO
                    3 -> TranslationProvider.LOCAL
                    else -> TranslationProvider.OPENAI
                }
                if (provider != loadedProvider) {
                    stashProviderFields(loadedProvider)
                    loadedProvider = provider
                }
                loadProviderFields(provider)
            }
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.trans_settings)
            .setView(view)
            .setPositiveButton(R.string.trans_save) { _, _ ->
                val provider = when (providerSpinner.selectedItemPosition) {
                    1 -> TranslationProvider.BAIDU
                    2 -> TranslationProvider.YOUDAO
                    3 -> TranslationProvider.LOCAL
                    else -> TranslationProvider.OPENAI
                }
                val base = etBase.text.toString().trim()
                val key = etKey.text.toString().trim()
                val model = etModel.text.toString().trim()
                // 解码质量（3.0）：开=beam 4（与训练侧评估口径一致）、关=贪心 1。
                // 无论当前 provider 是不是「本地离线」都保存——用户可能先设好再切过去。
                val beams = if (swMtBeams.isChecked) MT_BEAMS_QUALITY else MT_BEAMS_FAST
                prefs.edit()
                    .putString(KEY_TRANS_PROVIDER, provider.id)
                    .putString("${provider.id}_base", base)
                    .putString("${provider.id}_key", key)
                    .putString("${provider.id}_model", model)
                    .putInt(KEY_MT_BEAMS, beams)
                    .apply()
                if (provider == TranslationProvider.OPENAI) {
                    prefs.edit()
                        .putString(KEY_TRANS_BASE, base)
                        .putString(KEY_TRANS_KEY, key)
                        .putString(KEY_TRANS_MODEL, model)
                        .apply()
                }
                transFailedLines = emptyList()
                bindTranslationPage(lastSong, lyricLines)
                applyTranslations(visibleTranslations)
                playbackService?.reloadLyricTranslations()
                toast(getString(R.string.trans_saved))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 下载本地翻译模型（后台线程 + 进度弹窗）。
     *
     * 与 ASR 模型下载同一套交互：进度弹窗 + 「取消」按钮，
     * 取消后已下好的文件保留（下次接着下，不重下 216 MB）。
     *
     * @param onFinished 下载结束（成功或失败）后回调，用于刷新设置页状态文案。
     *   设置页关闭后该回调仍可能被触发，故调用方需自行保证控件已初始化。
     */
    private fun startMtModelDownload(onFinished: () -> Unit) {
        mtDownloadCancelled = false
        val dlg = AccentDialogBuilder(this)
            .setTitle(R.string.mt_download_model)
            .setMessage(getString(R.string.mt_preparing))
            .setNegativeButton(R.string.cancel) { _, _ -> mtDownloadCancelled = true }
            .setCancelable(false)
            .show()
        MtModelManager.downloadModel(
            this,
            onProgress = { idx, pct ->
                runOnUiThread {
                    if (!dlg.isShowing) return@runOnUiThread
                    dlg.setMessage(
                        getString(R.string.mt_downloading_file, idx + 1, MtModelManager.totalCount(), pct)
                    )
                }
            },
            onDone = { ok, err ->
                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    PlaybackLog.log("mt model download ok=$ok err=$err")
                    if (ok) {
                        toast(getString(R.string.mt_model_ready))
                    } else {
                        toast(getString(R.string.mt_model_failed, err ?: ""))
                    }
                    onFinished()
                }
            },
            isCancelled = { mtDownloadCancelled }
        )
    }

    // ---------- 均衡器（调音） ----------

    private fun showEqualizerDialog() {
        // 打开面板即确保 EQ 挂载（用户明确要调音），未配置过也能调；未播时仍需先放
        playbackService?.ensureEqAttached()
        if (!AudioFxManager.isAttached) {
            toast(getString(R.string.eq_need_play))
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_equalizer, null)
        val eqView = view.findViewById<EqualizerView>(R.id.equalizerView)
        val btnPreset = view.findViewById<android.widget.TextView>(R.id.btnEqPreset)
        val btnCustom = view.findViewById<android.widget.TextView>(R.id.btnEqCustom)
        val btnRestore = view.findViewById<android.widget.TextView>(R.id.btnEqRestore)

        fun styleTab(btn: android.widget.TextView, sel: Boolean) {
            btn.isSelected = sel
            btn.setTextColor(
                if (sel) android.graphics.Color.WHITE
                else androidx.core.content.ContextCompat.getColor(this@MainActivity, R.color.text_normal)
            )
        }

        fun refresh() {
            val gains = AudioFxManager.currentCurve(this@MainActivity)
            val n = gains.size
            if (n == 0) return
            eqView.gains = gains
            eqView.freqs = IntArray(n) { AudioFxManager.centerFreqHz(it) }
            val r = AudioFxManager.bandRange()
            eqView.minDb = r.first
            eqView.maxDb = r.second
            val custom = AudioFxManager.currentPreset(this@MainActivity).isEmpty()
            styleTab(btnPreset, !custom)
            styleTab(btnCustom, custom)
            eqView.editable = custom
        }

        eqView.onBandChanged = { band, db ->
            AudioFxManager.applyCustomBand(this@MainActivity, band, db)
        }

        btnPreset.setOnClickListener {
            val names = AudioFxManager.PRESETS.keys.toTypedArray()
            val cur = AudioFxManager.currentPreset(this@MainActivity)
            val idx = names.indexOf(cur).coerceAtLeast(0)
            AccentDialogBuilder(this)
                .setTitle(R.string.eq_pick_preset)
                .setSingleChoiceItems(names, idx) { d, which ->
                    AudioFxManager.applyPreset(this@MainActivity, names[which])
                    refresh()
                    d.dismiss()
                }
                .show()
        }

        btnCustom.setOnClickListener {
            // 切自定义：以当前曲线为起点继续微调
            styleTab(btnPreset, false)
            styleTab(btnCustom, true)
            eqView.editable = true
        }

        btnRestore.setOnClickListener {
            AudioFxManager.restorePreset(this@MainActivity)
            refresh()
        }

        refresh()
        AccentDialogBuilder(this)
            .setTitle(null)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- 自定义封面 ----------

    /** 这个歌单名是否是**真实文件夹歌单**（「全部歌曲」「收藏」是虚拟项，不能删）。 */
    private fun isFolderPlaylist(name: String): Boolean =
        library?.playlists?.any { it.name == name } == true

    private fun showPlaylistCoverMenu(name: String, virtual: Boolean = false) {
        val labels = mutableListOf(
            getString(R.string.cover_set),
            getString(R.string.cover_clear),
            getString(R.string.batch_cover)
        )
        // 2.14：真实文件夹歌单才能删（「全部歌曲」是虚拟项、删了没意义）
        val canDelete = !virtual && isFolderPlaylist(name)
        if (canDelete) labels.add(getString(R.string.hide_folder))
        val idxDelete = if (canDelete) 3 else -1
        AccentDialogBuilder(this)
            .setTitle(name)
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        pendingCoverTarget = "pl:$name"
                        coverPicker.launch(arrayOf("image/*"))
                    }
                    1 -> {
                        CoverManager.clearPlaylistCover(this, name)
                        CoverLoader.invalidate("pl:$name")
                        refreshLibGrid()
                        toast(getString(R.string.cover_cleared))
                    }
                    2 -> showBatchCoverPicker(name, virtual)
                    idxDelete -> confirmHideFolder(name)
                }
            }
            .show()
    }

    /**
     * 树形目录页的节点菜单（2.14）。
     *
     * 目录行与歌单行用同一套菜单项：能设封面的（有歌单的）才给封面项，
     * 都能删（删除按 [TreeNode.path] 整棵子树隐藏——「这个系列我全不要了」）。
     */
    private fun showTreeNodeMenu(node: TreeNode) {
        if (node.path.isEmpty()) return showPlaylistCoverMenu(node.name, virtual = true)
        val labels = mutableListOf<String>()
        val pl = node.playlist
        if (pl != null) {
            labels.add(getString(R.string.cover_set))
            labels.add(getString(R.string.cover_clear))
            labels.add(getString(R.string.batch_cover))
        }
        labels.add(getString(R.string.hide_folder))
        val idxDelete = labels.size - 1
        val idxCoverSet = if (pl != null) 0 else -1
        val idxCoverClear = if (pl != null) 1 else -1
        val idxBatch = if (pl != null) 2 else -1
        AccentDialogBuilder(this)
            .setTitle(node.name)
            .setItems(labels.toTypedArray()) { _, which ->
                // 先判删除：没有歌单的目录行 idxDelete 恰好是 0，
                // 若把它放进 when 的末尾，会被前面的 `0 -> 设置封面` 截胡（点删除反而弹选图）。
                // 三个封面项同理用变量判定，不写死序号。
                when (which) {
                    idxCoverSet -> {
                        pendingCoverTarget = "pl:${pl?.name}"
                        coverPicker.launch(arrayOf("image/*"))
                    }
                    idxCoverClear -> {
                        val n = pl?.name ?: return@setItems
                        CoverManager.clearPlaylistCover(this, n)
                        CoverLoader.invalidate("pl:$n")
                        refreshLibGrid()
                        toast(getString(R.string.cover_cleared))
                    }
                    idxBatch -> pl?.let { showBatchCoverPicker(it.name) }
                    idxDelete -> confirmHideFolder(node.path)
                }
            }
            .show()
    }

    /**
     * 删除歌单/文件夹（2.14）——实为**按文件夹路径隐藏，含全部子文件夹**。
     *
     * 按弱志要求不碰手机里的真实文件。只隐藏显示层：文件还在原处，
     * 下次扫描也不会复活（见 [HiddenStore] 与 [applyHidden]）。
     */
    private fun confirmHideFolder(folderPath: String) {
        if (folderPath.isEmpty()) return
        val label = folderPath.substringAfterLast('/')
        AccentDialogBuilder(this)
            .setTitle(R.string.hide_folder)
            .setMessage(getString(R.string.hide_folder_confirm, label))
            .setPositiveButton(R.string.ok) { _, _ ->
                HiddenStore.hideFolder(this, folderPath)
                toast(getString(R.string.hide_folder_done, label))
                // 若正停在这个歌单页，退回音乐库（否则停在已被隐藏的歌单上）
                if (page == Page.PLAYLIST) showPage(Page.LIBRARY)
                reapplyHiddenAndRefresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 歌单批量设置封面：多选歌曲（含全选），统一选一张图应用到勾选歌曲。 */
    private fun showBatchCoverPicker(playlistName: String, all: Boolean = false) {
        val songs = if (all) library?.allSongs else library?.playlists?.firstOrNull { it.name == playlistName }?.songs
        if (songs.isNullOrEmpty()) {
            toast(getString(R.string.batch_cover_empty))
            return
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20f), dp(16f), dp(20f), dp(8f))
        }
        val topRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        val btnAll = android.widget.Button(this).apply { text = getString(R.string.select_all) }
        val btnNone = android.widget.Button(this).apply { text = getString(R.string.deselect_all) }
        topRow.addView(btnAll)
        topRow.addView(btnNone)
        box.addView(topRow)

        val rows = ArrayList<android.widget.CheckBox>()
        val listBox = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        songs.forEach { s ->
            rows.add(android.widget.CheckBox(this).apply {
                text = s.title
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                listBox.addView(this)
            })
        }
        val scroll = android.widget.ScrollView(this)
        scroll.addView(listBox)
        box.addView(
            scroll,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(320f)
            )
        )

        btnAll.setOnClickListener { rows.forEach { it.isChecked = true } }
        btnNone.setOnClickListener { rows.forEach { it.isChecked = false } }

        AccentDialogBuilder(this)
            .setTitle(getString(R.string.batch_cover_title, playlistName))
            .setView(box)
            .setPositiveButton(R.string.batch_cover_apply) { d, _ ->
                val checked = songs.filterIndexed { i, _ -> rows[i].isChecked }
                if (checked.isEmpty()) {
                    toast(getString(R.string.batch_cover_empty))
                } else {
                    pendingBatchSongs = checked
                    coverPicker.launch(arrayOf("image/*"))
                }
                d.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 封面大图（3.1.1）。
     *
     * 粉丝：「还有封面能点击放大吗，太小了看不清」。播放页的封面受容器尺寸限制
     * （最长边不超过 460dp），RJ 音声那种带字封面在手机上基本读不出小字。
     *
     * 实现要点：
     * - 用**已经解码好的 [currentCoverBmp]**，不重新解码。这张图本来就是按
     *   [coverLoadSize]（屏幕长边，800~1080px）加载的，放大到全屏仍然清晰，
     *   而且不会因为再解码一次而卡一下。
     * - 黑底 + `fitCenter`：不裁切任何内容。要看的就是封面上的字，
     *   `centerCrop` 会把边缘裁掉，与「看清」的目的相反。
     * - 任意点击 / 返回键都能关掉，不需要额外按钮。
     * - 没有封面时给一句提示，而不是弹一个纯黑窗口。
     */
    @Suppress("DEPRECATION")
    private fun showCoverZoom() {
        val bmp = currentCoverBmp
        if (bmp == null) {
            toast(getString(R.string.cover_zoom_none))
            return
        }
        val density = resources.displayMetrics.density
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding((16 * density).toInt(), (16 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(img, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(this, false)
            if (Build.VERSION.SDK_INT >= 28) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            statusBarColor = Color.BLACK
            androidx.core.view.WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = false
                systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        }
        root.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    /** 歌曲长按统一菜单：收藏 + 添加到歌单 + 封面设置。 */
    private fun showSongMenu(song: Song) {
        val fav = FavoritesManager.isFavorite(this, song.uri.toString())
        // 2.14：已在某自建歌单里时，菜单里给「从本歌单移除」。
        // 必须限定 page == PLAYLIST——txtPlaylistTitle 是歌单页的控件，
        // 在收藏/搜索/库页时它保留的是「上一次进过的歌单名」，
        // 不判定页面就会在别处误显示「从本歌单移除」，点下去移除的是不相干的歌单。
        val inPlaylistPage = page == Page.PLAYLIST && playlistIsCustom
        val curPlaylist = if (inPlaylistPage) txtPlaylistTitle.text.toString() else ""
        val inCurrent = inPlaylistPage &&
            CustomPlaylistStore.uris(this, curPlaylist).contains(song.uri.toString())
        val labels = mutableListOf(
            getString(if (fav) R.string.unfavorite else R.string.favorite),
            getString(R.string.playlist_add_to),
            getString(R.string.cover_set),
            getString(R.string.cover_clear)
        )
        if (inCurrent) labels.add(getString(R.string.playlist_remove_from))
        // 2.14：删除（= 全局隐藏，不碰手机文件）。放最后，与上面几个"轻量"操作分开
        labels.add(getString(R.string.hide_song))
        // 2.15：批量删除入口（粉丝建议）。仅在有对应列表的页面出现——
        // 播放页 CD 长按也走这个菜单，但那里没有列表可选，加了会是死选项。
        val canBatch = batchPageOfCurrent() != null
        if (canBatch) labels.add(getString(R.string.batch_select))
        val idxRemoveFromPlaylist = if (inCurrent) 4 else -1
        val idxHide = labels.size - 1 - if (canBatch) 1 else 0
        val idxBatch = if (canBatch) labels.size - 1 else -1
        AccentDialogBuilder(this)
            .setTitle(song.title)
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        val on = FavoritesManager.toggle(this, song.uri.toString())
                        toast(getString(if (on) R.string.favorited else R.string.unfavorited))
                        updateFavoriteButton(song)
                        refreshPlaylistsPage()
                    }
                    1 -> showAddToPlaylistDialog(song)
                    2 -> {
                        pendingCoverTarget = "song:${song.uri}"
                        pendingCoverSong = song
                        coverPicker.launch(arrayOf("image/*"))
                    }
                    3 -> {
                        CoverManager.clearSongCover(this, song.uri.toString(), song.size)
                        CoverLoader.invalidate(song.uri.toString())
                        refreshCdCover()
                        refreshLibGrid()
                        toast(getString(R.string.cover_cleared))
                    }
                    idxRemoveFromPlaylist -> {
                        // 只从歌单里移除，不动手机里的文件
                        CustomPlaylistStore.remove(this, curPlaylist, song.uri.toString())
                        toast(getString(R.string.playlist_removed))
                        openCustomPlaylist(curPlaylist)
                        refreshPlaylistsPage()
                    }
                    idxHide -> confirmHideSong(song)
                    idxBatch -> enterBatchMode()
                }
            }
            .show()
    }

    /**
     * 删除一首歌（2.14）——实为**全局隐藏**：音乐库/搜索/收藏/所有歌单/视频列表都不再出现。
     *
     * 按弱志要求不碰手机里的真实文件，所以文案必须讲清楚"文件还在、可恢复"，
     * 否则用户会以为真删了文件而不敢用。
     */
    private fun confirmHideSong(song: Song) {
        AccentDialogBuilder(this)
            .setTitle(R.string.hide_song)
            .setMessage(getString(R.string.hide_song_confirm, song.title))
            .setPositiveButton(R.string.ok) { _, _ ->
                HiddenStore.hideSong(this, song.uri.toString())
                toast(getString(R.string.hide_song_done, song.title))
                reapplyHiddenAndRefresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- 批量删除（2.15，粉丝建议）----------

    /**
     * 当前页面是否支持批量选择。
     *
     * 只覆盖用 [SongAdapter] 的三个列表（歌单页 / 收藏 / 视频列表）。
     * 搜索页用的是 [SearchAdapter]（分组折叠结构、item 索引与歌曲下标不是一回事），
     * 硬接多选要重写它的选择模型——收益不抵风险，本轮不给它开这个入口。
     */
    private fun batchPageOfCurrent(): Page? = when (page) {
        Page.PLAYLIST, Page.FAVORITES, Page.VIDEOS -> page
        else -> null
    }

    /** 页面 → 它自己的 SongAdapter。 */
    private fun adapterForPage(p: Page?): SongAdapter? = when (p) {
        Page.PLAYLIST -> songAdapter
        Page.FAVORITES -> favoritesAdapter
        Page.VIDEOS -> videoAdapter
        else -> null
    }

    private fun batchAdapter(): SongAdapter? = adapterForPage(batchPage)

    /** 进入多选模式：顶部换成操作栏，点整行变成勾选。 */
    private fun enterBatchMode() {
        val p = batchPageOfCurrent() ?: return
        val a = adapterForPage(p) ?: return
        batchPage = p
        a.onSelectionChanged = { updateBatchCount(it) }
        a.setBatchMode(true)
        batchBar.visibility = View.VISIBLE
        updateBatchCount(0)
    }

    /**
     * 退出多选模式。
     * 先把 [batchPage] 置空再关 adapter，这样它的回调会因守卫直接返回，
     * 不会在已经隐藏的操作栏上再写一次文案。
     */
    private fun exitBatchMode() {
        val a = batchAdapter()
        batchPage = null
        a?.setBatchMode(false)
        if (::batchBar.isInitialized) batchBar.visibility = View.GONE
    }

    private fun updateBatchCount(n: Int) {
        if (batchPage == null || !::txtBatchCount.isInitialized) return
        txtBatchCount.text = getString(R.string.batch_selected_count, n)
        // 已全选时把按钮改成「取消全选」，省一个按钮位
        val a = batchAdapter()
        val all = a != null && a.itemCount > 0 && n == a.itemCount
        batchBar.findViewById<Button>(R.id.btnBatchAll)?.text =
            getString(if (all) R.string.batch_select_none else R.string.batch_select_all)
    }

    /** 确认后批量隐藏选中项（与单曲删除同一套「隐藏」语义，不碰手机文件）。 */
    /**
     * 批量把选中的歌加入自建歌单（3.0.6）。
     *
     * 粉丝反馈：「从歌单新建文件夹后需要从音乐库添加歌曲，只能单首添加很麻烦，不能批量。」
     *
     * 与单首的 [showAddToPlaylistDialog] 的区别：
     * - 一次写盘（[CustomPlaylistStore.addAll]），选 50 首也只读写一次 JSON；
     * - 报告**实际新增**条数（已存在的会自动跳过），而不是笼统一句「已添加」。
     */
    private fun showBatchAddToPlaylist() {
        val a = batchAdapter() ?: return
        val songs = a.selectedSongs()
        if (songs.isEmpty()) {
            toast(getString(R.string.batch_none_selected))
            return
        }
        val names = CustomPlaylistStore.names(this)
        if (names.isEmpty()) {
            // 没有自建歌单时直接给「新建」这一条路，不让用户对着空列表发呆
            AccentDialogBuilder(this)
                .setTitle(getString(R.string.batch_add_title, songs.size))
                .setMessage(R.string.batch_add_need_create)
                .setPositiveButton(R.string.playlist_create) { _, _ ->
                    showCreatePlaylistDialog()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val labels = names.toMutableList()
        labels.add(getString(R.string.playlist_create))
        AccentDialogBuilder(this)
            .setTitle(getString(R.string.batch_add_title, songs.size))
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == names.size) {
                    showCreatePlaylistDialog()
                    return@setItems
                }
                val name = names[which]
                val added = CustomPlaylistStore.addAll(
                    this, name, songs.map { it.uri.toString() }
                )
                toast(
                    if (added > 0) {
                        getString(R.string.batch_add_done, name, added)
                    } else {
                        getString(R.string.batch_add_all_exist, name)
                    }
                )
                exitBatchMode()
                refreshPlaylistsPage()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmBatchDelete() {
        val a = batchAdapter() ?: return
        val songs = a.selectedSongs()
        if (songs.isEmpty()) {
            toast(getString(R.string.batch_none_selected))
            return
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.batch_delete)
            .setMessage(getString(R.string.batch_delete_confirm, songs.size))
            .setPositiveButton(R.string.ok) { _, _ ->
                // 一次写入（不是循环单条），选 50 首也只落盘一次
                HiddenStore.hideSongs(this, songs.map { it.uri.toString() })
                toast(getString(R.string.batch_delete_done, songs.size))
                exitBatchMode()
                reapplyHiddenAndRefresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 重新按隐藏名单过滤并刷新全部界面（2.14）。
     *
     * 删除/恢复后调用：数据都在 [fullLibrary] 里，只需重新过滤一次，
     * 不用重新扫描（这也是"删除不碰文件"能立刻生效的原因）。
     */
    private fun reapplyHiddenAndRefresh() {
        val full = fullLibrary ?: return
        val shown = applyHidden(full)
        library = shown
        onLibraryReady()
        refreshOpenViews()
        playbackService?.refreshLyricMap(shown.lyrics)
        // 树形目录/发现页/歌手页都要跟着更新
        applyLibLayout()
        loadDiscover()
        if (segArtistsShown()) {
            artistLoaded = false
            artistGroups = emptyList()
            artistAdapter.submit(emptyList())
            loadArtistsIfNeeded()
        }
    }

    /** 播放页心形按钮状态同步。 */
    private fun updateFavoriteButton(song: Song?) {
        if (!::btnFavorite.isInitialized) return
        val fav = song != null && FavoritesManager.isFavorite(this, song.uri.toString())
        btnFavorite.text = if (fav) "\u2665" else "\u2661"
        btnFavorite.setTextColor(
            if (fav) android.graphics.Color.parseColor("#E53935")
            else getColor(R.color.text_hint)
        )
    }

    /** 离开收藏页：回歌单页——收藏是歌单页的子项（返回按钮与系统返回键共用）。 */
    private fun leaveFavorites() {
        openPlaylistsPage()
    }

    /** 打开收藏列表页。 */
    private fun openFavorites() {
        // 2.15：用一次 asSet() 过滤（原来在 filter 里逐首调 isFavorite 会重复解析 JSON，
        // 曲库上千首时就是上千次 parse —— 粉丝反馈的「点收藏歌单明显卡顿」）。
        val favSet = FavoritesManager.asSet(this)
        val all = library?.allSongs
        favoriteSongs = if (all == null) emptyList() else all.filter { it.uri.toString() in favSet }
        favoritesAdapter.submit(favoriteSongs)
        // 三态提示（2.15）：曲库还没加载好时，收藏记录其实还在（只是匹配不到歌曲），
        // 必须说清楚，否则用户会以为收藏被清空了（粉丝反馈的「覆盖安装丢收藏」可能就是这个观感）。
        txtFavoritesEmpty.text = if (all == null && favSet.isNotEmpty()) {
            getString(R.string.favorites_lib_not_ready)
        } else {
            getString(R.string.favorites_empty)
        }
        txtFavoritesEmpty.visibility =
            if (favoriteSongs.isEmpty()) View.VISIBLE else View.GONE
        showPage(Page.FAVORITES)
    }

    // ---------- 歌单列表页与自定义歌单（2.14）----------

    /**
     * 打开歌单列表页：固定第一项「收藏」+ 用户自建歌单。
     *
     * 为什么「收藏」放在这里而不是继续单列一个导航页：粉丝的诉求是「能自由搭配的播放列表」，
     * 而收藏本质就是一个只能加不能减的单曲集合。并进同一个列表后，
     * 「收藏」= 系统预置歌单、自建 = 用户歌单，语义一致，导航栏也少一个入口。
     */
    private fun openPlaylistsPage() {
        refreshPlaylistsPage()
        showPage(Page.PLAYLISTS)
    }

    /** 重新计算歌单列表页内容（收藏 + 自建）并刷新。 */
    private fun refreshPlaylistsPage() {
        if (!::playlistsPageAdapter.isInitialized) return
        val items = mutableListOf<Playlist>()
        // 第一项恒为「收藏」：封面用收藏里第一首的封面，数量是收藏数
        // 2.15：一次 asSet() 过滤（原来逐首 isFavorite 会重复解析 JSON → 卡顿）
        val favSet = FavoritesManager.asSet(this)
        val lib = library
        val favSongs = lib?.allSongs?.filter { it.uri.toString() in favSet } ?: emptyList()
        // 曲库未就绪时仍显示持久化收藏数量，避免首页出现误导性的「收藏 0 首」。
        items.add(
            Playlist(
                favoritesEntryName,
                favSongs,
                displayCount = if (lib == null) favSet.size else null
            )
        )
        // 自建歌单：按存储顺序（创建顺序），再套用户拖动过的顺序（3.0.6）
        val own = CustomPlaylistStore.load(this)
        val ownItems = mutableListOf<Playlist>()
        for ((name, uris) in own) {
            ownItems.add(Playlist(name, resolveUris(uris)))
        }
        items.addAll(CustomPlaylistOrderStore.apply(this, ownItems))
        playlistsPageItems = items
        // 把把手显隐与可拖项规则一次性设好（拖拽开关跟「媒体库」那套共用同一个设置）
        playlistsPageAdapter.setDragHandleVisible(customPlaylistDragEnabled())
        // 首项「收藏」是固定项，不参与排序
        playlistsPageAdapter.canDragItem = { pos -> pos != 0 }
        playlistsPageAdapter.submit(items)
        txtPlaylistsEmpty.visibility =
            if (own.isEmpty()) View.VISIBLE else View.GONE
    }

    /** 把 uri 列表还原成 Song 列表（跳过已失效的 uri——文件可能被删或移走）。 */
    private fun resolveUris(uris: List<String>): List<Song> {
        val lib = library ?: return emptyList()
        if (uris.isEmpty()) return emptyList()
        val byUri = lib.allSongs.associateBy { it.uri.toString() }
        return uris.mapNotNull { byUri[it] }
    }

    /**
     * 打开自建歌单详情：复用歌单页（Page.PLAYLIST），播放/拖拽排序/返回全部现成。
     * 必须传 isCustom = true，否则拖拽排序会把顺序写进 prefs（文件夹歌单的数据源），
     * 自建歌单的顺序反而没保存。
     */
    private fun openCustomPlaylist(name: String) {
        val songs = resolveUris(CustomPlaylistStore.uris(this, name))
        // 3.0.6：不再弹 toast —— 空态块（playlistEmptyBox）会常驻显示「为什么空 + 怎么加歌」，
        // 且自带「添加歌曲」按钮；再闪一下 toast 是重复信息。
        bindPlaylist(Playlist(name, songs), isCustom = true)
        if (page != Page.PLAYLIST) playlistSourcePage = page
        showPage(Page.PLAYLIST)
    }

    /** 新建歌单：输入名称。 */
    private fun showCreatePlaylistDialog() {
        val et = android.widget.EditText(this).apply {
            hint = getString(R.string.playlist_name_hint)
            setSingleLine(true)
        }
        val box = android.widget.FrameLayout(this).apply {
            val m = dp(20f)
            setPadding(m, dp(8f), m, 0)
            addView(
                et,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.playlist_create)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = et.text.toString().trim()
                when {
                    name.isEmpty() || name.length > CustomPlaylistStore.MAX_NAME_LEN ->
                        toast(
                            getString(
                                R.string.playlist_name_invalid,
                                CustomPlaylistStore.MAX_NAME_LEN
                            )
                        )
                    // 与「收藏」入口重名会造成点击歧义，直接拒绝
                    name == favoritesEntryName -> toast(getString(R.string.playlist_exists))
                    CustomPlaylistStore.create(this, name) -> {
                        toast(getString(R.string.playlist_created, name))
                        refreshPlaylistsPage()
                    }
                    else -> toast(getString(R.string.playlist_exists))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 自建歌单长按菜单：重命名 / 删除 / 设置封面。 */
    private fun showCustomPlaylistMenu(name: String) {
        AccentDialogBuilder(this)
            .setTitle(name)
            .setItems(
                arrayOf(
                    getString(R.string.playlist_rename),
                    getString(R.string.playlist_delete),
                    getString(R.string.cover_set),
                    getString(R.string.cover_clear)
                )
            ) { _, which ->
                when (which) {
                    0 -> showRenamePlaylistDialog(name)
                    1 -> confirmDeletePlaylist(name)
                    // 自建歌单的封面与文件夹歌单共用同一套封面存储（按歌单名），
                    // 所以直接用现有的设置封面流程即可
                    2 -> {
                        pendingCoverTarget = "pl:$name"
                        coverPicker.launch(arrayOf("image/*"))
                    }
                    3 -> {
                        CoverManager.clearPlaylistCover(this, name)
                        CoverLoader.invalidate("pl:$name")
                        refreshPlaylistsPage()
                        toast(getString(R.string.cover_cleared))
                    }
                }
            }
            .show()
    }

    /** 重命名自建歌单。 */
    private fun showRenamePlaylistDialog(old: String) {
        val et = android.widget.EditText(this).apply {
            hint = getString(R.string.playlist_name_hint)
            setSingleLine(true)
            setText(old)
            setSelection(old.length)
        }
        val box = android.widget.FrameLayout(this).apply {
            val m = dp(20f)
            setPadding(m, dp(8f), m, 0)
            addView(
                et,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.playlist_rename)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = et.text.toString().trim()
                when {
                    name.isEmpty() || name.length > CustomPlaylistStore.MAX_NAME_LEN ->
                        toast(
                            getString(
                                R.string.playlist_name_invalid,
                                CustomPlaylistStore.MAX_NAME_LEN
                            )
                        )
                    name == favoritesEntryName -> toast(getString(R.string.playlist_exists))
                    CustomPlaylistStore.rename(this, old, name) -> {
                        toast(getString(R.string.playlist_renamed, name))
                        refreshPlaylistsPage()
                    }
                    else -> toast(getString(R.string.playlist_exists))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 删除自建歌单。
     *
     * **只删歌单记录，绝不碰手机里的音频文件**（用户明确要求）。
     * 文案里也把这一点写给用户看，避免他们以为会删文件而不敢用。
     */
    private fun confirmDeletePlaylist(name: String) {
        AccentDialogBuilder(this)
            .setTitle(R.string.playlist_delete)
            .setMessage(getString(R.string.playlist_delete_confirm, name))
            .setPositiveButton(R.string.ok) { _, _ ->
                CustomPlaylistStore.delete(this, name)
                CoverManager.clearPlaylistCover(this, name)
                toast(getString(R.string.playlist_deleted, name))
                refreshPlaylistsPage()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 「添加到歌单」：列出自建歌单（含「新建歌单」入口）。 */
    private fun showAddToPlaylistDialog(song: Song) {
        val uri = song.uri.toString()
        val names = CustomPlaylistStore.names(this)
        val labels = names.toMutableList()
        labels.add(getString(R.string.playlist_create))
        AccentDialogBuilder(this)
            .setTitle(R.string.playlist_add_to)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == names.size) {
                    showCreatePlaylistDialog()
                } else {
                    val name = names[which]
                    if (CustomPlaylistStore.add(this, name, uri)) {
                        toast(getString(R.string.playlist_added_to, name))
                    } else {
                        toast(getString(R.string.playlist_already_in, name))
                    }
                    refreshPlaylistsPage()
                }
            }
            .show()
    }

    // ---------- 视频播放页 ----------
    /**
     * 该文件是否能作为视频播放（是否含**真实视频轨**）。
     *
     * 2.13 修复：原实现只看扩展名（`.mp4` / `.m4v` 一律算视频），
     * 但音声作品的纯音频文件常被改名为 `.mp4`（实测 `トラック01/03/06` 均只有一条 aac 音轨、
     * 零条视频轨）。这类文件混进视频列表后点开只有声音、画面是黑的或残留上一部视频的帧。
     *
     * **会读文件头**（首次判定某文件时有 IO），别在列表循环里逐首调用；
     * 列表过滤请用 [isVideoFileCached]。
     */
    private fun isVideoFile(uri: android.net.Uri?): Boolean {
        if (uri == null) return false
        // 扩展名不像视频容器 → 直接否（零 IO）
        if (!VideoFileRules.couldBeVideo(uri.lastPathSegment)) return false
        val key = uri.toString()
        videoFlagCache[key]?.let { return it }
        val has = VideoFileRules.resolve(true, probeVideoTrack(uri))
        videoFlagCache[key] = has
        return has
    }

    /**
     * 只查缓存的版本（2.13）：**不读文件头**，主线程可安全逐首调用。
     * 缓存未命中时按扩展名兜底为「是视频」，所以列表只会**先多后准**、不会漏掉真视频。
     * 结果由 [warmVideoFlags] 在后台补全后触发刷新。
     */
    private fun isVideoFileCached(uri: android.net.Uri?): Boolean {
        if (uri == null) return false
        if (!VideoFileRules.couldBeVideo(uri.lastPathSegment)) return false
        return videoFlagCache[uri.toString()] ?: true
    }

    /**
     * 探测文件是否含视频轨。
     * @return true/false = 探测成功；null = 无法判断（调用方按扩展名兜底）
     *
     * 用 `applicationContext`：本方法会被后台预热线程调用，不该持有 Activity 引用。
     */
    private fun probeVideoTrack(uri: android.net.Uri): Boolean? {
        return try {
            val ex = android.media.MediaExtractor()
            ex.setDataSource(applicationContext, uri, null)
            var has = false
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME)
                if (mime?.startsWith("video/") == true) {
                    has = true
                    break
                }
            }
            ex.release()
            has
        } catch (e: Exception) {
            PlaybackLog.log("video track probe failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** 打开视频页：方向跟随视频真实比例（横屏视频横屏、竖屏视频竖屏），绑定画面。 */
    private fun openVideoPage() {
        val song = playbackService?.currentSongSafe() ?: return
        videoW = 0
        videoH = 0
        try {
            val r = android.media.MediaMetadataRetriever()
            r.setDataSource(this, song.uri)
            var mw = r
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            var mh = r
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            // MMR 给的是「存储尺寸」，不含旋转角（2.13 修复）：
            // 手机竖拍的视频常以横屏存储 + rotation=90，直接用会让宽高比颠倒，
            // fitVideoSurface 按错比例缩放 → 画面被压成一条窄带/只显示一部分。
            val rot = r
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            r.release()
            if (rot == 90 || rot == 270) {
                val t = mw
                mw = mh
                mh = t
            }
            videoW = mw
            videoH = mh
            PlaybackLog.log("video open: mmr ${mw}x$mh rot=$rot")
        } catch (e: Exception) {
            PlaybackLog.log("video open: mmr FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
        // 优先用播放器解码后的真实尺寸（retriever 给的是存储方向，旋转视频会错）
        val (sw, sh) = playbackService?.currentVideoSize() ?: (0 to 0)
        if (sw > 0 && sh > 0) {
            videoW = sw
            videoH = sh
        }
        PlaybackLog.log(
            "video open: final size ${videoW}x$videoH (player=${sw}x$sh) " +
                "surfaceAttached=$videoSurfaceAttached"
        )
        requestedOrientation = when {
            videoW > videoH ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            videoH > videoW ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        // 播放器后续解出/修正尺寸时同步
        playbackService?.onVideoSizeChanged = { w, h -> onVideoSizeReady(w, h) }
        showPage(Page.VIDEO)
        // 2.13：进入视频页后按「补绑 → 隐藏旧帧 → 适配画面」的顺序处理，缺一不可：
        // ① 补绑：从视频列表点进来时 TextureView 的 SurfaceTexture 可能已存在且可见
        //    （view 只是 GONE→VISIBLE），不会再触发 onSurfaceTextureAvailable，
        //    不主动绑定就是**全黑**（粉丝反馈「点别的就黑了」）。
        // ② 隐藏旧帧：必须**在绑定之后**判断——否则 videoSurfaceAttached 还是 false，
        //    隐藏会被跳过，新视频首帧到来前一直显示上一个视频的残留帧（粉丝反馈的原 bug）。
        //    放在这里而不是只靠 onSongChanged：点视频时执行顺序是
        //    `playSong()`（内部 showPage(PLAYER)）→ `openVideoPage()`（showPage(VIDEO)），
        //    切歌那一刻 page 还是 PLAYER，onSongChanged 里那次调用会被跳过。
        // ③ 适配：不能干等 onVideoSizeChanged——部分视频/机型不回调该事件，
        //    画面会一直沿用**上一个视频的矩阵**（放大到只剩局部，或位移出可视区变黑）。
        videoSurface.post {
            if (page != Page.VIDEO) return@post
            ensureVideoSurfaceBound()
            awaitVideoFirstFrame()
            fitVideoSurface(videoSurface.width, videoSurface.height)
        }
        seekVideo.max = playbackService?.currentDuration() ?: 0
        txtVideoHint.visibility =
            if (playbackService?.isPlayingSafe() == true) View.GONE else View.VISIBLE
        findViewById<ImageButton>(R.id.btnVideoPlay).setImageResource(
            if (playbackService?.isPlayingSafe() == true) R.drawable.ic_pause
            else R.drawable.ic_play
        )
    }

    /** 播放器解出真实视频尺寸：修正方向并重新适配画面。 */
    private fun onVideoSizeReady(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || page != Page.VIDEO) return
        val changed = videoW != w || videoH != h
        videoW = w
        videoH = h
        PlaybackLog.log("video onSizeReady ${w}x$h changed=$changed attached=$videoSurfaceAttached")
        val target = when {
            w > h -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            h > w -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (target != requestedOrientation) {
            requestedOrientation = target
        }
        // 2.13：尺寸解出来是「能画了」的信号，此刻必须确保 surface 已绑定
        // （切歌瞬间 attachVideoSurface 可能因播放器未就绪被延后）
        ensureVideoSurfaceBound()
        if (changed && videoSurfaceAttached) {
            // post 到下一帧：旋转刚触发时 view 尺寸可能还没完成重排，
            // 立刻取 width/height 会拿到旧值（1.31 错位修复）
            videoSurface.post {
                if (videoSurfaceAttached && page == Page.VIDEO) {
                    fitVideoSurface(videoSurface.width, videoSurface.height)
                }
            }
        } else if (videoSurfaceAttached) {
            fitVideoSurface(videoSurface.width, videoSurface.height)
        }
    }

    /**
     * 确保视频画面已绑定到播放器（2.13）。
     *
     * 为什么必须主动做：`onSurfaceTextureAvailable` 只在 SurfaceTexture **首次创建**时回调。
     * 而这个 TextureView 长住在布局里（只切 visibility），从视频列表点进另一个视频时
     * SurfaceTexture 早就存在了 → **不会再回调 available** → 没人调 attachVideoSurface
     * → MediaPlayer 没有输出目标 → **全黑**（粉丝反馈「点别的就黑了」）。
     * 这里在每次进入视频页时检查并补绑；幂等（重复绑定只是重设一次 surface）。
     */
    private fun ensureVideoSurfaceBound() {
        if (!videoSurface.isAvailable) {
            PlaybackLog.log("video surface not available yet, wait for callback")
            return
        }
        if (videoSurfaceAttached) return
        val st = videoSurface.surfaceTexture
        if (st == null) {
            PlaybackLog.log("video surface isAvailable but surfaceTexture null")
            return
        }
        playbackService?.attachVideoSurface(android.view.Surface(st))
        videoSurfaceAttached = true
        PlaybackLog.log("video surface rebound on page open")
    }

    /**
     * 视频画面完整显示（fit：等比缩放、居中、宁可黑边不裁切）。
     * 画面区域 = 视频 FrameLayout，不含底部进度条。
     *
     * 关键：`TextureView` 默认把画面**拉伸铺满**自己的边界（fitXY），
     * 且 `setTransform` 的矩阵作用在 **view 空间** —— 所以缩放比必须是「目标尺寸 / view 尺寸」。
     * 早先写成「view 像素 / 视频像素」会二次缩放：view 比视频大时画面被放大溢出、四周被裁，
     * 表现为「只显示一部分 / 画面不完整 / 被拉伸」（粉丝与弱志实测均为此）。
     * 几何计算抽到 [VideoFit]（纯函数 + 单测覆盖），这里只负责落地成矩阵。
     *
     * 另：任何一次调用都必须给出确定矩阵 —— 尺寸不全时退回 [idleTransform]，
     * 绝不能什么都不做（那会沿用上一个视频的矩阵）。
     */
    private fun fitVideoSurface(viewW: Int, viewH: Int) {
        val f = VideoFit.fit(viewW, viewH, videoW, videoH)
        if (f == null) {
            // 尺寸不全：退回「按 16:9 估」的中性变换，目的是覆盖掉上一个视频的矩阵
            videoSurface.setTransform(idleTransform(viewW, viewH))
            PlaybackLog.log(
                "video fit fallback (size unknown) v=${videoW}x$videoH view=${viewW}x$viewH"
            )
            return
        }
        applyFit(f)
        PlaybackLog.log("video fit ${videoW}x$videoH -> ${viewW}x$viewH")
    }

    /** 把适配结果落成矩阵。 */
    private fun applyFit(f: VideoFit.Fit) {
        val m = android.graphics.Matrix()
        m.setScale(f.scaleX, f.scaleY)
        m.postTranslate(f.dx, f.dy)
        videoSurface.setTransform(m)
    }

    /**
     * 尺寸未知时的中性变换（2.13）：按横屏 16:9 估算，**按比例完整放进** view。
     * 唯一目的是主动覆盖掉上一个视频的矩阵；绝不放大到只剩局部。
     */
    private fun idleTransform(viewW: Int, viewH: Int): android.graphics.Matrix {
        val m = android.graphics.Matrix()
        VideoFit.fit(viewW, viewH, 1920, 1080)?.let {
            m.setScale(it.scaleX, it.scaleY)
            m.postTranslate(it.dx, it.dy)
        }
        return m
    }

    /** 关闭视频页：脱离画面（播放不中断），恢复竖屏。 */
    private fun closeVideoPage() {
        videoLongPressHandler.removeCallbacksAndMessages(null)
        // 清掉「等首帧」状态，避免回到视频页时残留隐藏态（2.13）
        videoFrameHandler.removeCallbacksAndMessages(null)
        videoFramePending = false
        videoSurface.alpha = 1f
        if (videoSpeedUp) {
            videoSpeedUp = false
            playbackService?.setSpeed(1f)
        }
        playbackService?.attachVideoSurface(null)
        videoSurfaceAttached = false
        playbackService?.onVideoSizeChanged = null
        requestedOrientation =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        showPage(Page.PLAYER)
    }

    /** 视频页触摸：单击暂停/播放，点左半屏回退 10s、右半屏快进 10s，长按 2 倍速。 */
    private fun handleVideoTouch(v: View, ev: android.view.MotionEvent): Boolean {
        when (ev.action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                videoDownX = ev.x
                videoSpeedUp = false
                videoLongPressHandler.removeCallbacksAndMessages(null)
                videoLongPressHandler.postDelayed({
                    videoSpeedUp = true
                    playbackService?.setSpeed(2f)
                }, 400)
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                videoLongPressHandler.removeCallbacksAndMessages(null)
                if (videoSpeedUp) {
                    videoSpeedUp = false
                    playbackService?.setSpeed(1f)
                } else {
                    val svc = playbackService
                    val dur = svc?.currentDuration() ?: 0
                    val pos = svc?.currentPosition() ?: 0
                    val leftZone = v.width * videoTapZonePercent() / 100f
                    if (videoDownX < leftZone) {
                        svc?.seekTo((pos - 10000).coerceAtLeast(0))
                    } else {
                        svc?.seekTo((pos + 10000).coerceAtMost(dur))
                    }
                }
            }
        }
        return true
    }

    private fun refreshCdCover() {
        // 用 Service 当前歌曲（不依赖 Activity 队列，后台/闹钟恢复播放也能刷新）
        val song = playbackService?.currentSongSafe() ?: return
        android.util.Log.d("ShiYinCover", "refreshCdCover song=${song.uri} key=$currentCoverKey")
        CoverLoader.invalidate(song.uri.toString())
        imgCd.setImageResource(R.drawable.ic_music_tinted)
        CoverLoader.load(this, song.uri, coverLoadSize(), folder = song.folder, songSize = song.size) { bmp ->
            android.util.Log.d("ShiYinCover", "refreshCdCover bmp=${bmp != null} key=$currentCoverKey")
            if (song.uri.toString() != currentCoverKey) return@load
            // 清除封面且无内嵌/歌单封面兜底时 bmp 为 null → 背景退回自定义图/纯色（2.12.1）
            if (bmp != null) {
                imgCd.setImageBitmap(bmp)
                currentCoverBmp = bmp
                applyPlayerBackground(bmp)
            } else {
                imgCd.setImageResource(R.drawable.ic_music_tinted)
                currentCoverBmp = null
                applyPlayerBackground(null)
            }
            // 手动设置/清除封面后，封面背景要同步换图
            applyPageBackground()
        }
    }

    /**
     * 切歌时隐藏旧帧（2.13）。
     * TextureView 会保留上一个视频的最后一帧，新视频首帧到来前一直显示旧画面——
     * 粉丝反馈的「点不同视频画面是之前的视频，但音频正常」就是这个。
     * 做法：先把画面设为透明（露出黑色底），等 onSurfaceTextureUpdated 收到新首帧再显示。
     * 必须有超时兜底：个别设备/纯音频不回调 updated，否则会一直黑屏。
     *
     * 2.13 收紧：这条「先隐藏」是**主动制造黑屏**，一旦首帧回不来就是用户看到的全黑。
     * 因此①只在确实在视频页、且 surface 已绑定（有新帧可期）时才隐藏；
     * ②超时从 2 秒缩到 1.2 秒，把最坏黑屏时间压到最短。
     */
    private fun awaitVideoFirstFrame() {
        if (page != Page.VIDEO) return
        // surface 没绑上时不可能有新帧到达，隐藏等于直接黑屏 —— 此时保持原画面
        if (!videoSurfaceAttached || !videoSurface.isAvailable) {
            PlaybackLog.log("video awaitFirstFrame skipped (surface not ready)")
            return
        }
        videoFramePending = true
        videoFrameReadyAfter = System.currentTimeMillis() + FRAME_GRACE_MS
        videoSurface.alpha = 0f
        videoFrameHandler.removeCallbacksAndMessages(null)
        videoFrameHandler.postDelayed({
            // 超时兜底：还没等到新帧就直接显示（宁可短暂旧帧，不能黑屏）
            if (videoFramePending) {
                videoFramePending = false
                videoSurface.alpha = 1f
                PlaybackLog.log("video first-frame timeout, show anyway")
            }
        }, 1200)
    }

    /** 播放页背景：封面背景 > 自定义背景图 > 封面主色渐变（暗化保证可读）。 */
    private fun applyPlayerBackground(cover: Bitmap?) {
        // 封面背景开启且有封面时，以封面铺满为准，不再叠主色渐变（2.12.1）
        if (coverBgEnabled() && currentCoverBmp != null) return
        val bgUri = BgManager.bgUri(this)
        if (bgUri != null) {
            BgManager.apply(viewPlayer, bgUri)
            return
        }
        if (cover == null) {
            viewPlayer.background = null
            return
        }
        try {
            val color = Bitmap.createScaledBitmap(cover, 1, 1, true).getPixel(0, 0)
            val blend = { c: Int, ratio: Float ->
                android.graphics.Color.rgb(
                    (android.graphics.Color.red(c) * ratio).toInt().coerceIn(0, 255),
                    (android.graphics.Color.green(c) * ratio).toInt().coerceIn(0, 255),
                    (android.graphics.Color.blue(c) * ratio).toInt().coerceIn(0, 255)
                )
            }
            val gd = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(blend(color, 0.5f), blend(color, 0.25f))
            )
            viewPlayer.background = gd
        } catch (e: Exception) {
            viewPlayer.background = null
        }
    }

    private fun translationProvider(): TranslationProvider =
        when (prefs.getString(KEY_TRANS_PROVIDER, TranslationProvider.OPENAI.id)) {
            TranslationProvider.BAIDU.id -> TranslationProvider.BAIDU
            TranslationProvider.YOUDAO.id -> TranslationProvider.YOUDAO
            TranslationProvider.LOCAL.id -> TranslationProvider.LOCAL
            else -> TranslationProvider.OPENAI
        }

    /**
     * 组装当前 provider 的配置。
     *
     * @param cancel 本地离线引擎用的取消钩子。云端引擎每次请求很短、用不到；
     *   本地引擎逐行推理可能跑很久，调用方传入「本次请求是否已作废」的判断。
     */
    private fun translationConfig(cancel: () -> Boolean = { false }): TranslationConfig {
        val provider = translationProvider()
        val base = prefs.getString("${provider.id}_base", null)
            ?: if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_BASE, null).orEmpty() else ""
        val key = prefs.getString("${provider.id}_key", null)
            ?: if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_KEY, null).orEmpty() else ""
        val model = prefs.getString("${provider.id}_model", null)
            ?: if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_MODEL, null).orEmpty() else ""
        return when (provider) {
            TranslationProvider.BAIDU -> TranslationConfig(
                provider = provider,
                appId = base,
                secretKey = key
            )
            TranslationProvider.YOUDAO -> TranslationConfig(
                provider = provider,
                appId = base,
                secretKey = key
            )
            TranslationProvider.OPENAI -> TranslationConfig(
                provider = provider,
                baseUrl = base,
                apiKey = key,
                model = model
            )
            TranslationProvider.LOCAL -> TranslationConfig(
                provider = provider,
                mtModelDir = MtModelManager.modelDir(this).absolutePath,
                mtBeams = prefs.getInt(KEY_MT_BEAMS, 1).coerceIn(1, 8),
                mtCancel = cancel
            )
        }
    }

    private fun translationEngine(): TranslationEngine =
        TranslationEngines.forProvider(translationProvider())

    /**
     * 当前 provider 是否已具备「可以发起翻译」的条件。
     *
     * 本地离线引擎的前提不是 API Key，而是**模型已下载**
     * —— 判断错了会让用户看到「请先配置 API Key」这种驴唇不对马嘴的提示。
     */
    private fun hasTranslationConfig(): Boolean {
        val provider = translationProvider()
        if (provider == TranslationProvider.LOCAL) {
            return MtModelManager.isModelReady(this)
        }
        val base = prefs.getString("${provider.id}_base", null)
            ?: if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_BASE, null).orEmpty() else ""
        val key = prefs.getString("${provider.id}_key", null)
            ?: if (provider == TranslationProvider.OPENAI) prefs.getString(KEY_TRANS_KEY, null).orEmpty() else ""
        val baseValue = base.trim()
        val keyValue = key.trim()
        return if (provider == TranslationProvider.OPENAI) {
            keyValue.isNotEmpty()
        } else {
            baseValue.isNotEmpty() && keyValue.isNotEmpty()
        }
    }

    /**
     * 该行是否已达重试上限、应跳过（2.13 熔断）。
     * 防止「永久失败的行」被每个窗口反复重发把费用放大几十倍。
     */
    private fun shouldSkipLine(uriKey: String, line: Int): Boolean =
        (transFailCount[uriKey]?.get(line) ?: 0) >= MAX_LINE_RETRY

    /**
     * 记录一次翻译尝试的结果（2.13 熔断）。
     * 成功的行清掉计数（说明只是偶发失败，下次不再拦）；失败的行累计。
     */
    private fun recordTranslateAttempt(
        uriKey: String,
        attempted: List<Pair<Int, String>>,
        result: EngineTranslationResult
    ) {
        val m = transFailCount.getOrPut(uriKey) { HashMap() }
        for ((line, _) in attempted) {
            if (line in result.translations) {
                m.remove(line)
            } else {
                m[line] = (m[line] ?: 0) + 1
            }
        }
    }

    private fun translateCurrentLyric(skipOld: Boolean = false) {
        val lines = lyricLines
        if (lines.isEmpty()) {
            toast(getString(R.string.no_lyric))
            return
        }
        if (!hasTranslationConfig()) {
            toast(getString(R.string.trans_no_key))
            showTransSettingsDialog()
            return
        }
        if (asrRunning) { toast(getString(R.string.asr_busy_running)); return }
        val sheet = translationPage ?: return
        if (!pageIsCurrent(sheet)) return
        if (!skipOld && sheet.previous().any { (i, _) -> i in lines.indices && i !in visibleTranslations }) {
            AccentDialogBuilder(this)
                .setTitle("找到了旧版译文")
                .setMessage("旧版只记录了行号。可先核对并沿用，避免重复翻译。重新翻译仍会保留旧稿。")
                .setPositiveButton("核对旧译文") { _, _ ->
                    if (pageIsCurrent(sheet)) showPreviousTranslations(sheet)
                }
                .setNeutralButton("重新翻译") { _, _ ->
                    if (pageIsCurrent(sheet)) translateCurrentLyric(skipOld = true)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val engine = translationEngine()
        if (translating) return
        translating = true
        val requestGeneration = armTranslationTimeout()
        // 取消钩子：用户主动点了「取消」（transCancelled），或本次请求已被新请求取代
        val cfg = translationConfig { transCancelled || translationGeneration != requestGeneration }
        btnTranslate.isEnabled = false
        btnTranslate.text = getString(R.string.translating)

        val cache = sheet.view()
        val toTranslate = if (transFailedLines.isNotEmpty()) {
            transFailedLines
        } else {
            lines.withIndex().filter { it.index !in cache }.map { it.index to it.value.text }
        }
        if (toTranslate.isEmpty()) {
            finishTranslationState()
            btnTranslate.isEnabled = true
            btnTranslate.text = getString(R.string.translate)
            toast(getString(R.string.trans_ok))
            return
        }

        // 状态行同时承载进度与「取消」按钮：本地离线逐行推理一次可能几十分钟，
        // 只有按钮文字上的进度、又没有取消入口，用户只能杀进程（3.0 修复）
        asrStatusRowVisible(true)
        txtAsrStatus.text = getString(R.string.translating)

        Thread {
            val result = try {
                engine.translate(toTranslate, cfg) { done, total ->
                    // 本地引擎逐行推进，实时回显进度；云端引擎通常只在结束时回调一次
                    if (total > 1) {
                        kickTranslationTimeout() // 还在出进度 = 没卡死，看门狗顺延
                        runOnUiThread {
                            if (translationGeneration == requestGeneration && translating) {
                                txtAsrStatus.text = getString(R.string.asr_trans_progress, done, total)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                EngineTranslationResult(emptyMap(), "请求异常：${e.message}")
            }
            runOnUiThread {
                if (translationGeneration != requestGeneration) return@runOnUiThread
                val cancelled = transCancelled
                finishTranslationState()
                btnTranslate.isEnabled = true
                btnTranslate.text = getString(R.string.translate)
                // 翻译结束必须收起状态行：它同时是「生成歌词」按钮的置灰开关（见 asrStatusRowVisible），
                // 不收起来就会留下一行「正在翻译… 451/451」的残影、且「生成歌词」再也点不动（粉丝反馈）
                if (!asrRunning) asrStatusRowVisible(false)
                // 返回结果与请求时的歌曲、服务和歌词快照绑定。
                sheet.merge(result.translations)
                // 只有请求发起时的歌仍是当前歌，才刷新界面状态，避免旧歌数据串进新歌（1.30）
                if (pageIsCurrent(sheet)) {
                    transFailedLines = toTranslate.filter { it.first !in result.translations }
                    refreshTranslations(sheet)
                    when {
                        cancelled -> toast(
                            if (result.translations.isEmpty()) getString(R.string.trans_cancelled)
                            else getString(
                                R.string.trans_cancelled_saved,
                                result.translations.size
                            )
                        )
                        result.translations.isEmpty() && result.error != null ->
                            showTransError("翻译失败：${result.error}")
                        result.translations.isEmpty() ->
                            toast(getString(R.string.trans_all_fail))
                        transFailedLines.isNotEmpty() && result.error != null ->
                            showTransError("部分翻译失败：${result.error}")
                        transFailedLines.isNotEmpty() ->
                            toast(getString(R.string.trans_partial_fail, transFailedLines.size))
                        else -> toast(getString(R.string.trans_ok))
                    }
                }
            }
        }.start()
    }

    /** 用可滚动对话框显示翻译错误（完整内容，不受 toast 两行限制）。 */
    private fun showTransError(msg: String) {
        AccentDialogBuilder(this)
            .setTitle(R.string.translate)
            .setMessage(msg)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    /**
     * 长按「翻译」按钮弹出的菜单（3.0.8）。
     *
     * 以前长按是**直接**删译文 —— 一个危险操作藏在长按里，误触就没了。
     * 现在改成菜单：导出歌词（双语/只译文/只原文）+ 删除。
     *
     * 粉丝（B 站「月夜伴花落」）：「翻译出来的文本可以导出来吗，现在的好像
     * 导出来的只有日文 lrc 歌词文件」——以前译文只活在缓存里，从不落盘。
     */
    private fun showTranslationMenu() {
        val song = lastSong
        if (song == null) {
            toast(getString(R.string.trans_none))
            return
        }
        val hasTrans = visibleTranslations.isNotEmpty()
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        // 没有译文时只给「只导原文」，导译文/双语出来是空的
        if (hasTrans) {
            labels.add(getString(R.string.trans_export_bilingual))
            actions.add { exportLyric(LyricExportRules.Mode.BILINGUAL) }
            labels.add(getString(R.string.trans_export_only))
            actions.add { exportLyric(LyricExportRules.Mode.TRANSLATION_ONLY) }
        }
        labels.add(getString(R.string.trans_export_original))
        actions.add { exportLyric(LyricExportRules.Mode.ORIGINAL) }
        val sheet = translationPage
        if (sheet != null && sheet.hasHistory()) {
            labels.add("查看历史译文")
            actions.add { showPreviousTranslations(sheet) }
        }
        labels.add(getString(R.string.translation_manager))
        actions.add { showTranslationManager() }
        if (hasTrans || sheet?.hasHistory() == true) {
            labels.add(getString(R.string.delete))
            actions.add { deleteCurrentTranslation() }
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.trans_menu_title)
            .setItems(labels.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 在后台导出快照，已有同名文件时另存副本。 */
    private fun exportLyric(mode: LyricExportRules.Mode) {
        val song = lastSong ?: return
        val trans = visibleTranslations
        if (lyricLines.isEmpty()) {
            toast(getString(R.string.lyric_no_time))
            return
        }
        val lines = lyricLines.toList()
        val trees = savedTreeUris()
        lyricTask({
            check(LyricExportRules.hasContent(lines, trans, mode)) { getString(R.string.trans_none) }
            SpeechRecManager.saveLrcNextToAudio(
                this, song.uri, trees, LyricExportRules.build(lines, trans, mode),
                LyricExportRules.fileNameSuffix(mode)
            )
        }) { where ->
            if (where != null) toast(getString(R.string.trans_export_done, where))
            else toast(getString(R.string.trans_export_failed))
        }
    }

    private val translationManager by lazy {
        TranslationManagerDialog(this, { AccentDialogBuilder(this) }) {
            translationPage?.let { refreshTranslations(it) }
        }
    }

    private fun showTranslationManager() {
        val lib = library
        if (lib == null || lib.allSongs.isEmpty()) {
            toast("请先扫描音乐库，再找回旧版译文")
            return
        }
        translationManager.show(lib, translationProvider().displayName)
    }

    private fun showPreviousTranslations(sheet: TranslationVault.Page) {
        val old = sheet.previous()
        val rows = old.toSortedMap().map { (i,t) -> "原第 ${i+1} 行 · $t" } + sheet.history()
        if (rows.isEmpty()) return
        val dialog = AccentDialogBuilder(this)
            .setTitle(if (old.isEmpty()) "历史译文 · 点按复制" else "旧版译文 · 请先核对行号")
            .setItems(rows.toTypedArray()) { _, i ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("译文", rows[i]))
                toast("已复制")
            }
            .setNegativeButton(R.string.close, null)
        if (old.isNotEmpty()) dialog.setPositiveButton("按旧行号补入空行") { _, _ ->
            if (pageIsCurrent(sheet)) {
                sheet.adoptPrevious()
                refreshTranslations(sheet)
            }
        }
        dialog.show()
    }

    /** 删除当前歌曲已保存的翻译（长按翻译按钮触发，1.30）。 */
    private fun deleteCurrentTranslation() {
        val sheet = translationPage ?: return
        AccentDialogBuilder(this)
            .setTitle(R.string.translate)
            .setMessage("删除当前翻译服务为这首歌保存的全部译文？包含历史译文和手动校对。")
            .setPositiveButton(R.string.delete) { _, _ ->
                if (translating) {
                    toast(getString(R.string.trans_busy))
                    return@setPositiveButton
                }
                if (!pageIsCurrent(sheet)) return@setPositiveButton
                sheet.clear()
                transFailedLines = emptyList()
                applyTranslations(emptyMap())
                playbackService?.reloadLyricTranslations()
                toast(getString(R.string.trans_deleted))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- 歌词校准（2.2）：整体 ± 偏移 ----------

    private fun showLyricOffsetDialog() {
        val song = lastSong
        if (song == null) {
            toast(getString(R.string.no_lyric))
            return
        }
        if (asrRunning) {
            toast(getString(R.string.offset_busy_asr))
            return
        }
        if (LyricOffset.saving) {
            toast("正在保存上次校准，请稍候")
            return
        }
        withLyricSource(song) { store, source ->
            if (playbackService?.currentSongSafe()?.uri == song.uri) showOffsetControls(song, store, source)
        }
    }

    private fun showOffsetControls(song: Song, store: LyricStore, source: LyricStore.Source?) {
        lyricOffsetSong = song
        lyricOffsetExtra = LyricOffset.load(this, song.uri.toString())
        lyricOffsetFileTag = source?.let { SubtitleParser.detectOffset(it.text) } ?: 0
        val writable = source != null && source.writable && LyricOffset.hasTimeTag(source.text)

        val txtOffset = TextView(this).apply {
            gravity = android.view.Gravity.CENTER
            textSize = 15f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(8f), 0, dp(8f))
        }
        lyricOffsetLabelView = txtOffset

        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        for (delta in intArrayOf(-300, -100, 100, 300)) {
            val b = Button(this).apply {
                text = String.format(Locale.US, "%+.1fs", delta / 1000.0)
                setOnClickListener {
                    lyricOffsetExtra = (lyricOffsetExtra + delta).coerceIn(-60000, 60000)
                    applyLyricOffsetNow()
                }
            }
            // 四个按钮等分一行（weight=1），窄屏也不会把 +0.3s 挤出对话框
            val lp = android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            lp.setMargins(dp(3f), 0, dp(3f), 0)
            b.layoutParams = lp
            row.addView(b)
        }

        val rowReset = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.offset_reset)
                setOnClickListener {
                    // 整体归零，先在应用内抵消文件自带偏移。
                    lyricOffsetExtra = (0 - lyricOffsetFileTag).coerceIn(-60000, 60000)
                    applyLyricOffsetNow()
                }
            })
        }

        val txtHint = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, dp(10f), 0, 0)
            text = "每次调整立即生效并记在本机。" + if (writable)
                "点击「写入文件」会备份原稿，其他播放器也能使用这个偏移。"
            else "当前歌词只读、来源不明或没有时间标签，仅在本机生效。"
        }

        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24f), dp(16f), dp(24f), dp(4f))
            addView(txtOffset)
            addView(row)
            addView(rowReset)
            addView(txtHint)
        }

        val dialog = AccentDialogBuilder(this)
            .setTitle(R.string.offset_title)
            .setView(box)
            .setNegativeButton(R.string.close, null)
        if (source != null && writable) {
            dialog.setPositiveButton("写入文件") { _, _ ->
                writeLyricOffsetToFile(song, store, source, lyricOffsetExtra)
            }
        }
        dialog.show().setOnDismissListener { lyricOffsetLabelView = null }
        refreshLyricOffsetLabel()
    }

    private fun refreshLyricOffsetLabel() {
        val v = lyricOffsetLabelView ?: return
        v.text = getString(
            R.string.offset_current,
            fmtOffsetMs(lyricOffsetExtra + lyricOffsetFileTag),
            fmtOffsetMs(lyricOffsetFileTag)
        )
    }

    private fun fmtOffsetMs(ms: Int): String =
        if (ms == 0) "0s" else String.format(Locale.US, "%+.1fs", ms / 1000.0)

    private fun applyLyricOffsetNow() {
        val song = lyricOffsetSong ?: return
        // 发起校准时的歌已经切走：不再把偏移写进别的歌（1.30 串歌教训）
        if (LyricOffset.saving || asrRunning || playbackService?.currentSongSafe()?.uri != song.uri) return
        playbackService?.applyLyricOffset(lyricOffsetExtra)
        // onSongChanged 会把倍速按钮重置为 1x，需回写真实倍速（1.33 的坑）
        val spd = playbackService?.currentSpeed() ?: 1f
        btnSpeed.text = if (spd == 1f) "1x" else "${spd}x"
        refreshLyricOffsetLabel()
    }

    private fun writeLyricOffsetToFile(
        song: Song, store: LyricStore, source: LyricStore.Source, extra: Int
    ) {
        if (extra == 0 || LyricOffset.saving || asrRunning ||
            playbackService?.currentSongSafe()?.uri != song.uri || lastLyricName != source.name) return
        ++lyricSourceTicket
        LyricOffset.saving = true
        lyricTask({
            try {
                store.writeOffset(source, extra)
            } finally {
                LyricOffset.saving = false
            }
        }) {
            if (playbackService?.currentSongSafe()?.uri == song.uri) playbackService?.reloadCurrentLyric()
            toast(getString(R.string.offset_saved_file))
        }
    }

    /**
     * 自动翻译：开关开启时，播放非中文歌词且未翻译过的歌曲自动翻译。
     * 约束：仅非中文歌词；每首歌只翻译一遍（缓存已存在或已尝试过则跳过）。
     */
    private fun maybeAutoTranslate(song: Song?, lines: List<SubtitleLine>) {
        if (!prefs.getBoolean(KEY_AUTO_TRANS, false)) return
        if (song == null || lines.isEmpty()) return
        if (translating) return
        if (!hasTranslationConfig()) return
        if (asrRunning || translationPage?.hasHistory() != false) return
        if (LyricTranslator.isChinesePrimarily(lines) ||
            AsrTranslationPolicy.isChineseSource(this, song.uri.toString(), lines)) return
        translateCurrentLyric()
    }

    private fun showAboutDialog() {
        val view = layoutInflater.inflate(R.layout.about_dialog, null)
        view.findViewById<TextView>(R.id.txtAboutSupport).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SUPPORT_URL)))
            } catch (e: Exception) {
                toast("无法打开浏览器")
            }
        }
        AccentDialogBuilder(this)
            .setView(view)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    /** 导出播放运行日志（1.34）：滚动窗口展示 + 一键复制，用户发给作者定位播放异常。 */
    /** 歌词识别入口（1.33.1 实验）：模型未就绪先引导下载，就绪后选音频生成 lrc。 */
    /**
     * 删除已下载的识别模型（3.0.1）。
     *
     * 为什么需要：就绪判定只能保证「文件长度对」，**保证不了内容没坏** —— 旧版下载断流
     * 留下的半截文件、或内容损坏的文件，一跑就闪退（而且多是 native 崩，连崩溃日志都抓不到）。
     * 给一个「删掉重下」的入口，既让卡住的用户能自救，也能帮我们排除这一类原因。
     */
    private fun confirmDeleteAsrModel() {
        AccentDialogBuilder(this)
            .setTitle(R.string.asr_delete_model)
            .setMessage(
                getString(
                    R.string.asr_delete_model_confirm,
                    SpeechRecManager.currentSpec(this).displayName,
                    SpeechRecManager.currentSpec(this).sizeMb
                )
            )
            .setPositiveButton(R.string.ok) { _, _ ->
                val ok = try {
                    SpeechRecManager.clearModelFiles(SpeechRecManager.modelDir(this), SpeechRecManager.currentSpec(this))
                } catch (e: Exception) {
                    false
                }
                PlaybackLog.log("asr model deleted: $ok")
                toast(
                    getString(
                        if (ok) R.string.asr_model_deleted else R.string.asr_delete_failed
                    )
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAsrDialog() {
        val spec = SpeechRecManager.currentSpec(this)
        val ready = SpeechRecManager.isModelReady(this, spec)
        val builder = AccentDialogBuilder(this)
            .setTitle(R.string.asr_title)
            .setMessage(
                if (ready) {
                    getString(R.string.asr_ready_msg, spec.displayName)
                } else {
                    getString(R.string.asr_need_model_msg, spec.displayName, spec.sizeMb) +
                        "\n\n待补齐或修复（已校验的文件会保留）\n" +
                        SpeechRecManager.missingFiles(this, spec).joinToString("\n")
                }
            )
            .setNegativeButton(R.string.close, null)
        if (ready) {
            builder.setPositiveButton(R.string.asr_pick_audio) { _, _ ->
                try {
                    asrAudioPicker.launch(arrayOf("audio/*"))
                } catch (e: Exception) {
                    toast(getString(R.string.asr_failed, e.message))
                }
            }
        } else {
            builder.setPositiveButton(getString(R.string.asr_download_model, spec.sizeMb)) { _, _ ->
                showAsrDownloadDialog()
            }
        }
        // 3.1：语言切换 + 手动导入 + 删除模型都收进这一个菜单，
        // 因为 AlertDialog 只有三个按钮位，正面要留给「选音频 / 下载」这个主操作。
        builder.setNeutralButton(R.string.asr_model_choose) { _, _ -> showAsrModelMenu() }
        builder.show()
    }

    /**
     * 识别语言菜单（3.1）。
     *
     * 三项合一：切换语言、手动导入模型、删除当前语言的模型。
     * 删除也放这里而不是弹窗按钮上 —— 它是个「模型坏了才用」的自救入口，
     * 摆在主弹窗上容易被误点，而重下的代价是 79~165 MB（中文最小、日语最大）。
     */
    private fun showAsrModelMenu() {
        val cur = SpeechRecManager.currentSpec(this)
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        for (spec in AsrModelSpecs.ALL) {
            val downloaded = SpeechRecManager.isModelReady(this, spec)
            val mark = if (spec.id == cur.id) "✓  " else "     "
            val suffix = if (downloaded) "" else "（未下载）"
            labels.add(mark + spec.displayName + suffix)
            actions.add {
                if (spec.id != cur.id) {
                    prefs.edit()
                        .putString(SpeechRecManager.KEY_ASR_MODEL_ID, spec.id)
                        .apply()
                    toast(getString(R.string.asr_model_switched, spec.displayName))
                }
                showAsrDialog()
            }
        }
        if (cur.id == "ja") {
            val short = prefs.getBoolean(SpeechRecManager.KEY_JA_SHORT_WINDOWS, true)
            labels.add("日语分段 · " + if (short) "短窗（默认）" else "长窗")
            actions.add {
                AccentDialogBuilder(this)
                    .setTitle("日语识别分段")
                    .setSingleChoiceItems(arrayOf(
                        "短窗 · 每 3 秒处理一段，适合轻声和短句",
                        "长窗 · 每 18 秒处理一段，适合对照或节省算力"
                    ), if (short) 0 else 1) { dialog, index ->
                        prefs.edit().putBoolean(SpeechRecManager.KEY_JA_SHORT_WINDOWS, index == 0).apply()
                        dialog.dismiss()
                        toast("下次生成歌词时生效")
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
        labels.add(getString(R.string.asr_import_model))
        actions.add { asrModelPicker.launch(arrayOf("*/*")) }
        // 3.1：音频增强（VAD / 降噪）。放这里而不是弹窗按钮上 —— AlertDialog 只有
        // 三个按钮位，正面已经给了「选音频 / 下载」这个主操作。
        labels.add(getString(R.string.asr_enhance_title))
        actions.add { showEnhanceMenu() }
        // 只有当前语言下过模型，才给「删除」——否则删了个空目录没意义
        if (SpeechRecManager.isModelReady(this, cur)) {
            labels.add(getString(R.string.asr_delete_model))
            actions.add { confirmDeleteAsrModel() }
        }
        AccentDialogBuilder(this)
            .setTitle(R.string.asr_model_choose)
            .setItems(labels.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private val sileroVadPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || enhanceBusy()) return@registerForActivityResult
            val dialog = AccentDialogBuilder(this)
                .setTitle("导入 Silero VAD")
                .setMessage("正在验证模型并试运行…")
                .setCancelable(false)
                .show()
            AsrEnhance.importVad(this, uri) { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    dialog.dismiss()
                    if (error == null) {
                        toast("导入成功，已选中导入版，VAD 开关不变")
                        showEnhanceMenu()
                    } else {
                        AccentDialogBuilder(this)
                            .setTitle("导入失败")
                            .setMessage("$error\n原有模型和选择未更改。")
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
            }
        }

    /**
     * 音频增强菜单（3.1）：VAD 与降噪。
     *
     * 这是「复杂场景识别不准」的正解 —— 换更大模型收益有限（还可能在大模型
     * 上更爱幻听），而**输入端污染**才是主因：以前纯伴奏段也被硬塞给模型。
     *
     * 两项默认都**关**，理由不同：
     * - VAD：误判的代价是整窗内容全丢，而阈值没针对歌声调过。
     *   关掉最多多出几行无意义的词，用户看得见、能重识别；丢词则悄无声息。
     *   风险不对称，所以在真机验证前不该默认生效。
     * - 降噪：对已混好的音乐可能连带削掉人声细节，交给用户试。
     */
    private fun showEnhanceMenu() {
        if (enhanceBusy()) return
        val models = AsrEnhance.vadModels(this)
        val hasDenoise = AsrEnhance.hasDenoise(this)
        val vadOn = prefs.getBoolean(SpeechRecManager.KEY_ASR_VAD, false)
        val denoiseOn = prefs.getBoolean(SpeechRecManager.KEY_ASR_DENOISE, false)

        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (models.current == null) {
            labels.add(getString(R.string.asr_enhance_download))
            actions.add { downloadEnhanceModels(wantVad = true, wantDenoise = true) }
        } else {
            labels.add(
                (if (vadOn) "✓  " else "     ") + getString(R.string.asr_vad_title)
            )
            actions.add {
                prefs.edit().putBoolean(SpeechRecManager.KEY_ASR_VAD, !vadOn).apply()
                toast(
                    getString(
                        if (!vadOn) R.string.asr_enhance_on else R.string.asr_enhance_off,
                        getString(R.string.asr_vad_title)
                    )
                )
                showEnhanceMenu()
            }
            labels.add(
                (if (denoiseOn) "✓  " else "     ") + getString(R.string.asr_denoise_title) +
                    // 3.1.1：上次开降噪把进程崩掉的话，这一轮会自动跳过降噪。
                    // 必须在这里告诉用户，否则他会以为「开了没效果」。
                    if (denoiseOn && AsrEnhance.denoiseCrashedLastTime(this)) {
                        "  " + getString(R.string.asr_denoise_crashed_hint)
                    } else ""
            )
            actions.add {
                val turningOn = !denoiseOn
                prefs.edit()
                    .putBoolean(SpeechRecManager.KEY_ASR_DENOISE, turningOn)
                    .apply()
                // 用户重新打开 = 再给一次机会：清掉哨兵，下次识别会真的尝试降噪。
                if (turningOn) AsrEnhance.clearDenoiseCrashFlag(this)
                toast(
                    getString(
                        if (turningOn) R.string.asr_enhance_on else R.string.asr_enhance_off,
                        getString(R.string.asr_denoise_title)
                    )
                )
                showEnhanceMenu()
            }
        }

        for (source in models.available) {
            val current = source == models.current
            val title = "Silero VAD · ${source.label}"
            labels.add(if (current) "✓  $title（当前）" else "切换到 $title")
            actions.add {
                if (!current) {
                    if (AsrEnhance.chooseVad(this, source)) {
                        toast("已选中${source.label}，VAD 开关不变")
                    } else {
                        toast("该模型已不可用，请重新下载或导入")
                    }
                }
                showEnhanceMenu()
            }
        }
        if (models.current != null && AsrEnhance.VadSource.DOWNLOADED !in models.available) {
            labels.add("下载默认版 Silero VAD")
            actions.add { downloadEnhanceModels(wantVad = true, wantDenoise = false) }
        }
        val imported = AsrEnhance.VadSource.IMPORTED in models.available
        labels.add(if (imported) "重新导入 Silero VAD" else "导入 Silero VAD")
        actions.add {
            try {
                // 文件提供方通常没有为 .onnx 注册专用 MIME 类型。
                sileroVadPicker.launch(arrayOf("*/*"))
            } catch (_: android.content.ActivityNotFoundException) {
                toast("无法打开系统文件选择器")
            }
        }
        if (models.current != null && !hasDenoise) {
            labels.add("下载降噪模型")
            actions.add { downloadEnhanceModels(wantVad = false, wantDenoise = true) }
        }
        if (models.current != null || hasDenoise) {
            labels.add("删除全部增强模型")
            actions.add { confirmDeleteEnhanceModels() }
        }

        AccentDialogBuilder(this)
            .setTitle(R.string.asr_enhance_title)
            .setItems(labels.toTypedArray()) { _, which ->
                if (!enhanceBusy()) actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun enhanceBusy(): Boolean {
        if (!asrRunning) return false
        toast(getString(R.string.asr_busy_running))
        return true
    }

    private fun downloadEnhanceModels(wantVad: Boolean, wantDenoise: Boolean) {
        val dlg = AccentDialogBuilder(this)
            .setTitle(R.string.asr_enhance_title)
            .setMessage(R.string.asr_enhance_downloading)
            .setNegativeButton("后台下载", null)
            .show()
        AsrEnhance.download(
            this,
            wantVad = wantVad,
            wantDenoise = wantDenoise,
            onProgress = { },
            onDone = { ok, err ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val visible = dlg.isShowing
                    if (visible) dlg.dismiss()
                    toast(if (ok) getString(R.string.asr_enhance_ready)
                        else getString(R.string.asr_enhance_failed, err ?: ""))
                    if (visible && !asrRunning) showEnhanceMenu()
                }
            }
        )
    }

    private fun confirmDeleteEnhanceModels() {
        AccentDialogBuilder(this)
            .setTitle("删除全部增强模型？")
            .setMessage("将删除 Silero VAD 下载版、导入版和降噪模型。删除后需重新下载或导入。")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("全部删除") { _, _ ->
                if (!enhanceBusy()) deleteEnhanceModels()
            }
            .show()
    }

    private fun deleteEnhanceModels() {
        val ok = try {
            AsrEnhance.enhanceDir(this).deleteRecursively()
        } catch (e: Exception) {
            false
        }
        toast(
            getString(
                if (ok) R.string.asr_enhance_deleted else R.string.asr_delete_failed
            )
        )
        showEnhanceMenu()
    }

    /** 模型下载（后台线程 + 进度弹窗）。 */
    private fun showAsrDownloadDialog() {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val spec = SpeechRecManager.currentSpec(this)
        val dlg = AccentDialogBuilder(this)
            .setTitle(R.string.asr_title)
            .setMessage(getString(R.string.asr_downloading))
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled.set(true) }
            .setNeutralButton(R.string.asr_stuck_btn) { _, _ ->
                cancelled.set(true)
                showAsrStuckHelp()
            }
            .show()
        dlg.setOnCancelListener { cancelled.set(true) }
        SpeechRecManager.downloadModel(
            this,
            onProgress = { idx, pct ->
                runOnUiThread {
                    if (!dlg.isShowing) return@runOnUiThread
                    dlg.setMessage(getString(R.string.asr_downloading_file, idx + 1, spec.files.size, pct) +
                        "\n" + spec.files[idx].candidates.first())
                }
            },
            onDone = { ok, err ->
                runOnUiThread {
                    if (cancelled.get() || isDestroyed || isFinishing) return@runOnUiThread
                    if (dlg.isShowing) dlg.dismiss()
                    PlaybackLog.log("asr model download ok=$ok err=$err")
                    if (ok) {
                        toast(getString(R.string.asr_model_ready))
                        showAsrDialog()
                    } else {
                        toast(getString(R.string.asr_model_failed, err ?: ""))
                    }
                }
            },
            isCancelled = { cancelled.get() }
        )
    }

    private fun showAsrStuckHelp() {
        val spec = SpeechRecManager.currentSpec(this)
        val url = spec.filePage
        val missing = SpeechRecManager.missingFiles(this, spec)
        AccentDialogBuilder(this)
            .setTitle(R.string.asr_stuck_title)
            .setMessage(getString(R.string.asr_stuck_msg, spec.displayName, missing.joinToString("\n")))
            .setPositiveButton(R.string.asr_stuck_open) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: Exception) {
                    toast(getString(R.string.asr_stuck_no_browser))
                }
            }
            .setNeutralButton(R.string.asr_stuck_copy) { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("asr_model_url", url))
                toast(getString(R.string.asr_stuck_copied))
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    /** 检测音频同目录的台本文件（.txt/.srt），返回文本（供热词提升识别率）。 */
    private fun findScriptText(uri: Uri, trees: List<Uri>): String? {
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (e: Exception) {
            return null
        }
        for (tree in trees) {
            try {
                val treeDocId = DocumentsContract.getTreeDocumentId(tree)
                if (docId != treeDocId && !docId.startsWith("$treeDocId/")) continue
                val parentDocId = if (docId.contains('/')) docId.substringBeforeLast('/') else treeDocId
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    tree, parentDocId
                )
                // 2.14：先收集本目录全部 (docId, 文件名)，再在内存里筛选。
                // 识别「自动序号残留」需要知道原名在不在（见 LrcResidueRules），
                // 而原名可能排在编号文件之后，所以必须收完再判，不能边扫边判。
                val entries = mutableListOf<Pair<String, String>>()
                contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME
                    ),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        entries.add(id to name)
                    }
                }
                val allNames = entries.map { it.second }.toHashSet()
                val candidates = mutableListOf<Pair<Uri, String>>()
                for ((id, name) in entries) {
                    val lower = name.lowercase(Locale.getDefault())
                    if (lower.endsWith(".txt") || lower.endsWith(".srt")) {
                        // 跳过 SAF 自动序号残留（如 台本(1).txt）——那多半是识别产物，
                        // 当台本用会把上一次的歌词喂回去，越滚越脏（粉丝反馈的闭环）。
                        if (LrcResidueRules.isResidue(name, allNames)) {
                            PlaybackLog.log("asr script skip residue: $name")
                            continue
                        }
                        candidates.add(
                            DocumentsContract.buildDocumentUriUsingTree(tree, id) to name
                        )
                    }
                }
                for ((u, name) in candidates) {
                    val text = try {
                        contentResolver.openInputStream(u)?.use { input ->
                            val bytes = input.readBytes()
                            String(bytes, 0, minOf(bytes.size, 200_000), Charsets.UTF_8)
                        }
                    } catch (e: Exception) {
                        null
                    }
                    if (!text.isNullOrBlank()) {
                        PlaybackLog.log("asr script found: $name (${text.length} chars)")
                        return text
                    }
                }
            } catch (e: Exception) {
            }
        }
        return null
    }

    /** 歌词页「生成歌词」：检测台本 → 提示用台本识别（更准）或直接实时识别。 */
    private fun startAsrForCurrentSong() {
        val song = lastSong
        val ready = try {
            SpeechRecManager.isModelReady(this)
        } catch (e: Exception) {
            false
        }
        // 3.0.1：细粒度日志 —— 有粉丝「点生成歌词就闪退、却没有任何崩溃日志」，
        // 而这条路径（asr start 之前）此前一条日志都没有，完全看不出崩在哪一步。
        PlaybackLog.log("asr tap: ready=$ready song=${song?.title ?: "-"}")
        when {
            // 2.14 防呆：识别进行中就不要再弹这个对话框。
            // 旧实现只在 startAsrTranscribe 里拦 asrRunning，但对话框已经弹出来了——
            // 用户看到对话框会以为可以再来一次，反复点「生成歌词」，每次都走到
            // createLrcTarget；这正是「lrc(1)/(2)/(3)」残留的入口（粉丝反馈）。
            asrRunning -> toast(getString(R.string.asr_busy_running))
            song == null -> toast(getString(R.string.no_song))
            !ready -> showAsrDialog()
            else -> {
                val script = findScriptText(song.uri, savedTreeUris())
                PlaybackLog.log("asr script lookup: ${script?.length ?: 0}chars")
                val builder = AccentDialogBuilder(this)
                    .setTitle(R.string.asr_gen_short)
                if (script != null) {
                    builder.setMessage(getString(R.string.asr_script_found) + "\n\n先保存独立草稿，完成后再确认是否替换已有歌词。")
                        .setPositiveButton(R.string.asr_use_script) { _, _ ->
                            PlaybackLog.log("asr confirm: use script")
                            startAsrTranscribe(song.uri, script)
                        }
                        .setNeutralButton(R.string.asr_start_direct) { _, _ ->
                            PlaybackLog.log("asr confirm: direct")
                            startAsrTranscribe(song.uri, null)
                        }
                        .setNegativeButton(R.string.cancel, null)
                } else {
                    builder.setMessage("为《${song.title}》生成歌词？\n\n识别结果逐段保存为草稿，取消后仍可从歌词来源处恢复。已有歌词会在完成后询问是否替换。")
                        .setPositiveButton(R.string.ok) { _, _ ->
                            PlaybackLog.log("asr confirm: ok")
                            startAsrTranscribe(song.uri, null)
                        }
                        .setNegativeButton(R.string.cancel, null)
                }
                builder.show()
            }
        }
    }

    private fun asrStatusRowVisible(visible: Boolean) {
        runOnUiThread {
            findViewById<View>(R.id.asrStatusRow).visibility =
                if (visible) View.VISIBLE else View.GONE
            // 2.14 防呆：识别进行中把「生成歌词」置灰。
            // 与 startAsrForCurrentSong 开头的拦截是双保险——按钮灰掉让用户一眼看出
            // 「现在不能再点」，而不是点了弹提示；两者都指向同一个目的：
            // 不让识别被重复触发（重复触发正是 lrc(1)/(2)/(3) 残留的来源）。
            findViewById<Button>(R.id.btnGenLyric)?.isEnabled = !visible
            // 2.16：识别中即使还没有行，也不要显示「这首歌还没有歌词」的空状态
            updateLyricsEmpty()
        }
    }

    /**
     * 2.16：歌词页空状态显隐。
     *
     * 此前没有歌词时歌词页是**整屏空白**，用户不知道该做什么（粉丝反馈过）。
     * 判定与 ASR 状态联动：识别进行中（asrRunning）即便暂无行也不显示空状态，
     * 否则会和「正在识别」的状态行同时出现、互相矛盾。
     */
    private fun updateLyricsEmpty() {
        if (!::lyricsEmpty.isInitialized) return
        showLyricOrigin()
        val empty = lyricLines.isEmpty() && !asrRunning && playbackService?.lyricsLoading() != true
        lyricsEmpty.visibility = if (empty) View.VISIBLE else View.GONE
    }

    private fun updateAsrStatus(sec: Int, total: Int, lineCount: Int) {
        runOnUiThread {
            txtAsrStatus.text = getString(R.string.asr_status_running, sec, total, lineCount)
        }
    }

    private fun <T> lyricTask(work: () -> T, done: (T) -> Unit) {
        Thread {
            val result = runCatching(work)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(done) { error ->
                    PlaybackLog.log("lyric: ${error.javaClass.simpleName}: ${error.message}")
                    toast(when (error) {
                        is SecurityException -> "无法访问歌词，请检查文件夹授权"
                        is IllegalStateException -> error.message ?: "歌词已变化，请刷新后重试"
                        is java.io.IOException -> error.message?.takeIf { it.startsWith("写入") }
                            ?: "无法读写歌词，请检查授权和剩余空间"
                        else -> "歌词操作失败，请重试"
                    })
                }
            }
        }.start()
    }

    /** 可从歌词来源入口打开，即使当前歌曲还没有正式歌词。 */
    fun showLyricRecovery(song: Song) {
        val store = LyricStore(this, song.uri, savedTreeUris(), song)
        lyricTask({
            val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            store.files.history().map { file ->
                val type = when {
                    file == store.files.legacy -> "旧版同名歌词 · 请核对归属"
                    file.name.startsWith("draft-") -> "草稿"
                    file.name.startsWith("backup-") -> "备份"
                    else -> "副本"
                }
                file to "$type  ${format.format(java.util.Date(file.lastModified()))}"
            }
        }) { versions ->
            if (versions.isEmpty()) {
                toast("这首歌暂无草稿、备份或副本")
                return@lyricTask
            }
            AccentDialogBuilder(this)
                .setTitle("歌词恢复 · ${song.title}")
                .setItems(versions.map { it.second }.toTypedArray()) { _, index ->
                    val (file, label) = versions[index]
                    reviewLyric(song, store, file, label)
                }
                .setNegativeButton(R.string.close, null)
                .show()
        }
    }

    private fun reviewLyric(
        song: Song, store: LyricStore, file: java.io.File, label: String,
        generated: List<LrcLine>? = null, recognitionSpec: AsrModelSpecs.Spec? = null
    ) {
        val lib = fullLibrary
        val embedded = lastSong?.uri == song.uri && lastLyricName == LyricSourceRules.EMBEDDED_LABEL
        lyricTask({
            val bytes = file.readBytes()
            val preview = LyricOffset.decodeLrcText(bytes)
            check(preview.isNotBlank()) { "这份歌词为空，未改动原稿" }
            val ref = lib?.let { LibraryScanner.findLyric(song, it.lyrics) }
            if (generated != null) store.migrateIfNeeded(lib?.allSongs)
            Triple(bytes, preview, store.plan(ref))
        }) { (bytes, preview, plan) ->
            val source = plan.existing
            val conflict = plan.conflict
            fun save(copy: Boolean) {
                lyricTask({
                    when {
                        copy -> LyricStore.Saved(store.copy(bytes), false)
                        source != null -> {
                            store.replace(source, bytes)
                            LyricStore.Saved("${source.name}（原稿已备份）", source.uri != null)
                        }
                        else -> store.publish(bytes)
                    }
                }) { saved ->
                    toast("已保存到${saved.description}")
                    if (!copy) {
                        val key = song.uri.toString()
                        if (generated != null && recognitionSpec != null) {
                            AsrTranslationPolicy.saved(this, key, recognitionSpec, generated)
                        }
                        if (playbackService?.currentSongSafe()?.uri == song.uri) {
                            playbackService?.reloadCurrentLyric()
                        }
                        if (saved.external && source == null) rescanFolderForAsr(song.uri)
                        if (generated != null && recognitionSpec != null &&
                            AsrTranslationPolicy.allowAutomatic(recognitionSpec) && hasTranslationConfig() &&
                            TranslationVault.open(this, key, generated.toSubtitleLines()).view().isEmpty()) {
                            translateGeneratedLyrics(key, generated)
                        }
                    }
                }
            }
            if (generated != null && conflict == null && !embedded) {
                save(false)
                return@lyricTask
            }
            val hint = when {
                conflict == null && embedded -> "使用新稿会另存歌词，保留音频内嵌原文。"
                conflict == null -> "使用后将作为《${song.title}》的歌词。"
                source?.writable == true -> "已有「$conflict」。替换前会备份原稿，另存不影响播放。"
                else -> "「$conflict」只读、共用或无法确认来源。可另存新稿。"
            }
            val dialog = AccentDialogBuilder(this)
                .setTitle("$label · ${song.title}")
                .setMessage("$hint\n\n$preview")
                .setNegativeButton(if (conflict == null) "取消" else "保留原稿", null)
                .setNeutralButton("另存新稿") { _, _ -> save(true) }
            if (conflict == null || source?.writable == true) {
                dialog.setPositiveButton(if (conflict == null) "使用新稿" else "替换原稿") { _, _ ->
                    save(false)
                }
            }
            dialog.show()
        }
    }

    /**
     * 非阻塞实时识别（2.0）：不弹进度框，歌词页顶部显示状态行，
     * 已识别的行实时浮现在歌词列表里并跟随播放高亮（边听边出）；
     * 识别比实时快约 10 倍，整首歌词很快就能完整呈现。
     */
    private fun startAsrTranscribe(uri: Uri, scriptText: String?) {
        if (asrRunning) {
            toast(getString(R.string.asr_busy_running))
            return
        }
        // 3.0.1：把这条路径每一步都记下来 —— 粉丝的闪退就发生在 asr start 之前，
        // 那段以前没有任何日志，事后完全看不出崩在哪（native 崩连崩溃日志都不给）
        PlaybackLog.log("asr startAsrTranscribe uri=$uri script=${scriptText?.length ?: 0}chars")
        val recognitionSpec = SpeechRecManager.currentSpec(this)
        asrRunning = true
        generationCancelled = false
        asrLiveUri = null
        asrLiveLines = emptyList()
        // 重置逐窗翻译游标与失败计数（2.13）：本次识别从第 0 行重新开始
        resetAsrTranslateState()
        val uriKey = uri.toString()
        if (uriKey == lastSong?.uri?.toString()) {
            // 为当前播放的歌识别：激活「边听边出」实时歌词（含逐窗翻译预览）
            asrLiveUri = uriKey
        }
        asrStatusRowVisible(true)
        updateLyricsEmpty()
        updateAsrStatus(0, 0, 0)
        val trees = savedTreeUris()
        val song = lastSong?.takeIf { it.uri == uri }
            ?: (fullLibrary ?: library)?.allSongs?.firstOrNull { it.uri == uri }
            ?: Song(uri.lastPathSegment.orEmpty().substringAfterLast('/'), uri, "")
        val store = LyricStore(this, uri, trees, song)
        val asrWakeLock = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "ShiYin:AsrTranscribe"
            )
            .apply { setReferenceCounted(false) }
        try {
            asrWakeLock.acquire()
            SpeechRecManager.transcribe(
                this,
                uri,
                trees,
                scriptText,
                onProgress = { sec, total ->
                    runOnUiThread {
                        if (!asrRunning || generationCancelled || isDestroyed) return@runOnUiThread
                        txtAsrStatus.text = getString(
                            R.string.asr_status_running, sec, total, asrLiveLines.size
                        )
                    }
                },
                onWindowDone = { linesSoFar, stableCount, final ->
                    // 识别线程：逐窗实时翻译（已配置 API 时），更新预览。
                    // 2.13 关键改造（成本止损）：
                    // 旧实现用 `linesSoFar.filter { 行号 !in cache }` 求待翻译行——linesSoFar 是
                    // **累计全文**，于是任何一行只要没进 cache，就会在**后续每个窗口被重发一次**。
                    // 翻译失败的行（模型跳过 / 解析失败 / 网络错）因此被反反复复重发，
                    // 一小时音频模拟实测可放大到 60 倍费用（理想 0.16 元 → 全失败 8.7 元）。
                    // 现在改为「只翻译本窗新增行」+ 失败行重试上限，双保险。
                    //
                    // 另外：非当前播放歌的识别不做逐窗翻译——逐窗翻译只为「边听边出」预览，
                    // 非当前歌没有预览需求，等识别完成后一次翻完更省（走 translateGeneratedLyrics）。
                    //
                    // 3.0 补充：**本地离线引擎同样跳过逐窗翻译**。它逐行推理，真机上每句
                    // 可能要 0.5~2 秒（无 KV cache，每步重算），30 秒窗口积累的行要花十几秒，
                    // 而这里是在 **ASR 识别线程内同步调用** —— 会把识别本身一起拖慢。
                    // 改为识别完成后一次性翻译（完成回调里走 translateGeneratedLyrics），
                    // 译文最终一致，只是没有「边识别边出译文」的中间态。
                    if (AsrTranslationPolicy.allowAutomatic(recognitionSpec) &&
                        translationProvider() != TranslationProvider.LOCAL &&
                        hasTranslationConfig() && asrLiveUri != null
                    ) {
                        val cfg = translationConfig()
                        val engine = translationEngine()
                        try {
                            val livePage = TranslationVault.open(applicationContext, uriKey, linesSoFar.toSubtitleLines())
                            val cache = livePage.view()
                            // 增量：只取「行号 ≥ 上次已提交游标」的新增行
                            val newCount = stableCount - asrTranslatedLineCount
                            // 短窗下不要每几个字就请求一次。只发送已稳定的句子，收尾时补齐余下行。
                            if (newCount > 0 && (final || newCount >= 3)) {
                                val todo = (asrTranslatedLineCount until stableCount)
                                    .map { i -> i to linesSoFar[i].text }
                                    .filter { it.first !in cache && !shouldSkipLine(uriKey, it.first) }
                                // 游标无论如何都推进：已处理过的行不再进入下一窗的「新增」
                                asrTranslatedLineCount = stableCount
                                if (todo.isNotEmpty()) {
                                    val result = try {
                                        engine.translate(todo, cfg)
                                    } catch (e: Exception) {
                                        EngineTranslationResult(emptyMap(), "请求异常：${e.message}")
                                    }
                                    if (result.translations.isNotEmpty()) {
                                        livePage.merge(result.translations)
                                    }
                                    // 记账：成功清空失败计数；失败累计（超限后 shouldSkipLine 拦掉）
                                    recordTranslateAttempt(uriKey, todo, result)
                                    PlaybackLog.log(
                                        "asr live translate: ok=${result.translations.size}/${todo.size} " +
                                            "err=${result.error}"
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            PlaybackLog.log("asr live translate THREW: ${e.message}")
                        }
                    }
                    runOnUiThread {
                        if (!asrRunning || generationCancelled || isDestroyed) return@runOnUiThread
                        val live = uriKey == lastSong?.uri?.toString()
                        asrLiveLines = linesSoFar.map { l ->
                            SubtitleLine((l.startSec * 1000).toInt(), (l.endSec * 1000).toInt(), l.text)
                        }
                        if (live) {
                            // 边听边出：歌词列表实时替换为已识别行，跟随播放高亮
                            lyricLines = asrLiveLines
                            lyricAdapter.submit(asrLiveLines)
                            updateLyricsEmpty()
                            bindTranslationPage(lastSong, lyricLines)
                            applyTranslations(visibleTranslations)
                            val pos = playbackService?.currentPosition() ?: 0
                            val idx = asrLiveLines.indexOfLast { it.startMs <= pos }
                            currentLyricHighlight = idx
                            lyricAdapter.setCurrent(idx)
                            scrollToLyric(idx)
                            updateNowLyric(idx)
                        }
                        txtAsrStatus.text = getString(
                            R.string.asr_status_running,
                            (linesSoFar.lastOrNull()?.endSec ?: 0.0).toInt(),
                            (linesSoFar.lastOrNull()?.endSec ?: 0.0).toInt(),
                            linesSoFar.size
                        )
                    }
                },
                isCancelled = { generationCancelled || isDestroyed },
                spec = recognitionSpec
            ) { ok, msg, draftName, lines ->
                runCatching { if (asrWakeLock.isHeld) asrWakeLock.release() }
                runOnUiThread {
                    asrRunning = false
                    asrLiveUri = null
                    asrLiveLines = emptyList()
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    if (!translating) asrStatusRowVisible(false)
                    // 预览从未成为播放源。取消、保留原稿和另存副本都应回到原来的歌词。
                    if (playbackService?.currentSongSafe()?.uri == uri) {
                        playbackService?.reloadCurrentLyric()
                    }
                    updateLyricsEmpty()
                    if (!ok || generationCancelled || lines.isNullOrEmpty() || draftName == null) {
                        val reason = if (generationCancelled || msg == "已取消") "已取消识别"
                            else getString(R.string.asr_failed, msg ?: "未生成歌词")
                        if (draftName == null) toast(reason)
                        else AccentDialogBuilder(this)
                            .setTitle("已保留识别草稿")
                            .setMessage("$reason\n\n《${song.title}》已有歌词未改动。可点击歌词来源查看草稿。")
                            .setPositiveButton("查看草稿") { _, _ -> showLyricRecovery(song) }
                            .setNegativeButton(R.string.close, null)
                            .show()
                    } else {
                        lyricTask({ java.io.File(store.files.current.parentFile, draftName) }) { file ->
                            reviewLyric(song, store, file, "识别完成 · ${lines.size} 行", lines, recognitionSpec)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { if (asrWakeLock.isHeld) asrWakeLock.release() }
            asrRunning = false
            asrLiveUri = null
            asrStatusRowVisible(false)
            toast(getString(R.string.asr_failed, e.message))
        }
    }

    /**
     * 直接翻译 ASR 生成的歌词（不必播放该歌）：
     * 译文按歌曲 uri 写入翻译缓存；若该歌正在播放，立即刷新界面与桌面歌词。
     * 已翻译过的行跳过（省 API 费用），失败的行可在播放时点「翻译」重试。
     */
    private fun translateGeneratedLyrics(uriKey: String, lines: List<LrcLine>) {
        if (translating) {
            toast(getString(R.string.trans_busy))
            return
        }
        if (!hasTranslationConfig()) {
            toast(getString(R.string.trans_no_key))
            showTransSettingsDialog()
            return
        }
        val engine = translationEngine()
        translating = true
        val requestGeneration = armTranslationTimeout()
        // 取消钩子：用户主动点了「取消」（transCancelled），或本次请求已被新请求取代
        val cfg = translationConfig { transCancelled || translationGeneration != requestGeneration }
        toast(getString(R.string.asr_translating))
        // 识别结束时状态行已被 asrStatusRowVisible(false) 隐藏，这里重新显示以承载翻译进度。
        // 本地离线引擎逐行推理可能跑很久（真机每句 0.5~2 秒），没有进度反馈会被当成卡死。
        asrStatusRowVisible(true)
        txtAsrStatus.text = getString(R.string.asr_translating)
        val sheet = TranslationVault.open(this, uriKey, lines.toSubtitleLines())
        val cache = sheet.view()
        val toTranslate = lines.mapIndexed { i, l -> i to l.text }.filter { it.first !in cache }
        if (toTranslate.isEmpty()) {
            finishTranslationState()
            if (!asrRunning) asrStatusRowVisible(false)
            toast(getString(R.string.trans_ok))
            return
        }
        Thread {
            val result = try {
                engine.translate(toTranslate, cfg) { done, total ->
                    // 本地引擎逐行推进时提示进度；云端引擎通常只在结束时回调一次
                    if (total > 1) {
                        kickTranslationTimeout() // 还在出进度 = 没卡死，看门狗顺延
                        runOnUiThread {
                            if (translationGeneration == requestGeneration && translating) {
                                txtAsrStatus.text = getString(R.string.asr_trans_progress, done, total)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                EngineTranslationResult(emptyMap(), "请求异常：${e.message}")
            }
            runOnUiThread {
                if (translationGeneration != requestGeneration) return@runOnUiThread
                val cancelled = transCancelled
                finishTranslationState()
                // 翻译结束必须收起状态行：它同时是「生成歌词」按钮的置灰开关（见 asrStatusRowVisible）。
                // 此前这条路径没有收起 —— 粉丝看到的就是「全部行翻完后一直停在『正在翻译… 451/451』，
                // 点取消没反应、也点不了生成歌词」，退出重进才恢复。
                if (!asrRunning) asrStatusRowVisible(false)
                sheet.merge(result.translations)
                if (lastSong?.uri?.toString() == uriKey) {
                    translationPage?.let { refreshTranslations(it) }
                }
                val failed = toTranslate.size - result.translations.size
                PlaybackLog.log(
                    "asr translate done: ${result.translations.size}/${toTranslate.size} err=${result.error} cancelled=$cancelled"
                )
                when {
                    cancelled -> toast(
                        if (result.translations.isEmpty()) getString(R.string.trans_cancelled)
                        else getString(R.string.trans_cancelled_saved, result.translations.size)
                    )
                    result.translations.isEmpty() && result.error != null ->
                        toast(getString(R.string.asr_failed, "翻译失败：${result.error}"))
                    result.translations.isEmpty() -> toast(getString(R.string.trans_all_fail))
                    failed > 0 -> toast(getString(R.string.asr_translated_partial, failed))
                    else -> toast(getString(R.string.asr_translated_done))
                }
            }
        }.start()
    }

    /**
     * 只重扫识别歌曲所在的文件夹并局部合并进曲库（2.0）。
     * 比整库重扫快得多；树权限匹配不上时回退整库重扫。
     */
    private fun rescanFolderForAsr(audioUri: Uri) {
        val docId = try {
            DocumentsContract.getDocumentId(audioUri)
        } catch (e: Exception) {
            null
        }
        val tree = if (docId == null) null else savedTreeUris().firstOrNull { t ->
            val td = try {
                DocumentsContract.getTreeDocumentId(t)
            } catch (e: Exception) {
                null
            }
            td != null && (docId == td || docId.startsWith("$td/"))
        }
        if (docId == null || tree == null) {
            scanLibrary(silent = true)
            return
        }
        if (scanning || cacheLoading || showingPreview) {
            scanLibrary(silent = true)
            return
        }
        val id = scanSequence
        val roots = savedTreeUris()
        val generation = LibraryCache.generation
        fun current() = id == scanSequence && generation == LibraryCache.generation &&
            !isFinishing && !isDestroyed && roots == savedTreeUris()
        val treeDocId = DocumentsContract.getTreeDocumentId(tree)
        val parentDocId = if (docId.contains('/')) docId.substringBeforeLast('/') else treeDocId
        Thread {
            try {
                val prefix = "$parentDocId/"
                // 复用现有曲库里这个文件夹的歌单名（含多根前缀，保证归类一致）。
                // 2.14：读**完整库**——该文件夹的歌可能已被隐藏，可见库里找不到，
                // 会退化成不带根前缀的短名，导致歌词归类与其它歌不一致。
                val folderName = (fullLibrary ?: library)?.allSongs?.firstOrNull { s ->
                    try {
                        DocumentsContract.getDocumentId(s.uri).startsWith(prefix)
                    } catch (e: Exception) {
                        false
                    }
                }?.folder ?: parentDocId.substringAfterLast('/')
                val (newSongs, newLyrics) = LibraryScanner(this, contentResolver)
                    .scanFolder(tree, parentDocId, folderName)
                runOnUiThread {
                    if (current()) mergeScannedFolder(parentDocId, folderName, newSongs, newLyrics)
                }
            } catch (e: Exception) {
                PlaybackLog.log("asr folder rescan THREW: ${e.message}")
                runOnUiThread { if (current()) scanLibrary(silent = true) }
            }
        }.start()
    }

    /** 把单文件夹扫描结果合并进曲库并全面刷新界面与播放服务。 */
    private fun mergeScannedFolder(
        parentDocId: String,
        folderName: String,
        newSongs: List<Song>,
        newLyrics: Map<String, LyricRef>
    ) {
        // 2.14 关键：以**完整库**为基础合并，不能以 library（过滤后）为基础。
        // 否则「隐藏的歌」会被当成"这个文件夹里没有的歌"而从结果里消失，
        // 接着被写进缓存 → 用户点「恢复」也找不回来了（数据真丢）。
        val lib = fullLibrary ?: library
        if (lib == null || fullLibraryRoots != savedTreeUris()) {
            scanLibrary(silent = true)
            return
        }
        val prefix = "$parentDocId/"
        fun inFolder(s: Song): Boolean = try {
            DocumentsContract.getDocumentId(s.uri).startsWith(prefix)
        } catch (e: Exception) {
            false
        }
        val kept = lib.allSongs.filterNot { inFolder(it) }
        val all = NameOrder.sortedByNames(kept + newSongs) { it.title }
        // 歌词 key 按「完整文件夹路径」精确清除（不能前缀匹配，防误删子文件夹歌词）
        val lyrics = lib.lyrics
            .filterKeys { k -> k.substringBeforeLast('/') != folderName }
            .toMutableMap()
        newLyrics.forEach { (k, v) -> lyrics[k] = v }
        val playlists = all.groupBy { it.folder }
            .map { Playlist(it.key, NameOrder.sortedByNames(it.value) { s -> s.title }) }
            .let { NameOrder.sortedByNames(it) { p -> p.name } }
        // 3.0.6：文件夹封面表原样保留（这里只换这个文件夹的歌，封面不该跟着丢）
        val newFull = MusicLibrary(playlists, all, lyrics, lib.folderCovers)
        // 缓存写完整库；显示用过滤后的库
        LibraryCache.save(applicationContext, newFull)
        fullLibrary = newFull
        val shown = applyHidden(newFull)
        library = shown
        onLibraryReady()
        refreshOpenViews()
        // 新 lrc 已在歌词映射里：当前歌无需切歌立即显示
        playbackService?.refreshLyricMap(shown.lyrics)
        val spd = playbackService?.currentSpeed() ?: 1f
        btnSpeed.text = if (spd == 1f) "1x" else "${spd}x"
    }

    /**
     * 「已隐藏的内容」（2.14）：查看删除过什么，并可逐个 / 全部恢复。
     *
     * 存在的意义：删除按弱志要求不碰真实文件，所以必须给用户一条"反悔"的路——
     * 否则误删就只能去清应用数据了。恢复只是把条目从名单里去掉并重新过滤，
     * 不需要重新扫描（数据一直在 [fullLibrary] 里）。
     */
    private fun showHiddenDialog() {
        val uris = HiddenStore.hiddenSongs(this).toList()
        val folders = HiddenStore.hiddenFolders(this).toList()
        if (uris.isEmpty() && folders.isEmpty()) {
            AccentDialogBuilder(this)
                .setTitle(R.string.hidden_title)
                .setMessage(R.string.hidden_empty)
                .setPositiveButton(R.string.close, null)
                .show()
            return
        }
        // 用「分组标题 + 条目」的形式列出：标题行不可点，条目行点了就恢复
        val byUri = fullLibrary?.allSongs?.associateBy { it.uri.toString() } ?: emptyMap()
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (folders.isNotEmpty()) {
            labels.add(getString(R.string.hidden_group_folders, folders.size))
            actions.add {}
            folders.forEach { f ->
                labels.add("　$f")
                actions.add {
                    HiddenStore.restoreFolder(this, f)
                    toast(getString(R.string.hidden_restored))
                    reapplyHiddenAndRefresh()
                    showHiddenDialog()
                }
            }
        }
        if (uris.isNotEmpty()) {
            labels.add(getString(R.string.hidden_group_songs, uris.size))
            actions.add {}
            uris.forEach { u ->
                // 曲库里找不到（文件被移走/改名）时标注一下，用户才知道为什么"恢复了但没出现"
                val title = byUri[u]?.title ?: getString(R.string.hidden_song_missing)
                labels.add("　$title")
                actions.add {
                    HiddenStore.restoreSong(this, u)
                    toast(getString(R.string.hidden_restored))
                    reapplyHiddenAndRefresh()
                    showHiddenDialog()
                }
            }
        }
        val builder = AccentDialogBuilder(this)
            .setTitle(R.string.hidden_title)
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton(R.string.close, null)
        if (uris.isNotEmpty() || folders.isNotEmpty()) {
            builder.setPositiveButton(R.string.hidden_restore_all) { _, _ ->
                AccentDialogBuilder(this)
                    .setTitle(R.string.hidden_restore_all)
                    .setMessage(R.string.hidden_restore_all_confirm)
                    .setPositiveButton(R.string.ok) { _, _ ->
                        HiddenStore.restoreAll(this)
                        toast(getString(R.string.hidden_restored_all))
                        reapplyHiddenAndRefresh()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
        builder.show()
    }

    private fun showPlaybackLogDialog() {
        val text = PlaybackLog.dump(this)
        val scroll = android.widget.ScrollView(this)
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 11f
        tv.typeface = Typeface.MONOSPACE
        val d = resources.displayMetrics.density
        tv.setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
        scroll.addView(tv)
        AccentDialogBuilder(this)
            .setTitle("运行日志")
            .setView(scroll)
            .setPositiveButton("复制") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("shiyin_log", text))
                toast(getString(R.string.playback_log_copied))
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    // ---------- 快进退 / 倍速（1.25）----------

    private fun seekStepSeconds(): Int = prefs.getInt(KEY_SEEK_STEP, 10)

    /** 视频左侧回退区域百分比，旧版本默认 50%。 */
    private fun videoTapZonePercent(): Int = prefs.getInt(
        KEY_VIDEO_TAP_ZONE,
        VIDEO_TAP_ZONE_DEFAULT
    ).coerceIn(33, 66)

    /** 相对当前进度快进/快退 N 秒（播放页按钮）。 */
    private fun seekRelative(deltaMs: Int) {
        val svc = playbackService ?: return
        val pos = svc.currentPosition()
        val dur = svc.currentDuration()
        svc.seekTo((pos + deltaMs).coerceIn(0, if (dur > 0) dur else Int.MAX_VALUE))
    }

    /** 倍速循环：1x → 1.5x → 2x → 3x → 4x → 1x。 */
    private fun cycleSpeed() {
        val cur = playbackService?.currentSpeed() ?: 1f
        val next = SPEED_LIST.firstOrNull { it > cur + 0.01f } ?: SPEED_LIST[0]
        playbackService?.setSpeed(next)
        btnSpeed.text = if (next == 1f) "1x" else "${next}x"
    }

    /** 刷新快进退按钮文本（跟随设置里的秒数）。 */
    private fun updateSeekButtons() {
        val s = seekStepSeconds()
        btnSeekBack.text = "-${s}s"
        btnSeekForward.text = "+${s}s"
        btnSpeed.text = "1x"
    }

    // ---------- 树形目录：逐级进入（1.27）----------

    /**
     * 树形模式：每层记住「上次停在哪」，返回时回到原处（3.0.1）。
     *
     * key = 该层的 treeStack 深度（根层 = 0），value = 首个可见项位置 + 它的顶部偏移。
     * 粉丝反馈：每次返回上级文件夹都会被拉回置顶，得重新往下滑找刚才那个文件夹。
     * RecyclerView 在 submit（notifyDataSetChanged）后必然回到顶部，所以位置必须在
     * **离开这一层之前**记下来，回来时再滚回去。
     */
    private val treeScrollMemo = mutableMapOf<Int, Pair<Int, Int>>()

    private fun isTreeMode(): Boolean = prefs.getString(KEY_LIB_LAYOUT, "grid") == "tree"

    /** 记住当前树形列表的滚动位置（首个可见项 + 相对列表顶部的偏移）。 */
    private fun rememberTreeScroll(depth: Int) {
        val lm = recyclerPlaylists.layoutManager as? LinearLayoutManager ?: return
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return
        val v = lm.findViewByPosition(pos) ?: return
        treeScrollMemo[depth] = pos to (v.top - recyclerPlaylists.paddingTop)
    }

    /** 点击目录：进入下一级。 */
    private fun openTreeFolder(node: TreeNode) {
        // 离开本层前先把位置记下来，返回时才回得去
        rememberTreeScroll(treeStack.size)
        treeStack.add(node)
        refreshTree()
    }

    /**
     * 面包屑/返回键：回到上一级。
     *
     * 注意：这里**不能**写 treeStack.removeLast()。本项目 compileSdk 36，而 Java 21 给
     * java.util.List 加了默认方法 removeLast()（SequencedCollection），Kotlin 解析时
     * 「成员优先于扩展」，会编译成 invokeinterface java.util.List.removeLast —— 在
     * Android 14 及以下（没有该方法）直接 NoSuchMethodError 闪退，Android 15+ 正常，
     * 与「部分机型点面包屑返回上一级闪退」的反馈吻合。改用 removeAt，全版本安全。
     */
    private fun backTree() {
        if (treeStack.isNotEmpty()) treeStack.removeAt(treeStack.size - 1)
        refreshTree()
    }

    private fun refreshFolderIndex() {
        if (isTreeMode()) {
            val nodes = treeAdapter.currentItems()
            refreshAlphaIndex(nodes.map { it.name }, skipFirst = nodes.firstOrNull()?.path == currentTreeParentPath(),
                forceRecycler = recyclerPlaylists)
        } else {
            refreshAlphaIndex(playlistList().map { it.name }, skipFirst = true)
        }
    }

    /** 渲染当前层节点 + 面包屑路径。 */
    private fun refreshTree() {
        // 进入某文件夹时，如果它自己也有歌（即同时有音声和子文件夹），
        // 把「本文件夹的歌曲」作为第一行再列子文件夹 —— 以前单击进来只列子文件夹、
        // 这层的音声看不到，只能长按目录才能打开（用户反馈：点进去只见子文件夹）。
        // 3.0.6：只有「默认顺序」才应用用户拖过的顺序 —— 其它排序（名称/最近/随机）
        // 是算出来的，混进拖拽记录就变成两套规则打架
        val byUserOrder = treeSortMode() == LibraryTree.SORT_DEFAULT
        val nodes: List<TreeNode> = if (treeStack.isEmpty()) {
            val folders = if (byUserOrder) TreeOrderStore.apply(this, "", treeRoots) else treeRoots
            val songs = library?.allSongs
            if (songs.isNullOrEmpty()) folders else {
                val name = getString(R.string.all_songs)
                listOf(TreeNode(name, "", 0, Playlist(name, songs))) + folders
            }
        } else {
            val cur = treeStack.last()
            val own = cur.playlist?.let { pl ->
                TreeNode(
                    name = getString(R.string.folder_own_songs),
                    path = cur.path,
                    depth = cur.depth + 1,
                    playlist = pl
                )
            }
            // 「本文件夹的歌曲」是虚拟行，恒在最前
            val kids = if (byUserOrder) {
                TreeOrderStore.apply(this, cur.path, cur.children)
            } else {
                cur.children
            }
            if (own != null) listOf(own) + kids else kids
        }
        // 3.0.6：树形模式下的把手显隐与可拖项
        treeAdapter.setDragHandleVisible(treeDragEnabled())
        // 两种固定行的 path 都等于所在层的路径，根层用空串，其余用当前目录路径。
        val parent = currentTreeParentPath()
        treeAdapter.canDragItem = { pos ->
            treeAdapter.currentItems().getOrNull(pos)?.let { it.path != parent } == true
        }
        treeAdapter.submit(nodes)
        refreshFolderIndex()
        // 3.0.1：回到这一层时还原滚动位置（submit 后 RecyclerView 必然回到顶部）。
        // 没有记录 = 第一次进入这一层 → 从头看。
        val memo = treeScrollMemo[treeStack.size]
        recyclerPlaylists.post {
            val lm = recyclerPlaylists.layoutManager as? LinearLayoutManager ?: return@post
            if (memo != null) {
                lm.scrollToPositionWithOffset(memo.first, memo.second)
            } else {
                lm.scrollToPosition(0)
            }
        }
        txtTreePath.text = if (treeStack.isEmpty()) {
            getString(R.string.root_dir)
        } else {
            "‹ " + treeStack.joinToString(" > ") { it.name }
        }
        txtTreePath.visibility = if (isTreeMode()) View.VISIBLE else View.GONE
    }

    /** 树形拖拽是否已挂载（ItemTouchHelper 反复 attach 会叠加监听，只能挂一次）。 */
    private var treeDragAttached = false

    /**
     * 树形视图当前的排序方式（3.0.6）。
     *
     * 复用音乐库页那个排序下拉的同一个 prefs 键 —— 用户在网格里选了「随机」，
     * 切到树形也该是随机；两个视图各记一套会让下拉看起来"没生效"。
     *
     * 默认取 [LibraryTree.SORT_DEFAULT]（与网格完全一致）：
     * 不能默认成「按名称」，否则没设置过的用户 [treeDragEnabled] 恒为 false，
     * 树形把手会全部消失 —— 而「默认顺序」下没拖过的层本来就按名称兜底。
     */
    private fun treeSortMode(): String =
        prefs.getString(KEY_PLAYLIST_SORT, LibraryTree.SORT_DEFAULT) ?: LibraryTree.SORT_DEFAULT

    /**
     * 树形目录能否拖动（3.0.6）。
     *
     * 与网格共用同一个用户开关（[KEY_PLAYLIST_DRAG]）——「歌单能不能拖」对用户是一个整体印象。
     * 另外**只在「默认顺序」下开放**（3.0.6 起树形也能排序了，理由与网格完全一致：
     * 按名称/最近/随机是算出来的顺序，拖完下次刷新就被重排覆盖，用户会以为"拖了没用"）。
     */
    private fun treeDragEnabled(): Boolean =
        prefs.getBoolean(KEY_PLAYLIST_DRAG, true) &&
            treeSortMode() == LibraryTree.SORT_DEFAULT

    /** 当前树层的父路径（根层为空串）——保存顺序时的分组键。 */
    private fun currentTreeParentPath(): String = treeStack.lastOrNull()?.path ?: ""

    /**
     * 树形目录的拖动排序（3.0.6）。
     *
     * **只允许同层拖动**：跨层（拖进别的文件夹）在树里语义上等于「移动文件」，
     * 本功能只改显示顺序、不碰文件，所以 movementFlags 只给 UP/DOWN。
     * 当前渲染的本来就是同一层，天然满足。
     */
    private val treeTouchHelper by lazy {
        ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun isLongPressDragEnabled() = false
            override fun isItemViewSwipeEnabled() = false
            override fun getMovementFlags(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Int = makeMovementFlags(
                if (treeDragEnabled() && treeAdapter.canDragItem?.invoke(viewHolder.bindingAdapterPosition) == true)
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN else 0,
                0
            )

            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from < 0 || to < 0) return false
                // 「本文件夹的歌曲」虚拟行既不能被拖走，也不能被别人挤掉位次
                if (treeAdapter.canDragItem?.invoke(from) == false) return false
                if (treeAdapter.canDragItem?.invoke(to) == false) return false
                treeAdapter.move(from, to)
                return true
            }

            override fun onSwiped(
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) {
            }

            override fun clearView(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                saveTreeOrder()
            }
        })
    }

    /**
     * 保存当前树层的新顺序（3.0.6）。
     *
     * 要把「本文件夹的歌曲」那行虚拟节点剔掉再存 —— 它的 path 等于父目录 path，
     * 混进顺序表会让下次 [TreeOrderStore.apply] 把它当成一个真实子节点去匹配。
     */
    private fun saveTreeOrder() {
        val parentPath = currentTreeParentPath()
        val paths = treeAdapter.currentItems()
            .filter { it.path != parentPath }
            .map { it.path }
        TreeOrderStore.saveLevel(this, parentPath, paths)
    }

    internal fun moveLibraryGridItem(from: Int, to: Int): Boolean {
        if (recyclerPlaylists.adapter !== gridAdapter || !playlistDragEnabled()) return false
        val positions = gridAdapter.currentItems().indices
        if (from !in positions || to !in positions || from == to) return false
        if (gridAdapter.canDragItem?.invoke(from) == false ||
            gridAdapter.canDragItem?.invoke(to) == false) return false
        gridAdapter.move(from, to)
        // 换列后旧的左右间距仍可能缓存在卡片上，连同被挤动的卡片一起重算。
        recyclerPlaylists.invalidateItemDecorations()
        return true
    }

    /**
     * 音乐库页歌单网格的拖拽排序（3.0）。
     *
     * 与歌曲列表 [playlistTouchHelper] 同一套约定：`isLongPressDragEnabled = false`
     * （长按归「设置封面」菜单），靠卡片左上角的≡把手触发 `startDrag`；
     * `onMove` 交给 adapter 换位；`clearView`（松手）时才保存新顺序。
     *
     * 网格要**四个方向**都可移动，只给 UP/DOWN 在 2 列布局里跨不了行。
     */
    private val playlistGridTouchHelper by lazy {
        ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun isLongPressDragEnabled() = false
            override fun isItemViewSwipeEnabled() = false
            override fun getMovementFlags(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Int = makeMovementFlags(
                if (playlistDragEnabled()) {
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                        ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                } else {
                    0
                },
                0
            )

            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                return moveLibraryGridItem(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
            }

            override fun onSwiped(
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) {
            }

            override fun clearView(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                // 等拖动动画和预布局结束后，按最终列号再校正一次。
                recyclerView.post {
                    if (recyclerView.adapter === gridAdapter) recyclerView.invalidateItemDecorations()
                }
                savePlaylistOrder(gridAdapter.currentItems())
            }
        })
    }

    /**
     * 歌单页（底部「歌单」tab）的拖动排序（3.0.6）。
     *
     * 与音乐库页的 [playlistGridTouchHelper] 是**两个独立实例**：
     * 它们绑在不同的 RecyclerView 上，共用一个实例会导致 attachToRecyclerView 互相踢掉。
     * 手势约定保持一致：`isLongPressDragEnabled = false`（长按留给菜单），从把手起手。
     */
    private val pageGridTouchHelper by lazy {
        ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun isLongPressDragEnabled() = false
            override fun isItemViewSwipeEnabled() = false
            override fun getMovementFlags(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Int = makeMovementFlags(
                if (customPlaylistDragEnabled()) {
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                        ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                } else {
                    0
                },
                0
            )

            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from < 0 || to < 0) return false
                // 固定项「收藏」既不能被拖走，也不能被别人挤掉位次
                if (playlistsPageAdapter.canDragItem?.invoke(from) == false) return false
                if (playlistsPageAdapter.canDragItem?.invoke(to) == false) return false
                val moved = playlistsPageAdapter.move(from, to)
                // 页面自己那份列表必须同步，否则下拉菜单/点击取到的是旧顺序
                playlistsPageItems = moved
                return true
            }

            override fun onSwiped(
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) {
            }

            override fun clearView(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                saveCustomPlaylistOrder(playlistsPageAdapter.currentItems())
            }
        })
    }

    // ---------- 歌单网格：每行个数（3.0.2.1）----------

    /** 歌单每行个数（2/3/4，默认 2）。粉丝反馈「一列只有两个、卡片太大，多的时候翻找麻烦」。 */
    private fun playlistColumns(): Int =
        prefs.getInt("playlist_columns", 2).coerceIn(2, 4)

    private var libGridDeco: GridSpacingDecoration? = null
    private var pageGridDeco: GridSpacingDecoration? = null

    /**
     * 按当前设置重建两处歌单网格：列数、列间距、卡片封面高度。
     *
     * 为什么必须在这里统一管：`GridSpacingDecoration` 的 spanCount 是构造参数（val），
     * 列数一变就得**换一个新的 decoration**（RecyclerView 没有「取出某个 decoration」的 API，
     * 所以自己存引用）；封面高度也要跟着列宽缩，否则卡片会被拉成竖长条。
     */
    private fun applyPlaylistGridDensity() {
        // 3.0.8：本函数现在也会被 applyAlphaPadding 调用，而后者可能在
        // onCreate 早期（gridAdapter 还没建）触发 —— 直接读 lateinit 会崩。
        if (!::gridAdapter.isInitialized) return
        val cols = playlistColumns()
        // 列多时卡片窄，间距适当收紧（2 列仍用原来的 24dp）
        val spacingPx = dp(
            (if (cols <= 2) GridSpacingDecoration.DEFAULT_SPACING_DP else 14).toFloat()
        )
        // 音乐库页（树形模式下是 LinearLayoutManager → 跳过；切回网格时 applyLibLayout 会重建）
        (recyclerPlaylists.layoutManager as? GridLayoutManager)?.spanCount = cols
        libGridDeco?.let { recyclerPlaylists.removeItemDecoration(it) }
        libGridDeco = GridSpacingDecoration(cols, spacingPx).also {
            recyclerPlaylists.addItemDecoration(it)
        }
        // 歌单页
        (recyclerPlaylistsPage.layoutManager as? GridLayoutManager)?.spanCount = cols
        pageGridDeco?.let { recyclerPlaylistsPage.removeItemDecoration(it) }
        pageGridDeco = GridSpacingDecoration(cols, spacingPx).also {
            recyclerPlaylistsPage.addItemDecoration(it)
        }
        // 封面高度 = 单列卡片宽度（页面左右各 20dp padding）→ 保持方形
        //
        // 3.0.8：字母条改成浮层后不再占用列表宽度（paddingEnd 恒为 0）。
        // 仍要减掉 paddingEnd，是为了兼容 3.0.8 之前装过的用户 —— 他们的列表上
        // 可能还残留着旧版加的 22dp paddingEnd，不减掉卡片会被拉成竖长条。
        // 残留由 [applyAlphaPadding] 在下次刷新时清掉。
        val navW = recyclerPlaylists.paddingEnd
        val usableLib = resources.displayMetrics.widthPixels - dp(40f) - navW -
            spacingPx * (cols - 1)
        gridAdapter.setCoverHeightPx((usableLib / cols).coerceAtLeast(dp(56f)))
        // 歌单页没有索引条，不扣
        val usablePage = resources.displayMetrics.widthPixels - dp(40f) -
            spacingPx * (cols - 1)
        if (::playlistsPageAdapter.isInitialized) {
            playlistsPageAdapter.setCoverHeightPx((usablePage / cols).coerceAtLeast(dp(56f)))
        }
    }

    /** 音乐库歌单展示布局：网格大图标（默认）/ 树形目录，切换时重挂 adapter 并刷新数据。 */
    private fun applyLibLayout() {
        val mode = prefs.getString(KEY_LIB_LAYOUT, "grid")
        val list = playlistList()
        if (mode == "tree") {
            // 直接设置，不做 is 判断——GridLayoutManager 继承 LinearLayoutManager，is 判断有陷阱
            recyclerPlaylists.layoutManager = LinearLayoutManager(this)
            if (recyclerPlaylists.adapter !== treeAdapter) {
                recyclerPlaylists.adapter = treeAdapter
            }
            // 3.0.6：树形视图跟随音乐库页的排序下拉（此前写死按名称，选什么都像是没生效）
            // 和网格共用同一份歌单，首项是虚拟全库，不能把它作为真实路径建树。
            treeRoots = LibraryTree.build(
                list.drop(1),
                sortMode = treeSortMode(),
                recent = RecentPlaylist.load(this),
                seed = randomSeed
            )
            treeStack.clear()
            treeScrollMemo.clear() // 3.0.1：层级已重置，位置记忆跟着清（免得下次进树回到旧位置）
            // 3.0.6：树形也支持拖拽（粉丝诉求）。与网格版同一套手势约定。
            treeAdapter.onStartDrag = { holder -> treeTouchHelper.startDrag(holder) }
            // ⚠️ 树形与网格共用同一个 recyclerPlaylists，两个 ItemTouchHelper 不能同时挂：
            // 先摘掉网格那个，否则切回网格时会同时响应两个 helper（拖一次跳两格）。
            if (gridDragAttached) {
                playlistGridTouchHelper.attachToRecyclerView(null)
                gridDragAttached = false
            }
            if (!treeDragAttached) {
                treeTouchHelper.attachToRecyclerView(recyclerPlaylists)
                treeDragAttached = true
            }
            refreshTree()
        } else {
            recyclerPlaylists.layoutManager = GridLayoutManager(this, playlistColumns())
            if (recyclerPlaylists.adapter !== gridAdapter) {
                recyclerPlaylists.adapter = gridAdapter
            }
            // 3.0：网格模式挂上拖拽。⚠️ 3.0.6 起树形也会挂（共用同一个 RecyclerView），
            // 所以这里必须先摘掉树形那个，否则两个 helper 同时响应，拖一格跳两格。
            if (treeDragAttached) {
                treeTouchHelper.attachToRecyclerView(null)
                treeDragAttached = false
            }
            if (!gridDragAttached) {
                playlistGridTouchHelper.attachToRecyclerView(recyclerPlaylists)
                gridDragAttached = true
            }
            // 只有「默认顺序」下才给把手：其它排序是算出来的，拖了会被立刻重排覆盖
            gridAdapter.setDragHandleVisible(playlistDragEnabled())
            // 首项「全部歌曲」是虚拟固定项，不参与排序
            gridAdapter.canDragItem = { pos -> pos != 0 }
            gridAdapter.submit(list)
            refreshAlphaIndex(list.map { it.name }, skipFirst = true)
            // 3.0.2.1：列数 / 间距 / 封面高度按设置重建（切回网格、或设置里改了每行个数都走这里）
            applyPlaylistGridDensity()
        }
        txtTreePath.visibility = if (mode == "tree") View.VISIBLE else View.GONE
        updateLibraryEmptyGuide()
    }

    /**
     * 空库时显示首次使用引导（3.0.5）。
     *
     * 弱志反馈：新用户第一次进来「发现没有任何可播放选项，一时不知道该怎么办」——
     * 原来列表区就是一片空白，连一句「为什么空」都没有。
     *
     * 判断用 `library == null || allSongs.isEmpty()`：两种空法都算空库
     * （首次安装 = null；授权了但里面没音频 = 空列表）。
     */
    private fun updateLibraryEmptyGuide() {
        val guide = findViewById<View>(R.id.libraryEmptyGuide) ?: return
        // 缓存还在后台读时不要显示「没有歌曲」引导 —— 那只是还没读完（3.1）。
        // 1000 首的 JSON 解析要几百毫秒，这期间误报空库就是「明明有歌说没歌」。
        val empty = !cacheLoading && library?.allSongs.isNullOrEmpty()
        guide.visibility = if (empty) View.VISIBLE else View.GONE
    }

    /** 网格拖拽是否已挂载（3.0）。ItemTouchHelper 反复 attach 会叠加监听，只能挂一次。 */
    private var gridDragAttached = false

    /** 封面/主题变更后刷新两种布局的列表（当前可见的立即生效）。 */
    private fun refreshLibGrid() {
        gridAdapter.notifyDataSetChanged()
        treeAdapter.notifyDataSetChanged()
        searchAdapter.notifyDataSetChanged()
    }

    /**
     * 应用底部「悬浮 / 玻璃」样式（3.1）。
     *
     * 布局结构已在 activity_main.xml 里改成 FrameLayout：播放条与导航都
     * `layout_gravity="bottom"`，叠在内容上方。这个函数负责三件事：
     *
     * 1. **位置**：贴底模式下导航紧贴底边、播放条压在它上面；
     *    悬浮模式下两者各留 12dp 外边距、各自圆角。
     * 2. **圆角与投影**：悬浮时导航换成 [R.drawable.bg_nav_float]，
     *    播放条本来就有 18dp 圆角，只补 elevation。
     * 3. **内容避让**：给 [pageContainer] 加底部 padding，否则列表最后几项
     *    会被浮层永久盖住（这是「悬浮」最容易漏的一步）。
     *
     * ⚠️ padding 必须按**实际可见**的两块高度算：歌曲没播放时播放条是 GONE，
     * 此时只需让开导航条；若固定按两块算，列表底部会多出一大块空白。
     */
    private fun applyBottomDock() {
        if (!::bottomNav.isInitialized || !::miniPlayer.isInitialized) return
        val container = findViewById<View>(R.id.pageContainer) ?: return
        val float = floatDockEnabled()

        val navLp = bottomNav.layoutParams as? android.widget.FrameLayout.LayoutParams
            ?: return
        val miniLp = miniPlayer.layoutParams as? android.widget.FrameLayout.LayoutParams
            ?: return

        val side = if (float) dp(12f) else 0
        val bottomMargin = if (float) dp(12f) else 0

        // ---- 导航条 ----
        navLp.setMargins(side, 0, side, bottomMargin)
        bottomNav.layoutParams = navLp
        // 3.1：阴影从 8dp 提到 14dp。8dp 在 #FAFAFC 这种浅底上几乎看不出
        // 浮层与背景的分界（弱志：「悬浮很不明显」）。配合 bg_nav_float 的 1dp 描边，
        // 阴影负责「浮起」、描边负责「轮廓」，两个信号都有才读得出是独立一块。
        applyDockShadow(bottomNav, if (float) 14f else 0f)
        // 悬浮时四角要圆：给整块加 outline 裁切，否则子项的点击波纹会溢出圆角
        bottomNav.clipToOutline = float

        // ---- 迷你播放条 ----
        // ⚠️ 两块都是 layout_gravity=bottom，会重叠 —— 播放条必须按导航实际高度抬起来。
        // 导航是 wrap_content，高度要等测量完才知道，所以放在 post 里设。
        miniLp.setMargins(side, 0, side, dp(6f))
        miniPlayer.layoutParams = miniLp
        applyDockShadow(miniPlayer, if (float) 11f else 0f)
        // 3.1 修：播放条也必须裁圆角。
        //
        // 之前只给 bottomNav 设了 clipToOutline，漏了这一块 —— 于是它内部那条
        // **横贯全宽的 SeekBar 轨道**（贴在最顶部）把上方的 18dp 圆角整个盖住，
        // 实机上看着就是一条方角白条（弱志反馈「mini 进度条也是方的」）。
        // 裁切依赖 background 提供的 outline：bg_mini 是 GradientDrawable 自带，
        // DockGlassDrawable 也实现了 getOutline，两种情况都能裁。
        miniPlayer.clipToOutline = float
        // 轨道本身也内缩一点：即便裁切正确，轨道端点顶到圆角切线上仍会显得「切得硬」。
        // 12dp 让轨道两端退到圆角弧之内，看起来是「浮层里的一条轨道」而不是「被削掉的一截」。
        findViewById<android.widget.SeekBar>(R.id.miniSeekBar)?.let { sb ->
            val inset = if (float) dp(12f) else dp(6f)
            sb.setPadding(inset, sb.paddingTop, inset, sb.paddingBottom)
        }

        // ---- 内容避让 ----
        container.post {
            // 播放条抬到导航条之上（贴底时导航是直角贴边，悬浮时还要加底部留白）
            val navTotal = navLp.bottomMargin + bottomNav.height
            val mp = miniPlayer.layoutParams as? android.widget.FrameLayout.LayoutParams
            if (mp != null) {
                mp.setMargins(side, 0, side, navTotal + dp(6f))
                miniPlayer.layoutParams = mp
            }
            updateDockPadding()
        }
        // 背景（实心 / 玻璃）紧跟位置一起刷新，两者必须始终一致
        applyGlassToDock()
    }

    /**
     * 给底部浮层设置阴影（3.1）。
     *
     * 单独抽出来是因为两块浮层要一起改，而贴底/悬浮两种模式的阴影值不同。
     *
     * ⚠️ elevation 的阴影强度由系统固定（约 19% 黑），dp 值只决定**扩散半径**。
     * 原来导航用 8dp、播放条用 6dp —— 在 #FAFAFC 这种接近纯白的底色上，
     * 这么大的柔和阴影基本看不出边界，这就是「悬浮很不明显」的直接原因。
     * 3.1 提到 14dp / 11dp，并配合背景里的 1dp 描边一起表达「浮起」。
     */
    private fun applyDockShadow(v: View, elevationDp: Float) {
        v.elevation = dp(elevationDp).toFloat()
    }

    /**
     * 玻璃刷新：**逐帧**驱动，而不是定时器。
     *
     * 上一版用 `Handler.postDelayed(250)` —— 每秒只更新 4 次。界面是 120Hz，
     * 滑动时玻璃里的内容明显滞后，跟旁边的列表一比特别别扭（弱志反馈
     * 「刷新率非常低」）。这是设计错误：玻璃的本质是「下层内容的实时镜像」，
     * 它必须和页面同帧，否则越流畅的界面越显得它卡。
     *
     * 现在用 Choreographer 挂 VSYNC：每帧回调里先让 Drawable 更新快照，
     * 再 invalidate 重绘。成本由 Drawable 内部按帧预算自适应跳帧兜底
     * （`updateForFrame`），慢机器上自动隔帧更新，不会把主线程拖死。
     */
    private var glassRefreshing = false
    private val glassRefreshRunnable = object : Runnable {
        override fun run() {
            if (!glassRefreshing) return
            val navBg = if (::bottomNav.isInitialized) bottomNav.background else null
            val miniBg = if (::miniPlayer.isInitialized) miniPlayer.background else null
            var needDraw = false
            if (navBg is DockGlassDrawable && bottomNav.isShown) {
                // ⚠️ 只有快照真的更新了才重绘。否则每帧无条件 invalidate 两个浮层，
                // 等于用「一直重绘」假装流畅，实际把开销转嫁给整个界面。
                if (navBg.updateForFrame()) needDraw = true
            }
            if (miniBg is DockGlassDrawable && miniPlayer.visibility == View.VISIBLE) {
                if (miniBg.updateForFrame()) needDraw = true
            }
            if (needDraw) {
                if (::bottomNav.isInitialized && bottomNav.isShown) bottomNav.invalidate()
                if (::miniPlayer.isInitialized && miniPlayer.visibility == View.VISIBLE) {
                    miniPlayer.invalidate()
                }
            }
            // 挂下一帧；停止时由 stopGlassRefresh 把标志置 false
            if (glassRefreshing) {
                android.view.Choreographer.getInstance().postFrameCallback { frameCallback(it) }
            }
        }
    }

    private fun frameCallback(frameTimeNanos: Long) {
        if (glassRefreshing) glassRefreshRunnable.run()
    }

    private fun startGlassRefresh() {
        if (glassRefreshing) return
        glassRefreshing = true
        android.view.Choreographer.getInstance().postFrameCallback { frameCallback(it) }
    }

    /**
     * 强制重抓一次玻璃快照（3.1.5）。
     *
     * 为什么需要：切后台再回前台时，浮层里那张快照还是离开前的旧图 ——
     * 期间界面可能已经换了页、换了歌、换了封面。而 `updateForFrame()` 有
     * 「上一帧太贵就跳过」的自适应，回前台第一帧很可能正好被跳过，
     * 于是旧图会**留在屏幕上**直到下一次成功捕获。
     *
     * 用户看到的就是「底部有一层内容，但不是现在这一页」——
     * 和弱志截图里那种「糊着播放页按钮的悬浮层」是同一类观感问题。
     *
     * 这里传一个极大的预算，绕过跳帧逻辑，确保这一次真的重抓。
     */
    private fun forceGlassRecapture() {
        if (!::bottomNav.isInitialized || !::miniPlayer.isInitialized) return
        val navBg = bottomNav.background
        val miniBg = miniPlayer.background
        if (navBg !is DockGlassDrawable && miniBg !is DockGlassDrawable) return
        // 回前台时视图可能还没测量完（bounds 为空会直接返回 false），
        // 所以放到下一帧再抓一次。
        bottomNav.post {
            if (isFinishing || isDestroyed) return@post
            var redrew = false
            (bottomNav.background as? DockGlassDrawable)?.let {
                if (it.updateForFrame(frameBudgetMs = Long.MAX_VALUE)) redrew = true
            }
            if (miniPlayer.visibility == View.VISIBLE) {
                (miniPlayer.background as? DockGlassDrawable)?.let {
                    if (it.updateForFrame(frameBudgetMs = Long.MAX_VALUE)) redrew = true
                }
            }
            if (redrew) {
                if (bottomNav.isShown) bottomNav.invalidate()
                if (miniPlayer.visibility == View.VISIBLE) miniPlayer.invalidate()
            }
        }
    }

    private fun stopGlassRefresh() {
        glassRefreshing = false
        // Choreographer 没有 removeFrameCallback 之外的取消手段；
        // 回调里会检查 glassRefreshing，所以这里只要把标志置 false 即可。
    }

    /**
     * 把「玻璃质感」应用到两块底部浮层（3.1 起为**真实背景模糊**）。
     *
     * ## 3.1 到 3.1 改了什么
     *
     * 3.1 只做了「半透明 + 描边」，理由是 `setRenderEffect(createBlurEffect)`
     * 会把视图**自己的文字和图标**一起模糊掉 —— 那条判断没错，现在依然不用它。
     * 但当时的结论下早了：真正可行的路是「捕获下层 → 模糊 → 当背景画」，
     * 这不需要 RenderEffect，也就没有糊掉文字的问题。见 [DockGlassDrawable]。
     *
     * ## 为什么捕获源是 pageContainer 而不是整页
     *
     * 浮层与 pageContainer 是 FrameLayout 下的**兄弟节点**，所以 `src.draw()`
     * 只会画页面子树，不会把浮层自己画进去（父子关系才会无限递归）。
     * 顺序上浮层在 pageContainer 之后，绘制时已覆盖在它上面，观感就是「透过去」。
     *
     * ## 失败兜底
     *
     * 捕获可能因为页面尚未布局、视频页的 SurfaceView 等原因拿不到内容。
     * 那种情况下 [DockGlassDrawable] 会退回一层纯白，绝不透明 —— 宁可少一层玻璃，
     * 也不能让导航文字压在下层内容上看不清。
     */
    private fun applyGlassToDock() {
        if (!::bottomNav.isInitialized || !::miniPlayer.isInitialized) return
        val float = floatDockEnabled()
        val glass = float && glassDockEnabled()

        if (glass) {
            // 每块各建一个 Drawable 实例：它们各自捕获自己所在的那一小块，
            // 且边界/bounds 是实例级的，共享会互相踩。
            bottomNav.background = DockGlassDrawable(
                host = bottomNav,
                source = { findViewById<View>(R.id.pageContainer) },
                alphaPercent = { glassAlphaPercent() },
                blurPx = { glassBlurPx() },
                cornerDp = 20f,
                // 底色与实心模式一致（surface）：白天近白、夜间深灰。
                // 写死白色的话，夜间会变成一块发灰的白玻璃，跟 #101014 的页面脱节。
                tintColor = { getColor(R.color.surface) }
            )
            miniPlayer.background = DockGlassDrawable(
                host = miniPlayer,
                source = { findViewById<View>(R.id.pageContainer) },
                alphaPercent = { glassAlphaPercent() },
                blurPx = { glassBlurPx() },
                cornerDp = 18f,
                tintColor = { getColor(R.color.surface) }
            )
            startGlassRefresh()
            return
        }

        // 非玻璃：停掉刷新循环（否则会一直空转重绘），换回实心背景
        stopGlassRefresh()
        bottomNav.background = androidx.core.content.ContextCompat.getDrawable(
            this,
            if (float) R.drawable.bg_nav_float else R.color.surface
        )
        miniPlayer.background = androidx.core.content.ContextCompat.getDrawable(
            this, R.drawable.bg_mini
        )
    }

    /**
     * 按当前可见的浮层高度给内容区留底部空间（3.1）。
     *
     * 单独抽出来是因为它要在多个时机重算：切歌（播放条显隐变化）、切页
     * （视频页会隐藏导航）、样式切换。合并进 [applyBottomDock] 会漏掉这些时机。
     *
     * 算法按「最上面那块可见浮层的顶部」算，不做叠加 —— 播放条是**叠在**
     * 导航之上的，两块的高度不能相加后再各自加间距（那会把留白算大一圈）。
     */
    private fun updateDockPadding() {
        val container = findViewById<View>(R.id.pageContainer) ?: return
        if (!::bottomNav.isInitialized || !::miniPlayer.isInitialized) return
        val float = floatDockEnabled()

        // 导航块占的高度 = 自身高度 + 悬浮时的底部外边距
        val navTotal = if (bottomNav.visibility == View.VISIBLE) {
            bottomNav.height + (if (float) dp(12f) else 0)
        } else {
            0
        }
        // 播放条坐在导航顶上，还要再加它与导航之间的 6dp 间距
        val miniTotal = if (miniPlayer.visibility == View.VISIBLE && miniPlayer.height > 0) {
            navTotal + miniPlayer.height + dp(6f)
        } else {
            navTotal
        }

        // ⚠️ 3.1 修：padding 必须加在**滚动容器**上，不能加在 pageContainer 上。
        //
        // 上一版加在 pageContainer（FrameLayout）上，结果适得其反：FrameLayout 的
        // padding 会把子 View 的可用区**缩小**，内容被顶到浮层之上，浮层下面永远
        // 只剩一块空底色 —— 正好与「悬浮下面应该有内容透出来」相反（弱志反馈）。
        //
        // 正确做法：给每个 RecyclerView 加 paddingBottom，并保证 clipToPadding=false。
        // 滚动内容因此会画到浮层下方（透出来），滚到底时最后一项也能从浮层下露出来。
        container.setPadding(
            container.paddingLeft, container.paddingTop, container.paddingRight, 0
        )
        applyDockPaddingToScrollers(miniTotal)
    }

    /**
     * 把所有滚动容器的底部 padding 设为「浮层占用高度 + 它原本的留白」。
     *
     * 记住原始值放在 tag 里，关掉悬浮 / 隐藏浮层时还原 —— 不能直接覆盖成 0，
     * 否则 XML 里那些 8dp / 12dp 的小留白会永久丢失（列表贴到底边很难看）。
     */
    private fun applyDockPaddingToScrollers(dockHeight: Int) {
        val scrollerIds = intArrayOf(
            R.id.recyclerDiscover, R.id.recyclerFavorites,
            R.id.recyclerPlaylists, R.id.recyclerArtists,
            R.id.recyclerSongs, R.id.recyclerPlaylistsPage,
            R.id.recyclerSearch, R.id.recyclerVideos, R.id.recyclerLyricFull
        )
        for (id in scrollerIds) {
            val v = findViewById<View>(id) ?: continue
            // 首次处理时把 XML 里的原始留白存起来（重入不会覆盖成叠加值）
            if (v.getTag(R.id.dock_orig_pad) == null) {
                v.setTag(R.id.dock_orig_pad, v.paddingBottom)
            }
            val orig = v.getTag(R.id.dock_orig_pad) as Int
            val target = orig + dockHeight
            if (v.paddingBottom != target) {
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, target)
            }
            // 内容要能画到 padding 区域里，才能「透」到浮层下方。
            // 大多数布局已在 XML 里设为 false，这里补一道，防止某个页面漏了。
            if (v is RecyclerView && v.clipToPadding) v.clipToPadding = false
        }
    }

    private fun floatDockEnabled(): Boolean = prefs.getBoolean(KEY_FLOAT_DOCK, true)

    private fun glassDockEnabled(): Boolean = prefs.getBoolean(KEY_GLASS_DOCK, false)

    /**
     * 玻璃的白色浓度（3.1，默认 62%）。
     *
     * 含义与预览图一致：数值越高越不透明、透过去的越少。
     * 默认 62% 取自预览图 —— 再低会让导航文字压在花哨封面上难认，
     * 再高就跟实心背景没什么区别了。
     */
    private fun glassAlphaPercent(): Int = prefs.getInt(KEY_GLASS_ALPHA, 62).coerceIn(0, 100)

    /**
     * 背景模糊强度（3.1，默认 26）。单位是**捕获图上的像素半径**。
     *
     * 因为捕获时先降采样 4 倍（见 [DockGlassDrawable.DOWNSCALE]），
     * 26 对应到屏幕实际视觉半径约为 26px，与预览图的 `blur(26px)` 接近。
     * 0 = 关闭模糊（只保留半透明），上限 60 —— 再高在降采样图上会出现色块。
     */
    private fun glassBlurPx(): Int = prefs.getInt(KEY_GLASS_BLUR, 26).coerceIn(0, 60)

    private fun applyAppearance() {
        val idleColor = prefs.getInt(KEY_LYRIC_IDLE_COLOR, IDLE_DEFAULT)
        val curColor = prefs.getInt(KEY_LYRIC_CUR_COLOR, CUR_DEFAULT)
        // 封面背景开启时：非当前行/译文行都要提亮（浅色主题的 text_normal/text_hint
        // 压在 70% 黑遮罩上会糊掉，2.12.1）。用户显式自定义过的颜色尊重用户选择。
        val onCover = coverBgEnabled() && currentCoverBmp != null
        val idleResolved = when {
            idleColor != IDLE_DEFAULT -> idleColor
            onCover -> getColor(R.color.cover_lyric_idle_on_photo)
            else -> -1
        }
        lyricAdapter.applyStyle(
            prefs.getInt(KEY_LYRIC_SIZE, 18),
            prefs.getInt(KEY_LYRIC_FONT, 0),
            idleResolved,
            if (curColor == CUR_DEFAULT) -1 else curColor,
            if (onCover) getColor(R.color.cover_text_hint_on_photo) else -1
        )
        val uiSize = prefs.getInt(KEY_UI_SIZE, 15)
        songAdapter.applyUiSize(uiSize)
        searchAdapter.applyUiSize(uiSize)
        gridAdapter.applyUiSize(uiSize)
        treeAdapter.applyUiSize(uiSize)
        discoverAdapter.applyUiSize(uiSize)
        // 2.14：新建的「歌单」页也用同一个字号设置（网格样式与库页一致）
        if (::playlistsPageAdapter.isInitialized) playlistsPageAdapter.applyUiSize(uiSize)
        // 2.16：主推荐卡片同样跟随字号
        updateDiscoverPrimaryTextSize()
        // 3.0.5：封面显示方式（裁满 / 完整）下发到所有列表
        applyCoverFitEverywhere()
        // 3.0.6：封面上的「N 首」徽标显隐
        applyCoverCountBadge()
    }

    /**
     * 把「封面显示方式」应用到所有封面位（3.0.5）。
     *
     * 列表走各自的 [applyCoverFit]（内部 notifyDataSetChanged，绑定时会调用 [applyCoverScale]）；
     * 播放页大封面与发现页主推荐不是列表项，单独设 scaleType。
     */
    private fun applyCoverFitEverywhere() {
        val full = coverFullImage()
        if (::songAdapter.isInitialized) songAdapter.applyCoverFit(full)
        if (::searchAdapter.isInitialized) searchAdapter.applyCoverFit(full)
        if (::gridAdapter.isInitialized) gridAdapter.applyCoverFit(full)
        if (::treeAdapter.isInitialized) treeAdapter.applyCoverFit(full)
        if (::discoverAdapter.isInitialized) discoverAdapter.applyCoverFit(full)
        if (::playlistsPageAdapter.isInitialized) playlistsPageAdapter.applyCoverFit(full)
        if (::favoritesAdapter.isInitialized) favoritesAdapter.applyCoverFit(full)
        if (::videoAdapter.isInitialized) videoAdapter.applyCoverFit(full)
        // 播放页 CD 大封面（280dp 正方形）——非 1:1 封面在这里最明显
        if (::imgCd.isInitialized) applyCoverScale(imgCd, full)
        // 发现页主推荐大卡
        findViewById<ImageView>(R.id.imgPrimaryCover)?.let { applyCoverScale(it, full) }
    }

    private fun applyDarkMode(dark: Boolean) {
        AppCompatDelegate.setDefaultNightMode(
            if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    // ---------- UI 更新 ----------

    private fun updatePlayButtons(playing: Boolean) {
        btnPlayPlayer.setImageResource(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        btnMiniPlay.text = getString(if (playing) R.string.pause else R.string.play)
        btnMiniPlay.setCompoundDrawablesWithIntrinsicBounds(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            0, 0, 0
        )
    }

    /**
     * 2.16：进度区改为「左当前位置 · 右总时长」两端独立显示。
     *
     * 此前是一行居右的 `00:00 / 00:00`，目标稿要求两端分列。
     * 拖动中只更新左侧（预览当前位置），总时长保持不动。
     */
    private fun updateTime(pos: Int) {
        txtTime.text = formatTime(pos)
        txtTimeTotal.text = if (durationMs > 0) formatTime(durationMs) else "--:--"
    }

    // ---------- 权限 ----------

    private fun persistRead(uri: Uri) {
        // 读、写分开 take：某些文件提供方只授予读权限，一次同时请求读写会
        // 因写权限未授予而整体抛 SecurityException——连读权限都保不住（1.33 的老坑）。
        // 分开 try 就能「有多少拿多少」；2.1 起选文件夹时已同时申请写权限。
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // 忽略：个别文件提供方不支持持久化权限
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            // 未授予写权限：识别歌词会走应用内兜底，重选一次文件夹即可
        }
    }

    private fun hasPersistRead(uri: Uri): Boolean =
        contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

    companion object {
        private const val KEY_TREE = "tree_uri"
        private const val KEY_TREES = "tree_uris"
        private const val KEY_AUTO_SCAN = "auto_scan"
        private const val KEY_IMMERSION_SECONDS = "immersion_seconds"
        private const val KEY_IMMERSION_ENABLED = "immersion_enabled"
        /** 沉浸歌词显示几行（1 = 只看当前行，3 = 当前 + 上下各一，3.0.3）。 */
        private const val KEY_IMMERSION_LINES = "immersion_lines"
        /** 沉浸时是否保持屏幕常亮（3.1.4，B站「厍子Sama」）。 */
        private const val KEY_IMMERSION_KEEP_SCREEN_ON = "immersion_keep_screen_on"
        /** 是否在播放页显示「左右声道反转」按钮（3.0.3；3.0.7 起由工具行自定义接管，仅作迁移兼容）。 */
        private const val KEY_SHOW_CHANNEL_FLIP = "show_channel_flip"
        /** 播放页工具行配置：逗号分隔的 tool id，顺序即显示顺序（3.0.7）。 */
        private const val KEY_PLAYER_TOOLS = "player_tools"
        const val TOOL_TIMER = "timer"
        const val TOOL_PLAY_MODE = "playmode"
        const val TOOL_QUEUE = "queue"
        const val TOOL_LYRICS = "lyrics"
        const val TOOL_VIDEO = "video"
        const val TOOL_CHANNEL_FLIP = "channel_flip"
        const val TOOL_DESKTOP_LYRICS = "desktop_lyrics"
        /** 音乐库顶部标题栏密度（3.0.4）：0 完整 / 1 精简 / 2 极简。 */
        private const val KEY_LIB_HEADER = "lib_header_style"
        /**
         * 封面显示方式（3.0.5）：false 裁满（centerCrop，默认，与历史观感一致）/ true 完整（fitCenter）。
         *
         * 粉丝反馈「封面比较大就只显示中间一小块」——根因是所有封面容器都是固定正方形，
         * 非 1:1 的封面用 centerCrop 必然被居中裁掉两侧或上下。按弱志 2026-10-30 的决定
         * 做成开关（方案 B），默认保持「裁满」，不改变老用户观感。
         */
        private const val KEY_COVER_FIT = "cover_full_image"
        /**
         * 歌曲列表排序方式（3.0.6）。
         *
         * 粉丝（B 站）：「添加更多排序，正序倒序，添加到媒体库时间，修改时间等」、
         * 「可以增加一个按文件修改时间排序吗，因为每次下新的都要找一会」。
         * 值见 [SongSorter]；默认 [SongSorter.NONE]（保持扫描顺序，老用户观感不变）。
         */
        private const val KEY_SONG_SORT = "song_sort_mode"
        /** 歌曲排序是否倒序（3.0.6，默认 false = 正序）。 */
        private const val KEY_SONG_SORT_DESC = "song_sort_desc"
        /** 封面右下角是否显示「N 首」徽标（3.0.6，默认 true）。 */
        private const val KEY_COVER_COUNT = "cover_count_badge"
        /**
         * 歌单是否可拖动排序（3.0.4，默认开）。
         *
         * 粉丝反馈「我本身有整理归纳文件夹的习惯，这个功能完全用不到而且很容易误触，
         * 希望这个功能和对应的图标遮挡能关闭」。默认保持开启，老用户观感不变。
         */
        private const val KEY_PLAYLIST_DRAG = "playlist_drag_enabled"
        /**
         * 是否显示音乐库的「歌单 / 歌手」切换栏（3.0.4，默认显示）。
         *
         * 粉丝反馈「搜索栏下方的歌单/歌手的切换栏对于我个人也完全用不到」。
         * ⚠️ 关掉后歌手列表就没有入口了（3.0 起底部导航已移除「歌手」tab，
         * 这条切换栏是唯一入口），所以关掉时强制回到歌单视图；
         * 同时排序入口必须迁到搜索行，否则用户再也改不了歌单排序。
         */
        private const val KEY_LIB_SEG_ROW = "lib_seg_row"
        /**
         * 是否显示首字母导航（3.0.4，**默认关**）。
         *
         * 弱志 2026-10-30 实测后反馈「加上以后观感其实不好，所以我建议是加开关」，
         * 所以默认不显示，需要的用户自己去设置里打开。
         */
        private const val KEY_ALPHA_INDEX = "alpha_index_enabled"
        /**
         * 底部「悬浮」样式（3.1，**默认开**）。
         *
         * 弱志 2026-11-14：「悬浮效果默认开启吧，这个是净增益」——
         * 播放条与导航脱离屏幕底边、各自成圆角块，视觉上不再是一块压死的灰条。
         * 这是纯 layout 改动，全 Android 版本一致，无性能开销，故默认开启；
         * 不喜欢的用户（或低端机上觉得留白太多）可在设置里关掉，退回原来的贴底样式。
         */
        private const val KEY_FLOAT_DOCK = "float_dock"
        /**
         * 底部玻璃质感（3.1，**默认关**）。
         *
         * 依赖悬浮：贴底模式下没有圆角块，玻璃没有意义。
         * Android 12（API 31）以下没有系统级模糊，会退化成「半透明 + 描边」。
         */
        private const val KEY_GLASS_DOCK = "glass_dock"
        /**
         * 玻璃的白色浓度（3.1，默认 62）与背景模糊强度（3.1，默认 26）。
         *
         * 弱志 2026-11-14 反馈「没有找到调试液态玻璃透明度的设置」——
         * 预览图里那两个滑块本来就该在设置里能调，3.1 漏了。
         * 两个值都是**实时生效**的：滑块松手即重绘，不必重进页面。
         */
        private const val KEY_GLASS_ALPHA = "glass_alpha"
        private const val KEY_GLASS_BLUR = "glass_blur"
        private const val MODULE_DISCOVER = "discover"
        private const val MODULE_LIBRARY = "library"
        /**
         * 3.0：底部导航**不再包含**「歌手」（音乐库页上方的分段控件已有同一入口，重复了）。
         * 常量本身保留——[showSegment] 与 [selectModule] 的内部分支仍在用。
         */
        private const val MODULE_ARTISTS = "artists"
        private const val MODULE_FAVORITES = "favorites"
        private const val MODULE_VIDEO = "video"
        private const val KEY_NAV_TABS = "nav_tabs"
        private const val KEY_NAV_DEFAULT = "nav_default"
        private const val KEY_NAV_MIGRATED_20 = "nav_migrated_2_0"
        /** 3.0 迁移：把老用户导航配置里的「歌手」摘掉（仅一次）。 */
        private const val KEY_NAV_MIGRATED_30 = "nav_migrated_3_0"
        private val ALL_MODULES =
            listOf(MODULE_DISCOVER, MODULE_LIBRARY, MODULE_FAVORITES, MODULE_VIDEO)
        private const val DEFAULT_NAV = "discover,library,favorites,video"
        private const val KEY_DARK = "dark_mode"
        /** 2.12.1：歌词页/播放页用当前封面作背景（设置-主题 开关）。 */
        private const val KEY_COVER_BG = "cover_background"
        /** 封面背景加载分辨率下限/上限：太低铺满会糊，太高白占内存。 */
        private const val COVER_LOAD_MIN = 800
        private const val COVER_LOAD_MAX = 1080
        private const val KEY_LYRIC_SIZE = "lyric_size"
        private const val KEY_UI_SIZE = "ui_size"
        private const val KEY_LYRIC_FONT = "lyric_font"
        private const val KEY_TRANS_PROVIDER = "trans_provider"
        private const val KEY_TRANS_BASE = "trans_base"
        private const val KEY_TRANS_KEY = "trans_key"
        private const val KEY_TRANS_MODEL = "trans_model"
        /** 本地离线翻译的 beam 宽度（3.0）：1=贪心最快，>1 质量更好但耗时约 ×N。 */
        private const val KEY_MT_BEAMS = "mt_beams"
        /** 解码质量：快速（贪心）。用户可见承诺是「快速」，故这是默认值。 */
        private const val MT_BEAMS_FAST = 1
        /** 解码质量：高质量（beam）。取 4 是为了与训练侧评估口径一致（评估脚本用 num_beams=4）。 */
        private const val MT_BEAMS_QUALITY = 4
        private const val KEY_AUTO_TRANS = "auto_translate"
        /**
         * 单行翻译失败的最大重试次数（2.13 熔断）。
         * 超过后该行不再重发，避免永久失败行把费用放大几十倍。
         */
        private const val MAX_LINE_RETRY = 2
        /** 歌单排序方式（2.13）。 */
        private const val KEY_PLAYLIST_SORT = "playlist_sort"
        private const val SORT_DEFAULT = "default"
        private const val SORT_NAME = "name"
        private const val SORT_RECENT = "recent"
        private const val SORT_RANDOM = "random"
        /**
         * 按文件修改时间（3.0.6）。
         *
         * 弱志：「我目前只有歌曲支持修改时间排序，我觉得歌单也应该支持上」。
         * 取歌单里**最新**那首歌的修改时间 —— 刚下载新歌的文件夹会自动浮到前面。
         * 与 [LibraryTree] 里的同名常量值必须一致（树形排序复用同一个 prefs 键）。
         */
        private const val SORT_MODIFIED = "modified"
        /**
         * 切歌后「新首帧」的等待宽限期（2.13）。
         * 旧播放器的余帧会在这个时间内继续触发 onSurfaceTextureUpdated，
         * 期间到达的帧不算新视频的首帧。
         */
        private const val FRAME_GRACE_MS = 120L
        private const val KEY_TITLE_FROM_FILENAME = "title_from_filename"
        private const val KEY_DESKTOP_ON = "desktop_lyrics_on"
        private const val KEY_DESKTOP_SIZE = "desktop_lyrics_size"
        private const val KEY_DESKTOP_ALPHA = "desktop_lyrics_alpha"
        private const val KEY_DESKTOP_LOCKED = "desktop_lyrics_locked"
        private const val KEY_DESKTOP_CENTER = "desktop_lyrics_center"
        private const val KEY_MIX_AUDIO = "mix_audio"
        private const val KEY_LIB_LAYOUT = "lib_layout"
        private const val KEY_SEEK_STEP = "seek_step"
        /**
         * 返回键回退级数（2.15）。
         * 粉丝反馈「返回键回退的级数有点高，偏向返回主界面而非上一级」：
         * 2.12 按 up 的建议做成了「歌词页返回直接跳队列来源列表」，现在需要让用户自己选。
         * 0 = 逐级（歌词 → 播放页 → 列表，默认）；1 = 直跳（歌词 → 列表，2.12 旧行为）。
         */
        private const val KEY_BACK_STEP = "back_step"
        private const val KEY_VIDEO_TAP_ZONE = "video_tap_zone"
        private const val VIDEO_TAP_ZONE_DEFAULT = 50
        private const val BACK_STEP_WISE = 0
        private const val BACK_STEP_JUMP = 1
        private const val KEY_LYRIC_IDLE_COLOR = "lyric_idle_color"
        private const val IDLE_DEFAULT = 0 // -1 会与"未设"冲突，用 0 表示默认 text_normal
        // 1.30：新增主题靛蓝（八种主题色的第一种），共 9 色，每行 3 个正好三行
        private val LYRIC_IDLE_COLORS = intArrayOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFF9CA3AF.toInt(),
            0xFFF59E0B.toInt(), 0xFFE0245E.toInt(), 0xFF06B6D4.toInt(),
            0xFF8B5CF6.toInt(), 0xFF4ADE80.toInt(), 0xFF4A6CF7.toInt()
        )
        private const val KEY_LYRIC_CUR_COLOR = "lyric_cur_color"
        private const val CUR_DEFAULT = 0 // 0 = 未自定义，跟随主题色
        private const val KEY_SEEKBAR_COLOR = "seekbar_color"
        private const val SB_DEFAULT = 0 // 0 = 未自定义，跟随主题色
        // 1.30：加宽 12 色板（非当前歌词 9 色 + 蓝/绿/粉三个主题色），播放中歌词与进度条共用
        private val PALETTE_12 = intArrayOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFF9CA3AF.toInt(),
            0xFFF59E0B.toInt(), 0xFFE0245E.toInt(), 0xFF06B6D4.toInt(),
            0xFF8B5CF6.toInt(), 0xFF4ADE80.toInt(), 0xFF4A6CF7.toInt(),
            0xFF1976D2.toInt(), 0xFF0E9F6E.toInt(), 0xFFEC4899.toInt()
        )
        private const val KEY_DESKTOP_COLOR = "desktop_lyrics_color"
        private const val DESKTOP_COLOR_DEFAULT = -1 // 白色
        private val SPEED_LIST = floatArrayOf(1f, 1.5f, 2f, 3f, 4f)
        private const val KEY_ALARM_ON = "alarm_play_on"
        private const val KEY_ALARM_HOUR = "alarm_play_hour"
        private const val KEY_ALARM_MINUTE = "alarm_play_minute"
        private const val SUPPORT_URL = "https://www.ifdian.net/a/ruozhi521"
    }

    /** 选择整个文件夹并请求可持久化读+写权限。 */
    private class OpenTreePersistable : ActivityResultContract<String?, Uri?>() {
        override fun createIntent(context: Context, input: String?): Intent {
            // 【2.1 关键修复】原来只带 FLAG_GRANT_READ_URI_PERMISSION：
            // 系统就不会授予写权限 → 识别歌词写同目录 .lrc 必然 Permission Denial
            // → 100% 落进「应用内兜底」（所有机型、所有用户都一样，重选文件夹也没用）。
            // 必须把写权限一起申请，SAF 才能在同目录 createDocument 出 .lrc。
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
            // 3.0.1：一键扫描时传 SAF docId（如 `primary:asmr/RJ1`）预定位到候选文件夹 ——
            // 用户进去后通常只需点一下「使用此文件夹」，不用自己翻目录（这正是粉丝的痛点）
            if (!input.isNullOrBlank()) {
                try {
                    intent.putExtra(
                        "android.provider.extra.INITIAL_URI",
                        DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents",
                            input
                        )
                    )
                } catch (e: Exception) {
                    // 预定位失败不影响授权本身
                }
            }
            return intent
        }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
            return if (resultCode == Activity.RESULT_OK) intent?.data else null
        }
    }
}
