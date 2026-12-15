package com.example.subtitleplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.net.Uri
import java.io.File

/**
 * 前台播放服务：持有 MediaPlayer，提供通知栏/锁屏控制，独立于 Activity 存活，
 * 保证退到后台、锁屏也能稳定播放。
 */
class MediaPlaybackService : Service() {

    interface Listener {
        /** 歌曲切换：song 为 null 表示无歌曲；lines 为当前歌词（可能为空）。 */
        fun onSongChanged(song: Song?, lines: List<SubtitleLine>, lyricName: String?)

        /** 进度回调：lyricIndex 为当前应高亮的歌词行索引，-1 表示无。 */
        fun onProgress(position: Int, duration: Int, lyricIndex: Int)

        fun onPlayStateChanged(playing: Boolean)

        /** 队列、当前下标或队列中任一首歌的标签变化。 */
        fun onQueueChanged() {}

        /** 声道反转开关变化（3.0.3）。默认空实现，避免所有实现类被迫改动。 */
        fun onChannelFlipChanged(on: Boolean) {}
    }

    companion object {
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        const val ACTION_PLAY_PAUSE = "com.example.subtitleplayer.PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.subtitleplayer.NEXT"
        const val ACTION_PREV = "com.example.subtitleplayer.PREV"
        const val ACTION_TOGGLE_LYRICS = "com.example.subtitleplayer.TOGGLE_LYRICS"
        /** 一键左右声道反转（3.0.3）。通知栏按钮与设置里的快捷开关都发这个 action。 */
        const val ACTION_TOGGLE_CHANNEL_FLIP = "com.example.subtitleplayer.TOGGLE_CHANNEL_FLIP"
        /** 声道反转状态（应用级共享，Activity 与服务都读它）。 */
        const val KEY_CHANNEL_FLIP = "channel_flip"
        const val ACTION_ALARM_PLAY = "com.example.subtitleplayer.ALARM_PLAY"
        const val KEY_LAST_URI = "last_uri"
        const val KEY_LAST_POS = "last_pos"
        const val KEY_PER_SONG = "per_song_pos"
        // 定时开始播放（与 MainActivity 设置对话框共用字符串）
        const val KEY_ALARM_ON = "alarm_play_on"
        const val KEY_ALARM_ONCE = "alarm_play_once"
        const val KEY_ALARM_HOUR = "alarm_play_hour"
        const val KEY_ALARM_MINUTE = "alarm_play_minute"
        const val KEY_DESKTOP_ON = "desktop_lyrics_on"
        const val KEY_MIX_AUDIO = "mix_audio"
        const val KEY_PLAY_MODE = "play_mode"
        const val KEY_LYRICON = "lyricon_enabled"
        /**
         * 下发到 MediaSession 的歌词字段 key（3.1.5）。
         *
         * ⚠️ 框架的 `android.media.MediaMetadata` **没有** `METADATA_KEY_LYRICS` 常量
         * （那是 androidx `MediaMetadataCompat` 才有的），直接写常量名编译不过。
         * 这里用它的标准字符串值 —— 第三方模块基本都是
         * `MediaMetadataCompat.fromMediaMetadata(...).getString(METADATA_KEY_LYRICS)`，
         * 取到的就是同一个 key。
         */
        const val KEY_METADATA_LYRICS = "android.media.metadata.LYRICS"
        // 3.1.2：模式常量统一由 [PlayModeRules] 定义，这里只做转发。
        // 此前这里自己定义一份、界面再写一份 `% 4`，加第五种模式时漏改
        // 就会「新模式永远切不到」且不报错 —— 两份定义是这类漏改的温床。
        const val MODE_SEQUENCE = PlayModeRules.MODE_SEQUENCE
        const val MODE_SHUFFLE = PlayModeRules.MODE_SHUFFLE
        const val MODE_REPEAT_ONE = PlayModeRules.MODE_REPEAT_ONE
        /** 顺序播放，播完当前队列最后一首后暂停。 */
        const val MODE_SEQUENCE_STOP = PlayModeRules.MODE_SEQUENCE_STOP
        /**
         * 单曲播放：只播当前这一首，播完就停，不自动下一首（3.1.2）。
         *
         * B站粉丝：「有能设置播完一首 asmr 就暂停不放下一首 asmr 的选项吗」。
         * 与 [MODE_SEQUENCE_STOP] 的区别：那个要播到**队列末尾**才停，
         * 这个每首都停 —— 音声一首几十分钟，听完就该停下缓一缓。
         */
        const val MODE_SINGLE_STOP = PlayModeRules.MODE_SINGLE_STOP

        /** 播放模式的总数（[PlayModeRules.nextPlayMode] 取模用）。 */
        const val MODE_COUNT = PlayModeRules.MODE_COUNT
    }

    private val binder = PlaybackBinder()
    private val handler = Handler(Looper.getMainLooper())
    private var listener: Listener? = null

    private var mediaPlayer: MediaPlayer? = null
    /**
     * ExoPlayer 兜底引擎（1.33）：个别 Android 16 机型 MediaPlayer 出声即报
     * -19(ENODEV)（均衡器/音频属性均已排除），切 ExoPlayer 恢复正常。
     * 仅在 MediaPlayer 自愈失败后启用（useExo），正常机型永不触碰，行为不变。
     */
    private var exoPlayer: androidx.media3.exoplayer.ExoPlayer? = null
    private var useExo = false
    /**
     * 声道反转是否已生效（3.0.3）。
     *
     * 为什么必须切引擎：**MediaPlayer 没有任何交换声道的 API**（AudioEffect 标准库里
     * 只有均衡器 / 混响 / 虚拟环绕，都做不了 L/R 交换）。唯一可行的是 media3 的
     * `AudioProcessor`（PCM 层逐帧交换），所以「开启反转」时强制走 ExoPlayer。
     * 依据弱志 2026-10-27 的选择：默认仍走 MediaPlayer，只在开启声道反转时才切。
     */
    private var channelFlipOn = false
    /** 视频 surface（视频页绑定时记录；切歌/循环后新播放器需重新绑定画面）。 */
    private var attachedVideoSurface: android.view.Surface? = null
    /** 解码后的真实视频尺寸（含旋转修正，区别于 MediaMetadataRetriever 的存储方向）。 */
    private var videoWidth = 0
    private var videoHeight = 0
    /** 视频尺寸解出后回调（视频页用于修正方向与画面比例）。 */
    var onVideoSizeChanged: ((Int, Int) -> Unit)? = null
    private var isPrepared = false
    private var durationMs = 0
    private var speed = 1f
    /**
     * 3.0.8：进行中的精确 seek 目标（-1 = 没有 seek 在进行）。
     *
     * 为什么需要：`seekTo` 是**异步**的，调用返回时引擎还在旧位置。而进度轮询
     * 每 300ms 读一次位置去算当前歌词行 —— 若 seek 尚未落定，读到的是旧位置，
     * 刚点高的那一行会被立刻弹回原来的行。粉丝说的「定位不准」里，有一半是这个
     * 视觉现象（另一半是落点精度，见 [SeekPrecisionRules]）。
     * 做法：seek 期间把**对外报告的位置**锁定成目标值，引擎真的到位后再交还。
     */
    private var seekLockTargetMs = -1
    /** 发起 seek 的时刻（elapsedRealtime），用于兜底超时。 */
    private var seekLockAtMs = 0L
    /**
     * 播放失败过的歌（uri）。onError 自动切歌的熔断依据：
     * 整轮列表全部失败过才停止，而不是「连续失败」——部分机型
     * prepare 成功但 start 后解码报错，连续计数会被 onPrepared 之外
     * 的成功表象绕过，造成无限切歌（OriginOS 6 反馈，1.32）。
     * 真正播响（start 成功）或换播放列表时清空。
     */
    private val playFailedUris = HashSet<String>()
    /**
     * -19 (ENODEV) 自愈：该 uri 已重试过一次。按 uri 记（不随播放器重建丢失），
     * 稳定播放 3 秒后或换列表时清空。同一首最多自愈一次，防死循环。
     */
    private var deviceErrorRetriedUri: String? = null
    /** 因 -19 卸载过均衡器后，本会话不再自动挂载（避免每首歌都要失败重试一轮）。 */
    private var fxSuppressedByDeviceError = false
    /** 每首歌独立进度记忆（默认关，设置开）。uri -> positionMs。 */
    private val perSongPositions = HashMap<String, Int>()
    private var perSongLoaded = false

    private var songs: List<Song> = emptyList()
    private var index = -1
    private var lyricMap: Map<String, LyricRef> = emptyMap()
    private var lyricLines: List<SubtitleLine> = emptyList()
    private var lyricName: String? = null
    private val lyricWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "song-lyrics").apply { isDaemon = true }
    }
    @Volatile private var lyricTicket = 0L
    private var pendingLyrics: java.util.concurrent.Future<*>? = null
    private var loadingLyrics = false
    fun lyricsLoading(): Boolean = loadingLyrics
    internal var lyricPage: TranslationVault.Page? = null
        private set
    private var lyricTrans: Map<Int, String> = emptyMap()

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var resumeAfterFocusLoss = false

    /**
     * 当前输出设备分类（3.1.1）。用来判断「原来的耳机没了」——
     * 见 [AudioRouteRules.shouldPauseOnRouteChange]。
     */
    private var routeKind: AudioRouteRules.Kind? = null

    /**
     * 输出设备变化监听（3.1.1）。
     *
     * 为什么不能只靠 `ACTION_AUDIO_BECOMING_NOISY`：那个广播只在「即将改由扬声器外放」时发出。
     * 粉丝反馈的场景是「有线耳机拔出 → 系统立刻切到无线耳机」，中间**没有经过扬声器**，
     * 广播根本不发，于是继续播、用户以为出问题了。
     * 这里改为跟踪路由本身：只要从私人设备（有线/蓝牙/USB）落到别的设备上就暂停，
     * 不管是落到扬声器还是另一只耳机。
     */
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            handleRouteChanged("added")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            handleRouteChanged("removed")
        }

        /**
         * 重新取一次当前输出设备，与上次比较后决定是否暂停。
         *
         * ⚠️ 必须在**主线程的下一轮**再读设备列表：回调里立刻调 `getDevices` 有时仍返回
         * 变化前的快照（系统尚未完成路由切换），会得出「没变化」的错误结论。
         */
        private fun handleRouteChanged(reason: String) {
            handler.post {
                val am = audioManager ?: return@post
                val after = AudioRouteRules.activeOutput(
                    am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
                )
                val before = routeKind
                routeKind = after
                if (before == null) return@post
                if (!AudioRouteRules.shouldPauseOnRouteChange(before, after)) return@post
                PlaybackLog.log("audio route $before -> $after ($reason)")
                if (engineIsPlaying()) {
                    PlaybackLog.log("audio route lost private device -> pause")
                    pause()
                }
            }
        }
    }

    private var mediaSession: MediaSession? = null
    private var foregroundShown = false

    private var sleepRunnable: Runnable? = null

    private var desktopLyrics: DesktopLyricsOverlay? = null

    private val statePrefs by lazy {
        getSharedPreferences("play_state", Context.MODE_PRIVATE)
    }
    private var tick = 0
    private var pendingResumeMs = 0
    private var forcePlayAfterSeek = false
    private val lyriconBridge by lazy { LyriconBridge(this) }
    private var notificationArtwork: android.graphics.Bitmap? = null

    /**
     * 给 MediaSession 的封面（3.1.5）。
     *
     * ## 为什么要和通知的封面分开
     *
     * 通知只需要 96px 的小图；而**第三方媒体岛/状态栏歌词模块要靠这张图取色**
     * （粉丝「月宫ルナ」附的模块日志：`媒体岛光效颜色未准备: reason=no_native_cover_palette`）。
     * 96px 的图虽然也能取色，但模糊边缘多、主色偏移大，动效会脏。
     *
     * ## 为什么不直接给 512
     *
     * MediaMetadata 走 Binder 事务，整次约 1 MB 上限，超了抛
     * `TransactionTooLargeException` —— 崩在 system_server 调用里，日志极难定位。
     * 320×320×4 ≈ 410 KB，加上歌词文本（上限 24k 字符）仍在预算内。
     */
    private var sessionArtwork: android.graphics.Bitmap? = null

    /** [sessionArtwork] 对应的歌曲 uri，用于丢弃「换歌后迟到的旧回调」。 */
    private var sessionArtworkSongUri: String? = null

    /** 歌词文本缓存（LRC）。只在歌词/译文变化后重算，避免每次 seek 都拼一遍。 */
    private var lyricCacheText: String? = null

    /** 歌词需要重算。由 [invalidateSessionLyric] 置位，[updateMediaSession] 消费。 */
    private var sessionLyricDirty = true


    private val progressRunnable = object : Runnable {
        override fun run() {
            if (isPrepared) {
                // 3.0.8：用 reportedPosition 而非 enginePosition —— seek 进行中
                // 必须报目标值，否则刚点高的歌词行会被这次轮询弹回去
                val pos = reportedPosition()
                listener?.onProgress(pos, durationMs, lyricIndexAt(pos))
                desktopLyrics?.updateLyrics(lyricLines, lyricTrans, pos)
                tick++
                if (tick % 4 == 0) lyriconBridge.syncPosition(pos)
                if (tick % 30 == 0) savePosition()
                // 播放稳定超过 3 秒才算「真成功」：清空失败记录（1.33 日志实锤——
                // start 后立刻 clear 会被 20ms 后到达的 onError 打穿，熔断永不累积）
                if (pos > 3000 && playFailedUris.isNotEmpty()) {
                    PlaybackLog.log("playback stable >3s: clear failed (${playFailedUris.size})")
                    playFailedUris.clear()
                    deviceErrorRetriedUri = null
                }
                handler.postDelayed(this, 300)
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        // 混合播放模式：不响应任何焦点变化（与其他音频同时出声，互不打断）
        if (isMixAudioOn()) return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeAfterFocusLoss = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeAfterFocusLoss = isPlaying()
                pause()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeAfterFocusLoss) {
                    resumeAfterFocusLoss = false
                    play()
                }
            }
            else -> {
                // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK 等：保持播放
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createChannel()
        initMediaSession()
        // 词幕开关（设置里可关，默认关闭）
        lyriconBridge.enabled = getSharedPreferences("player", Context.MODE_PRIVATE)
            .getBoolean(KEY_LYRICON, false)
        // 耳机拔出/蓝牙断开（1.33）：系统广播「即将变吵」→ 自动暂停防外放
        val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        androidx.core.content.ContextCompat.registerReceiver(
            this, becomingNoisyReceiver, noisyFilter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // 3.1.1：路由跟踪。补上「拔出有线耳机后直接切到蓝牙」这条
        // `ACTION_AUDIO_BECOMING_NOISY` 覆盖不到的路径（没有外放，广播不发）。
        try {
            audioManager?.let { am ->
                routeKind = AudioRouteRules.activeOutput(
                    am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
                )
                am.registerAudioDeviceCallback(audioDeviceCallback, handler)
                PlaybackLog.log("audio route watch on, initial=$routeKind")
            }
        } catch (e: Exception) {
            // 监听不上不影响播放，退化成只有 BECOMING_NOISY 那条老路径
            PlaybackLog.log("audio route watch FAIL: ${e.message}")
        }
    }

    /**
     * 耳机断开自动暂停（1.33）。
     * 决策：混合播放模式下同样暂停——混合模式「无视」的是其他应用抢音频焦点的
     * 暂停命令；拔耳机是物理事件，继续播会突然外放扰民，属于防尴尬保护。
     * 暂停后点播放即可继续，混合模式特性（不抢焦点、不被其他应用打断）不受影响。
     */
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (engineIsPlaying()) {
                PlaybackLog.log("headphones disconnected (becoming noisy) -> pause")
                pause()
            }
        }
    }

    /** 设置页开关：开启/关闭状态栏歌词推送（词幕）。 */
    fun setLyriconEnabled(on: Boolean) {
        getSharedPreferences("player", Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_LYRICON, on).apply()
        lyriconBridge.applyEnabled(on)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 提前前台化：闹钟触发冷启动时立即进入前台，避免后台调度节流导致播放卡顿
        showForeground()
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlay()
            ACTION_PREV -> playPrev()
            ACTION_NEXT -> playNext()
            ACTION_TOGGLE_LYRICS -> toggleDesktopLyrics()
            ACTION_TOGGLE_CHANNEL_FLIP -> toggleChannelFlip()
            ACTION_ALARM_PLAY -> {
                android.util.Log.d("ShiYinAlarm", "onStartCommand: ACTION_ALARM_PLAY")
                playLast()
                handleAlarmAfterPlay()
            }
        }
        // 服务每次启动（含后台重建）时恢复桌面歌词开关状态
        if (isDesktopLyricsOn()) setDesktopLyrics(true)
        return START_NOT_STICKY
    }

    // ---------- 定时开始播放：仅一次 / 每天 ----------

    /** 闹钟触发后的后续处理：每天 → 重设明天同一时间；仅播放一次 → 取消闹钟。 */
    private fun handleAlarmAfterPlay() {
        val p = getSharedPreferences("player", Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_ALARM_ONCE, false)) {
            // 仅播放一次：取消闹钟并关闭开关
            p.edit().putBoolean(KEY_ALARM_ON, false).apply()
            val pi = PendingIntent.getService(
                this, 100,
                Intent(this, MediaPlaybackService::class.java)
                    .setAction(ACTION_ALARM_PLAY),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi)
        } else {
            // 每天：重设明天同一时间（PendingIntent 同 requestCode 100，覆盖旧闹钟）
            val hour = p.getInt(KEY_ALARM_HOUR, 7)
            val minute = p.getInt(KEY_ALARM_MINUTE, 0)
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, hour)
                set(java.util.Calendar.MINUTE, minute)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) {
                    add(java.util.Calendar.DAY_OF_YEAR, 1)
                }
            }
            val pi = PendingIntent.getService(
                this, 100,
                Intent(this, MediaPlaybackService::class.java)
                    .setAction(ACTION_ALARM_PLAY),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val showPi = PendingIntent.getActivity(
                this, 101,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .setAlarmClock(AlarmManager.AlarmClockInfo(cal.timeInMillis, showPi), pi)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        ++lyricTicket
        lyricWorker.shutdownNow()
        lyriconBridge.destroy()
        savePosition()
        handler.removeCallbacks(progressRunnable)
        desktopLyrics?.hide()
        abandonFocus()
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Exception) {
        }
        // 3.1.1：注销路由监听（不注销的话，服务反复重建会累积多个回调，
        // 每次插拔都触发 N 次暂停判断）
        try {
            audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {
        }
        releasePlayer()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    // ---------- 对外 API（通过 Binder） ----------

    inner class PlaybackBinder : android.os.Binder() {
        fun service(): MediaPlaybackService = this@MediaPlaybackService
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    fun startPlaylist(
        songs: List<Song>,
        index: Int,
        lyricMap: Map<String, LyricRef>,
        resumeMs: Int = 0,
        forcePlay: Boolean = false
    ) {
        if (index !in songs.indices) return
        savePosition() // 切歌单/列表点击前保存当前歌位置
        if (this.songs !== songs) this.songs = java.util.Collections.unmodifiableList(ArrayList(songs))
        this.index = index
        this.lyricMap = lyricMap
        this.pendingResumeMs = resumeMs
        this.forcePlayAfterSeek = forcePlay
        playFailedUris.clear() // 换列表：之前的失败记录作废
        deviceErrorRetriedUri = null
        PlaybackLog.log(
            "startPlaylist size=${songs.size} index=$index resume=$resumeMs " +
                "uri=${songs.getOrNull(index)?.uri?.lastPathSegment}"
        )
        playCurrent()
    }

    /**
     * 播放失败统一处理（onError 与 play() 异常共用）：
     * 记下失败的歌并自动切下一首；整轮全失败过才停下并清空状态，防无限切歌。
     */
    private fun handlePlaybackError() {
        currentSong()?.uri?.toString()?.let { playFailedUris.add(it) }
        if (songs.size > 1 && playFailedUris.size < songs.size) {
            PlaybackLog.log("error -> skip next (failed ${playFailedUris.size}/${songs.size})")
            playNext()
        } else {
            PlaybackLog.log("error -> STOP (whole list failed, ${playFailedUris.size}/${songs.size})")
            playFailedUris.clear()
            ++lyricTicket
            loadingLyrics = false
            lyricLines = emptyList()
            lyricName = null
            lyricPage = null
            lyricTrans = emptyMap()
            invalidateSessionLyric()
            listener?.onSongChanged(null, emptyList(), null)
        }
    }

    fun currentIndex(): Int = index

    /** 服务只替换快照，浏览列表的排序和增删不会改动正在播放的队列。 */
    fun queueSnapshot(): List<Song> = songs

    /** 点击可能来自重绑前的旧行。只在该位置仍是同一首时播放，使用服务最新的标签。 */
    fun playQueueItem(position: Int, expectedUri: Uri): Song? {
        val song = songs.getOrNull(position) ?: return null
        if (song.uri != expectedUri) return null
        startPlaylist(songs, position, lyricMap)
        return song
    }

    /** 当前引擎是否正在出声（两引擎通用）。 */
    private fun engineIsPlaying(): Boolean = try {
        if (engineShouldUseExo()) exoPlayer?.isPlaying == true else mediaPlayer?.isPlaying == true
    } catch (e: Exception) {
        false
    }

    /** 当前引擎的播放位置（毫秒）。 */
    private fun enginePosition(): Int = engineRawPosition()

    /**
     * 引擎**真实**位置，不做任何修正。
     *
     * 与 [enginePosition] 分开是因为：seek 期间对外要报目标值（否则歌词高亮被弹回），
     * 但判断「有没有跳到位」又必须看真实位置。
     */
    private fun engineRawPosition(): Int = try {
        if (engineShouldUseExo()) (exoPlayer?.currentPosition ?: 0L).toInt()
        else mediaPlayer?.currentPosition ?: 0
    } catch (e: Exception) {
        0
    }

    /**
     * 当前对外报告的位置（3.0.8）。
     *
     * seek 进行中且引擎还没到位时返回目标值，落定/超时后返回真实位置。
     * 规则全部在 [SeekPrecisionRules.reportPosition] 里，这里只负责取数。
     */
    private fun reportedPosition(): Int {
        if (seekLockTargetMs < 0) return engineRawPosition()
        val elapsed = android.os.SystemClock.elapsedRealtime() - seekLockAtMs
        val reported = SeekPrecisionRules.reportPosition(
            seekLockTargetMs, engineRawPosition(), elapsed
        )
        // 落定或超时：解除锁定，之后完全交还给引擎
        if (reported != seekLockTargetMs) seekLockTargetMs = -1
        return reported
    }

    /** 当前引擎的音频会话 id（均衡器挂载用；未初始化返回 null）。 */
    private fun engineAudioSessionId(): Int? = try {
        if (engineShouldUseExo()) exoPlayer?.audioSessionId else mediaPlayer?.audioSessionId
    } catch (e: Exception) {
        null
    }

    fun togglePlay() {
        if (engineIsPlaying()) pause() else play()
    }

    fun playPrev() {
        if (songs.isEmpty()) return
        savePosition() // 切歌前保存当前歌位置（播放中 9 秒内切换也能记住）
        index = when (getPlayMode()) {
            MODE_SHUFFLE -> randomIndex()
            else -> (index - 1 + songs.size) % songs.size
        }
        playCurrent()
    }

    fun playNext() {
        if (songs.isEmpty()) return
        savePosition() // 切歌前保存当前歌位置（播放中 9 秒内切换也能记住）
        index = when (getPlayMode()) {
            MODE_SHUFFLE -> randomIndex()
            else -> (index + 1) % songs.size
        }
        playCurrent()
    }

    /** 随机选一首（避免与当前相同）。 */
    private fun randomIndex(): Int {
        if (songs.size <= 1) return index
        var r = index
        while (r == index) r = kotlin.random.Random.nextInt(songs.size)
        return r
    }

    /**
     * 播放模式：0 顺序 / 1 随机 / 2 单曲循环 / 3 顺序播放播完停止 / 4 单曲播放播完停止。
     */
    fun getPlayMode(): Int =
        getSharedPreferences("player", Context.MODE_PRIVATE).getInt(KEY_PLAY_MODE, MODE_SEQUENCE)

    /**
     * 点击循环切换模式，返回新模式。
     *
     * ⚠️ 取模必须走 [PlayModeRules.nextPlayMode]（它依赖 `MODE_COUNT`），**不能写死数字**：
     * 3.1.2 加第五种模式时如果还在用 `% 4`，新模式永远切不到 ——
     * 表现成「新功能没做」，而且不报错、极难发现。抽成纯函数是为了单测能钉死它。
     */
    fun cyclePlayMode(): Int {
        val next = PlayModeRules.nextPlayMode(getPlayMode())
        getSharedPreferences("player", Context.MODE_PRIVATE)
            .edit().putInt(KEY_PLAY_MODE, next).apply()
        return next
    }

    /**
     * 跳到指定毫秒（3.0.8 起改为**精确** seek）。
     *
     * ⚠️ 为什么参数要变成 `SEEK_CLOSEST`：`MediaPlayer.seekTo(int)` 等
     * `SEEK_PREVIOUS_SYNC`，一律跳到目标**之前**的最近同步帧，不是目标位置。
     * MP3 一帧 26ms 时误差不明显，但 VBR 文件缺 Xing 头时系统按 CBR 外推时间戳，
     * 能偏几百毫秒 —— 粉丝反馈「只有部分音频」不准正是这个原因
     * （他用 iQOO 自带的播放器也一样不准，说明是引擎行为，不是歌词文件）。
     *
     * @param ms 目标毫秒
     * @param precise true = 精确到最近帧（点歌词跳转用）；false = 旧的同步帧语义
     */
    fun seekTo(ms: Int, precise: Boolean = true) {
        if (!isPrepared) return
        val target = ms.coerceIn(0, if (durationMs > 0) durationMs else Int.MAX_VALUE)
        try {
            if (engineShouldUseExo()) {
                exoPlayer?.seekTo(target.toLong())
            } else {
                val mp = mediaPlayer ?: return
                mp.seekTo(target.toLong(), SeekPrecisionRules.mediaPlayerMode(precise))
            }
            // 锁定对外报告的位置：seek 是异步的，若不锁，300ms 后的进度轮询
            // 会读到旧位置，把刚点高的歌词行弹回去（见 SeekPrecisionRules 注释）
            seekLockTargetMs = target
            seekLockAtMs = android.os.SystemClock.elapsedRealtime()
            // 刷新会话 position，通知进度与播放器同步（否则暂停时 seek 后通知停在旧位置）
            updateMediaSession(isPlaying())
        } catch (e: Exception) {
            seekLockTargetMs = -1
        }
    }

    /** 跳到指定毫秒，若当前暂停则同时开始播放（歌词点击跳转用）。 */
    fun seekToAndPlay(ms: Int) {
        seekTo(ms)
        if (!isPlaying()) play()
    }

    /** 视频页：绑定画面 surface；传 null 表示脱离画面（setSurface(null) 后继续纯音频播放）。 */
    fun attachVideoSurface(surface: android.view.Surface?) {
        attachedVideoSurface = surface
        try {
            if (useExo) {
                // Exo 接受 null 表示脱离画面
                exoPlayer?.setVideoSurface(surface)
                PlaybackLog.log("video attach(exo): ${if (surface != null) "bind" else "detach"}")
            } else {
                val mp = mediaPlayer
                if (mp == null) {
                    // 播放器尚未创建（切歌瞬间/重建中）：只记下 surface，等 startMp 里补绑。
                    // 原实现这里直接 return，虽同样不崩，但**日志里看不到**，
                    // 真出全黑时无从判断是「没绑」还是「绑了没输出」（2.13 补日志）
                    PlaybackLog.log(
                        "video attach: player not ready, deferred (surface=${surface != null})"
                    )
                    return
                }
                if (surface != null) {
                    // 先清空再重设：强制重建渲染通道让画面输出。
                    // 注意：不在此处 pause/seek（seek 在部分设备会卡住解码器导致进度冻结），
                    // 播放/暂停一律走 Service 的 play()/pause() 保持状态一致。
                    mp.setSurface(null)
                    mp.setSurface(surface)
                    PlaybackLog.log("video attach: rebind surface ok")
                } else {
                    mp.setSurface(null)
                    PlaybackLog.log("video attach: detach ok")
                }
            }
        } catch (e: Exception) {
            PlaybackLog.log("video attach FAILED: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** 播放速度（倍速用；1f 正常）。切歌/换播放器时重置为 1f。 */
    fun setSpeed(speed: Float) {
        this.speed = speed
        try {
            if (speed >= 0.5f && speed <= 16f) {
                if (engineShouldUseExo()) {
                    exoPlayer?.setPlaybackSpeed(speed)
                } else {
                    val mp = mediaPlayer ?: return
                    mp.playbackParams = android.media.PlaybackParams().setSpeed(speed)
                }
            }
        } catch (e: Exception) {
        }
    }

    fun currentSpeed(): Float = speed

    fun currentPosition(): Int = reportedPosition()

    fun currentDuration(): Int = durationMs

    /** 当前视频解码尺寸（0,0 表示未知/音频）。 */
    fun currentVideoSize(): Pair<Int, Int> = videoWidth to videoHeight

    /** 定时开始播放：恢复上次播放的歌曲与进度；无记录时兜底播放第一个歌单。 */
    private fun playLast() {
        android.util.Log.d(
            "ShiYinAlarm",
            "playLast: lastUri=${statePrefs.getString(KEY_LAST_URI, null)}"
        )
        val lastUri = statePrefs.getString(KEY_LAST_URI, null)
        if (!lastUri.isNullOrEmpty()) {
            try {
                val uri = android.net.Uri.parse(lastUri)
                val pos = statePrefs.getInt(KEY_LAST_POS, 0)
                // 优先从库缓存取完整歌曲信息（tag 标题/艺术家/文件夹），
                // 避免状态栏歌词显示文件名、艺术家为空
                val lib = LibraryCache.load(this)
                val cached = lib?.allSongs?.firstOrNull { it.uri.toString() == lastUri }
                if (cached != null) {
                    android.util.Log.d("ShiYinAlarm", "playLast: restore cached uri=$lastUri pos=$pos")
                    startPlaylist(
                        listOf(cached), 0, lib?.lyrics ?: emptyMap(), pos, forcePlay = true
                    )
                } else {
                    // 文件不在库中（被移走/未扫描）：回退文件名（去扩展名）+ 文件夹兜底艺术家
                    val title = queryDisplayName(uri)
                        ?.substringBeforeLast(".")
                        ?.takeIf { it.isNotBlank() } ?: "音乐"
                    val folder = queryFolder(uri)
                    android.util.Log.d("ShiYinAlarm", "playLast: restore raw uri=$lastUri pos=$pos")
                    startPlaylist(
                        listOf(Song(title, uri, folder, artist = folder)),
                        0, emptyMap(), pos, forcePlay = true
                    )
                }
                return
            } catch (e: Exception) {
                android.util.Log.d("ShiYinAlarm", "playLast: restore failed ${e.message}")
            }
        }
        // 兜底：播放第一个歌单（连续播放），保证到点一定有声音
        try {
            val lib = LibraryCache.load(this) ?: return
            val pl = lib.playlists.firstOrNull() ?: return
            android.util.Log.d("ShiYinAlarm", "playLast: fallback playlist=${pl.name} songs=${pl.songs.size}")
            startPlaylist(pl.songs, 0, lib.lyrics, 0, forcePlay = true)
        } catch (e: Exception) {
            android.util.Log.d("ShiYinAlarm", "playLast: fallback failed ${e.message}")
        }
    }

    private fun queryDisplayName(uri: android.net.Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            } else null
        }
    } catch (e: Exception) {
        null
    }

    private fun queryFolder(uri: android.net.Uri): String = try {
        val path = uri.lastPathSegment ?: ""
        val parts = path.split("/").filter { it.isNotEmpty() }
        parts.getOrNull(parts.size - 2) ?: ""
    } catch (e: Exception) {
        ""
    }

    /** 持久化当前歌曲与进度，供下次启动断点续播。 */
    private fun savePosition() {
        if (!isPrepared) return
        val song = currentSong() ?: return
        val pos = enginePosition()
        statePrefs.edit()
            .putString(KEY_LAST_URI, song.uri.toString())
            .putInt(KEY_LAST_POS, pos)
            .apply()
        // 每首歌独立进度（设置开启时）：记录 + 持久化
        if (perSongEnabled()) {
            loadPerSongPositions()
            perSongPositions[song.uri.toString()] = pos
            persistPerSongPositions()
        }
    }

    // ---------- 每首歌独立进度记忆（默认关闭，设置开启）----------

    private fun perSongEnabled(): Boolean =
        getSharedPreferences("player", Context.MODE_PRIVATE).getBoolean(KEY_PER_SONG, false)

    private fun perSongFile(): File = File(filesDir, "per_song_pos.json")

    private fun loadPerSongPositions() {
        if (perSongLoaded) return
        perSongLoaded = true
        if (!perSongEnabled()) return
        try {
            val f = perSongFile()
            if (f.exists() && f.length() > 0) {
                val jo = org.json.JSONObject(f.readText())
                val it = jo.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    perSongPositions[k] = jo.optInt(k, 0)
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun persistPerSongPositions() {
        if (!perSongEnabled()) return
        try {
            val jo = org.json.JSONObject()
            for ((k, v) in perSongPositions) jo.put(k, v)
            perSongFile().writeText(jo.toString())
        } catch (e: Exception) {
        }
    }

    /** 该歌的记忆进度（未开启/无记录返回 0）。 */
    private fun perSongPos(song: Song?): Int {
        if (song == null || !perSongEnabled()) return 0
        loadPerSongPositions()
        return perSongPositions[song.uri.toString()] ?: 0
    }

    /** 定时关闭：minutes 分钟后自动暂停；minutes <= 0 表示取消。 */
    fun setSleepTimer(minutes: Int) {
        cancelSleepTimer()
        if (minutes <= 0) return
        sleepRunnable = Runnable {
            sleepRunnable = null
            pause()
        }
        handler.postDelayed(sleepRunnable!!, minutes * 60_000L)
    }

    fun cancelSleepTimer() {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        sleepRunnable = null
    }

    /** 让新绑定的客户端立即拿到当前完整状态。 */
    fun pushState() {
        listener?.onQueueChanged()
        listener?.onSongChanged(currentSong(), lyricLines, lyricName)
        if (isPrepared) {
            // 3.0.8：与进度轮询保持一致，seek 期间也报目标值
            val pos = reportedPosition()
            listener?.onProgress(pos, durationMs, lyricIndexAt(pos))
        }
        listener?.onPlayStateChanged(isPlaying())
    }

    // ---------- 播放 ----------

    private fun currentSong(): Song? = songs.getOrNull(index)

    /** 外部（播放页红心等）获取 Service 当前歌曲，不依赖 Activity 队列。 */
    fun currentSongSafe(): Song? = currentSong()

    /** 用户打开均衡器面板时调用：确保 EQ 已挂载到当前播放器（即便未保存配置）。 */
    fun ensureEqAttached() {
        val sid = engineAudioSessionId() ?: return
        if (sid == 0) return
        try {
            if (!AudioFxManager.isAttached) {
                if (AudioFxManager.attach(sid)) {
                    AudioFxManager.restoreSaved(this)
                }
            }
        } catch (_: Exception) {
        }
    }

    /** 供 Activity / 通知按钮调用：切换左右声道反转（3.0.3）。 */
    fun toggleChannelFlipSafe() {
        toggleChannelFlip()
    }

    /**
     * 一键切换左右声道（3.0.3）。
     *
     * 为什么切换时要重建播放器：MediaPlayer 做不到声道交换，只能用 ExoPlayer 的
     * `AudioProcessor`（见 [ChannelFlipProcessor]）。所以开关一改就必须换引擎，
     * 而换引擎无法「就地改」，只能重建 —— 这里**保住播放进度与播放状态**，
     * 让用户感觉只是顿了一下（弱志 2026-10-27 选择：默认仍走 MediaPlayer，
     * 只在开启声道反转时才切 ExoPlayer）。
     */
    private fun toggleChannelFlip() {
        val on = !isChannelFlipPrefOn()
        val pos = enginePosition()
        val wasPlaying = isPlaying()
        val wasPrepared = isPrepared
        getSharedPreferences("player", Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_CHANNEL_FLIP, on).apply()
        channelFlipOn = on
        PlaybackLog.log("channel flip -> $on pos=$pos playing=$wasPlaying (engine rebuild)")
        if (wasPrepared) {
            // 重建时带上进度与播放状态，handlePreparedResume 会还原。
            // ⚠️ pos 可能是 0（刚开播就切换）：handlePreparedResume 里 resume<=0 会走
            // 「else -> play()」分支，把**原本暂停**的播放意外启动。故暂停态时取 1ms，
            // 让它走「恢复到该位置并保持暂停」那条路（1ms 用户感知不到）。
            pendingResumeMs = if (wasPlaying) pos else pos.coerceAtLeast(1)
            forcePlayAfterSeek = wasPlaying
            playCurrent()
        } else {
            showForeground()
        }
        listener?.onChannelFlipChanged(on)
        handler.post {
            android.widget.Toast.makeText(
                this,
                getString(
                    if (on) R.string.channel_flip_toast_on else R.string.channel_flip_toast_off
                ),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** 给 ExoPlayer 装渲染器工厂；[flip] 为真时在音频链上挂声道交换处理器。 */
    private fun buildRenderersFactory(flip: Boolean): androidx.media3.exoplayer.RenderersFactory =
        object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                val b = androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                if (flip) {
                    b.setAudioProcessors(arrayOf(ChannelFlipProcessor()))
                }
                return b.build()
            }
        }

    /** 该用 ExoPlayer 吗：-19 兜底已启用，或用户开了声道反转（3.0.3）。 */
    private fun engineShouldUseExo(): Boolean =
        useExo || channelFlipOn || isChannelFlipPrefOn()

    private fun isChannelFlipPrefOn(): Boolean =
        getSharedPreferences("player", Context.MODE_PRIVATE).getBoolean(KEY_CHANNEL_FLIP, false)

    private fun playCurrent() {
        val song = currentSong() ?: return
        releasePlayer()
        speed = 1f // 切歌/换播放器后倍速重置
        // 视频尺寸清零（2.13）：videoWidth/Height 是「上一首」解出的值，切歌后必须清掉。
        // 否则新歌 onPrepared 之前若界面读 currentVideoSize() 会拿到旧值（可能 0x0 或别的比例），
        // 用它 fit 画面就把新视频按上一首的比例压成一条窄带 / 显示成上一首的样子。
        videoWidth = 0
        videoHeight = 0
        PlaybackLog.log(
            "playCurrent #$index engine=${if (engineShouldUseExo()) "exo" else "media"} flip=$channelFlipOn ${song.uri.lastPathSegment}"
        )

        lyricLines = emptyList()
        lyricName = null
        lyricTrans = emptyMap()
        lyricPage = null
        invalidateSessionLyric()
        requestLyrics(song)
        lyriconBridge.syncSong(song, lyricLines, lyricTrans, 0)
        desktopLyrics?.updateLyrics(lyricLines, lyricTrans, 0)
        loadNotificationArtwork(song)
        listener?.onQueueChanged()
        listener?.onSongChanged(song, lyricLines, lyricName)

        if (engineShouldUseExo()) startExo(song) else startMp(song)
    }

    /** MediaPlayer 主引擎：所有正常机型的默认路径，行为与历史版本一致。 */
    private fun startMp(song: Song) {
        val mp = MediaPlayer()
        try {
            // 显式声明音频用途：部分 Android 16 机型不设 Attributes 时 AudioTrack 打不开
            try {
                mp.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
            } catch (_: Exception) {
            }
            mp.setDataSource(this, song.uri)
            // 视频页打开中：新播放器重新绑定画面（否则循环/切歌后画面不动）
            attachedVideoSurface?.let { surf ->
                try {
                    mp.setSurface(surf)
                    // 2.13：视频诊断日志接入 PlaybackLog（原先只走 android.util.Log.d，
                    // 粉丝从「导出运行日志」里看不到任何视频记录，无法定位问题）
                    PlaybackLog.log("video playCurrent: rebind surface")
                } catch (e: Exception) {
                    PlaybackLog.log("video playCurrent rebind FAILED: ${e.message}")
                }
            }
            if (attachedVideoSurface == null) {
                PlaybackLog.log("video playCurrent: no surface attached")
            }
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setOnPreparedListener { player ->
                isPrepared = true
                // 注意：prepare 成功不代表能播放（部分机型 start 后解码才报错，
                // 如 OriginOS 6 反馈），失败计数不在清零——由稳定播放 3 秒后清零
                // fMP4（m4s）duration 可能为 -1/0，兜底为 0（界面显示未知时长）
                durationMs = player.duration.coerceAtLeast(0)
                PlaybackLog.log("onPrepared dur=$durationMs uri=${currentSong()?.uri?.lastPathSegment}")
                lyriconBridge.syncSong(currentSong(), lyricLines, lyricTrans, durationMs)
                handlePreparedResume()
            }
            mp.setOnVideoSizeChangedListener { _, w, h ->
                PlaybackLog.log("video size changed: ${w}x$h")
                if (w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                    onVideoSizeChanged?.invoke(w, h)
                }
            }
            mp.setOnCompletionListener {
                // 3.1.2：播完的统一处理抽到 onTrackCompleted —— 此前 MediaPlayer 与 ExoPlayer
                // 各写了一份 when(getPlayMode())，Exo 那份漏了 MODE_SEQUENCE_STOP，
                // 于是「顺序播放（播完停止）」在 Exo 引擎下根本不生效（.else -> playNext()）。
                // 两份实现必然再次走样，所以只留一份。
                onTrackCompleted {
                    // 单曲循环不重建播放器，强制重设 surface 触发画面刷新（部分设备 seek 后无新帧）
                    seekTo(0)
                    attachedVideoSurface?.let { surf ->
                        try {
                            mp.setSurface(null)
                            mp.setSurface(surf)
                        } catch (e: Exception) {
                        }
                    }
                    play()
                }
            }
            mp.setOnErrorListener { p, what, extra ->
                // 迟到的旧播放器错误：playCurrent 已换新播放器，若不拦会连环切歌
                if (p !== mediaPlayer) {
                    android.util.Log.w("ShiYinPlay", "onError from stale player: what=$what extra=$extra")
                    PlaybackLog.log("onError STALE player what=$what extra=$extra (ignored)")
                    return@setOnErrorListener true
                }
                android.util.Log.w(
                    "ShiYinPlay",
                    "onError what=$what extra=$extra failed=${playFailedUris.size + 1}/${songs.size}"
                )
                PlaybackLog.log(
                    "onError what=$what extra=$extra song=${currentSong()?.uri?.lastPathSegment} " +
                        "failed=${playFailedUris.size + 1}/${songs.size}"
                )
                // -19 = ENODEV：音频输出设备打开失败（Android 16 部分机型实测，如 vivo
                // V2324HA 全列表必现）。嫌疑：挂在会话上的均衡器 effect 或瞬时设备状态。
                // 自愈：卸掉均衡器（本会话不再自动挂载）+ 250ms 后重建同一首重试一次，
                // 不计失败；同曲只自愈一次，再失败走正常失败流程
                val curUri = currentSong()?.uri?.toString()
                if (extra == -19 && curUri != null && deviceErrorRetriedUri != curUri) {
                    deviceErrorRetriedUri = curUri
                    if (AudioFxManager.isAttached) {
                        AudioFxManager.release()
                        fxSuppressedByDeviceError = true
                        PlaybackLog.log("ENODEV(-19): detached equalizer")
                    }
                    PlaybackLog.log("ENODEV(-19): retry same song once in 250ms")
                    releasePlayer()
                    val cur = index
                    handler.postDelayed({
                        if (index == cur && mediaPlayer == null && exoPlayer == null) playCurrent()
                    }, 250)
                    return@setOnErrorListener true
                }
                // 自愈重试后仍 -19：MediaPlayer 在该机型上无法出声（Android 16 实测），
                // 整个会话切到 ExoPlayer 兜底引擎，立即重试当前歌（不计失败）
                if (extra == -19 && !useExo) {
                    useExo = true
                    deviceErrorRetriedUri = null
                    PlaybackLog.log("ENODEV(-19) persists -> switch to ExoPlayer engine")
                    releasePlayer()
                    val cur = index
                    handler.postDelayed({
                        if (index == cur && mediaPlayer == null && exoPlayer == null) playCurrent()
                    }, 250)
                    return@setOnErrorListener true
                }
                // 播放失败（fMP4 无 moov 等异常文件）：自动切下一首，避免卡死在无声文件。
                // 按「失败过的歌」计数而非连续计数（1.32 修复 OriginOS 无限切歌）：
                // 部分机型 prepare 成功但 start 后解码立即报错，旧逻辑在 onPrepared 清零
                // 导致熔断永远不触发；现在整轮列表全失败过才停。
                handlePlaybackError()
                true
            }
            mp.prepareAsync()
            mediaPlayer = mp
            // 挂载均衡器（每次新建播放器都需重新挂载）并恢复上次曲线。
            // 仅当用户配置过均衡器才 attach，否则全 0 的 audiofx.Equalizer 也会挂在 DAC
            // 链路上，部分 DAC 机型低音量时引入可闻杂音。
            // 因 -19 卸载过则本会话不再挂（fxSuppressedByDeviceError），防每首都失败一轮
            try {
                if (AudioFxManager.hasConfig(this) && !fxSuppressedByDeviceError) {
                    if (AudioFxManager.attach(mp.audioSessionId)) {
                        AudioFxManager.restoreSaved(this)
                    }
                }
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            // setDataSource / prepare 阶段就失败：文件本身读不了，交给熔断逻辑。
            // post 到队列异步处理：整列表都坏时避免 playCurrent 同步递归栈溢出
            android.util.Log.e("ShiYinPlay", "prepare failed: ${e.message}")
            PlaybackLog.log(
                "prepare THREW: ${e.javaClass.simpleName}: ${e.message} song=${song.uri.lastPathSegment}"
            )
            try {
                mp.release()
            } catch (_: Exception) {
            }
            mediaPlayer = null
            // 校验「失败的还是当前歌」：若用户已点了别的歌，这条过期失败直接作废
            val failedUri = song.uri.toString()
            handler.post {
                if (currentSong()?.uri?.toString() == failedUri) handlePlaybackError()
            }
        }
    }

    /** ExoPlayer 兜底引擎（Media3）：MediaPlayer 出声即 -19 的机型上自动启用。 */
    private fun startExo(song: Song) {
        // 3.0.3：必须读 prefs 而不是只看字段 —— 服务重启后字段是 false，
        // 而 prefs 可能还是「开启声道反转」，那样会走 ExoPlayer 却不装处理器（开关失效）。
        channelFlipOn = isChannelFlipPrefOn()
        val p = try {
            androidx.media3.exoplayer.ExoPlayer.Builder(this)
                .setRenderersFactory(buildRenderersFactory(channelFlipOn))
                .build()
        } catch (e: Exception) {
            PlaybackLog.log("exo build THREW: ${e.javaClass.simpleName}: ${e.message}")
            val failedUri = song.uri.toString()
            handler.post {
                if (currentSong()?.uri?.toString() == failedUri) handlePlaybackError()
            }
            return
        }
        exoPlayer = p
        try {
            // handleAudioFocus=false：焦点由 Service 的 requestFocus 统一管理
            p.setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                false
            )
        } catch (_: Exception) {
        }
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (p !== exoPlayer) return // 迟到的旧引擎事件，忽略
                when (state) {
                    androidx.media3.common.Player.STATE_READY -> {
                        if (isPrepared) return // READY 只处理一次（seek 不触发新 READY）
                        isPrepared = true
                        // fMP4 时长 -1/0 兜底为 0（Exo duration 为 Long，TIME_UNSET 为极大负数）
                        durationMs = p.duration.coerceAtLeast(0L).toInt()
                        PlaybackLog.log(
                            "exo READY dur=$durationMs uri=${currentSong()?.uri?.lastPathSegment}"
                        )
                        lyriconBridge.syncSong(currentSong(), lyricLines, lyricTrans, durationMs)
                        handlePreparedResume()
                    }
                    androidx.media3.common.Player.STATE_ENDED -> {
                        PlaybackLog.log("exo ENDED song=${currentSong()?.uri?.lastPathSegment}")
                        // 3.1.2：改走共享的 onTrackCompleted，与 MediaPlayer 用同一份逻辑。
                        // 原来这里自己写了一个 when，**缺 MODE_SEQUENCE_STOP 分支**，
                        // 落到 else -> playNext()，所以那条模式在 Exo 引擎下形同虚设。
                        onTrackCompleted {
                            seekTo(0)
                            play()
                        }
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (p !== exoPlayer) return
                PlaybackLog.log(
                    "exo error ${error.errorCodeName} song=${currentSong()?.uri?.lastPathSegment}"
                )
                handlePlaybackError()
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    onVideoSizeChanged?.invoke(videoSize.width, videoSize.height)
                }
            }
        })
        // 视频页打开中：新引擎重新绑定画面
        attachedVideoSurface?.let { surf ->
            try {
                p.setVideoSurface(surf)
            } catch (e: Exception) {
                PlaybackLog.log("exo surface rebind failed: ${e.message}")
            }
        }
        p.setMediaItem(androidx.media3.common.MediaItem.fromUri(song.uri))
        p.prepare()
        // 挂载均衡器（因 -19 卸载过则本会话不再挂）
        try {
            if (AudioFxManager.hasConfig(this) && !fxSuppressedByDeviceError) {
                val sid = p.audioSessionId
                if (sid != 0 && AudioFxManager.attach(sid)) {
                    AudioFxManager.restoreSaved(this)
                }
            }
        } catch (_: Exception) {
        }
    }

    /** 引擎就绪（MediaPlayer onPrepared / Exo STATE_READY）共用的断点恢复逻辑。 */
    private fun handlePreparedResume() {
        var resume = pendingResumeMs
        pendingResumeMs = 0
        // 每首歌独立进度：调用方没指定位置时，用该歌自己的记录（接近结尾不恢复）
        var fromPerSong = false
        if (resume <= 0) {
            val saved = perSongPos(currentSong())
            if (saved > 0 && durationMs > 5000 && saved < durationMs - 5000) {
                resume = saved
                fromPerSong = true
            }
        }
        if (resume > 0 && resume < durationMs) {
            seekTo(resume)
            if (forcePlayAfterSeek) {
                // 定时开始播放（闹钟）：恢复进度后直接响，不等用户点播放
                forcePlayAfterSeek = false
                play()
            } else if (fromPerSong) {
                // 每首歌进度记忆：切回时直接继续播放（不是断点续播的"恢复后暂停"），
                // 走 play() 才能重启 progressRunnable 刷新时长/进度 UI
                play()
            } else {
                updateAll(false)
            }
        } else {
            forcePlayAfterSeek = false
            play()
        }
    }

    private fun play() {
        if (!isPrepared) {
            PlaybackLog.log("play: not prepared, ignored")
            return
        }
        if (!requestFocus()) {
            android.util.Log.d("ShiYinAlarm", "play: audio focus denied")
            PlaybackLog.log("play: audio focus DENIED")
            return
        }
        try {
            if (durationMs > 0 && enginePosition() >= durationMs) {
                seekTo(0)
            }
            if (engineShouldUseExo()) {
                exoPlayer?.play()
            } else {
                mediaPlayer?.start()
            }
        } catch (e: Exception) {
            // 播放器已进 Error 状态（旧版本在这里直接抛 IllegalStateException 闪退）：
            // 走与 onError 相同的自动切歌，而不是崩溃（1.32 修复 OriginOS 闪退反馈）
            android.util.Log.e("ShiYinPlay", "play() failed: ${e.message}")
            PlaybackLog.log("play() THREW: ${e.javaClass.simpleName}: ${e.message}")
            handlePlaybackError()
            return
        }
        // 真正播响了：失败记录不清空（等稳定播放 3 秒后在进度循环里清，
        // 否则 start 后立刻到达的 onError 会被清空的记录绕过熔断）
        android.util.Log.d("ShiYinAlarm", "play: started")
        PlaybackLog.log("play: started OK (${if (engineShouldUseExo()) "exo" else "media"})")
        lyriconBridge.syncPlaybackState(true)
        updateAll(true)
    }

    /**
     * 一曲播完后的统一处理（3.1.2）。
     *
     * ## 为什么必须只有一份
     *
     * 此前 MediaPlayer 的 `onCompletion` 和 ExoPlayer 的 `STATE_ENDED` 各写了一个
     * `when (getPlayMode())`。Exo 那份**漏了 MODE_SEQUENCE_STOP 分支**，
     * 直接落到 `else -> playNext()` —— 于是「顺序播放（播完停止）」在 Exo 引擎下
     * 完全失效（Exo 在 -19 兜底或开了声道反转时启用）。两份实现必然会再次走样，
     * 所以收敛成这一个函数，两个引擎都调它。
     *
     * @param repeatOne 单曲循环时如何重播当前曲。两个引擎的重播方式不同：
     *   MediaPlayer 需要重设 surface 才能刷出画面（部分设备 seek 后无新帧）。
     */
    private fun onTrackCompleted(repeatOne: () -> Unit) {
        // 听完了：清除该歌的独立进度记录（下次从头播）
        if (perSongEnabled()) {
            loadPerSongPositions()
            currentSong()?.let { perSongPositions.remove(it.uri.toString()) }
            persistPerSongPositions()
        }
        when (getPlayMode()) {
            MODE_REPEAT_ONE -> repeatOne()

            MODE_SHUFFLE -> {
                if (songs.size > 1) {
                    index = randomIndex()
                    playCurrent()
                }
            }

            MODE_SINGLE_STOP -> {
                // 3.1.2：只播这一首，播完就停（音声类需求）
                pause()
                PlaybackLog.log("single stop: paused after current song")
            }

            MODE_SEQUENCE_STOP -> {
                if (index < songs.lastIndex) {
                    index++
                    playCurrent()
                } else {
                    pause()
                    PlaybackLog.log("sequence stop: reached playlist end")
                }
            }

            else -> playNext()
        }
    }

    private fun pause() {
        savePosition()
        cancelSleepTimer()
        try {
            if (engineShouldUseExo()) exoPlayer?.pause() else mediaPlayer?.pause()
        } catch (_: Exception) {
            // Error 状态调用 pause 会抛异常，忽略
        }
        abandonFocus()
        lyriconBridge.syncPlaybackState(false)
        updateAll(false)
    }

    private fun isPlaying(): Boolean = engineIsPlaying()

    fun isPlayingSafe(): Boolean = isPlaying()

    private fun updateAll(playing: Boolean) {
        handler.removeCallbacks(progressRunnable)
        if (playing) {
            handler.post(progressRunnable)
        }
        showForeground()
        updateMediaSession(playing)
        listener?.onPlayStateChanged(playing)
    }

    private fun releasePlayer() {
        handler.removeCallbacks(progressRunnable)
        isPrepared = false
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        try {
            exoPlayer?.release()
        } catch (_: Exception) {
        }
        exoPlayer = null
        durationMs = 0
    }

    // ---------- 歌词 ----------

    /** 文件读取只在后台执行。即使连续切到同一首歌，也只接受最后一次请求。 */
    private fun requestLyrics(song: Song, keepOnMiss: Boolean = false) {
        val ticket = ++lyricTicket
        val refs = lyricMap
        loadingLyrics = true
        pendingLyrics?.cancel(false)
        pendingLyrics = lyricWorker.submit {
            if (ticket != lyricTicket) return@submit
            // 文件偏移与本机偏移要取自同一次校准，避免读到写入前后的混合结果。
            val revision = synchronized(LyricFiles.lock) { LyricOffset.fileRevision }
            val source = try {
                parseLyric(song, refs)
            } catch (e: Exception) {
                PlaybackLog.log("lyric read error: " + e.javaClass.simpleName)
                null
            }
            if (ticket != lyricTicket) return@submit
            val raw = source?.first.orEmpty()
            val offset = synchronized(LyricFiles.lock) { LyricOffset.load(this, song.uri.toString()) }
            val lines = if (offset != 0) LyricOffset.applyToLines(raw, offset) else raw
            val page = if (lines.isEmpty()) null else runCatching {
                TranslationVault.open(this, song.uri.toString(), lines)
            }.getOrNull()
            handler.post {
                if (ticket != lyricTicket || currentSong()?.uri != song.uri) return@post
                if (revision != LyricOffset.fileRevision) {
                    requestLyrics(song, keepOnMiss)
                    return@post
                }
                loadingLyrics = false
                if (keepOnMiss && lines.isEmpty() && lyricLines.isNotEmpty()) return@post
                lyricLines = lines
                lyricName = source?.second
                lyricPage = page
                lyricTrans = page?.view().orEmpty()
                invalidateSessionLyric()
                listener?.onSongChanged(song, lines, lyricName)
                lyriconBridge.syncSong(song, lines, lyricTrans, durationMs)
                desktopLyrics?.updateLyrics(lines, lyricTrans, reportedPosition())
                updateMediaSession(isPlaying())
                if (isPrepared) {
                    val pos = reportedPosition()
                    listener?.onProgress(pos, durationMs, lyricIndexAt(pos))
                }
            }
        }
    }

    private fun parseLyric(song: Song, refs: Map<String, LyricRef>): Pair<List<SubtitleLine>, String>? {
        val order = LyricSourceRules.order(
            getSharedPreferences("player", Context.MODE_PRIVATE)
                .getBoolean(LyricSourceRules.KEY_EMBEDDED_FIRST, false)
        )
        for (source in order) {
            val loaded = when (source) {
                LyricSourceRules.Source.EXTERNAL -> loadExternalLyric(song, refs)
                LyricSourceRules.Source.ASR -> loadAsrLyric(song)
                LyricSourceRules.Source.EMBEDDED -> loadEmbeddedLyric(song)
            }
            if (loaded != null) return loaded
        }
        return null
    }

    /**
     * 来源一：外置 `.lrc` / `.vtt`（与播放同一匹配规则）。
     *
     * 读失败（文件被删/无权限/空）返回 null，交给下一个来源 ——
     * 不能因为一个坏文件就整首歌没歌词。
     */
    private fun loadExternalLyric(song: Song, refs: Map<String, LyricRef>): Pair<List<SubtitleLine>, String>? {
        val ref = LibraryScanner.findLyric(song, refs) ?: return null
        return try {
            val bytes = contentResolver.openInputStream(ref.uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) return null
            val parsed = SubtitleParser.parse(decodeText(bytes))
            if (parsed.isEmpty()) null else parsed to ref.displayName
        } catch (e: Exception) {
            // 外部歌词读取失败则交给下一个来源
            null
        }
    }

    /**
     * 来源二：应用内 asr_lrc（歌词识别的兜底保存位置，2.0）。
     *
     * 识别的歌如果没权限写回音乐文件夹，歌词保存在这里，同样参与显示与翻译。
     */
    private fun loadAsrLyric(song: Song): Pair<List<SubtitleLine>, String>? {
        return try {
            val store = LyricStore(this, song.uri, emptyList(), song)
            store.migrateIfNeeded()
            val f = store.files.current
            if (!f.exists()) return null
            val parsed = SubtitleParser.parse(decodeText(f.readBytes()))
            if (parsed.isEmpty()) null else parsed to "识别歌词"
        } catch (e: Exception) {
            // 识别歌词读取失败则交给下一个来源
            null
        }
    }

    /** 来源三：内嵌歌词（USLT / SYLT，含 3.1.5 新增的 v2.2 与 LRC-in-USLT）。 */
    private fun loadEmbeddedLyric(song: Song): Pair<List<SubtitleLine>, String>? {
        val embedded = try {
            Id3LyricsParser.parse(this, song.uri)
        } catch (e: Exception) {
            null
        }
        if (embedded == null || embedded.isEmpty()) return null
        return embedded to LyricSourceRules.EMBEDDED_LABEL
    }

    private fun lyricIndexAt(pos: Int): Int {
        if (lyricLines.isEmpty()) return -1
        if (lyricLines[0].startMs < 0) return -1 // 静态歌词（无时间戳），不参与高亮
        var idx = -1
        for (i in lyricLines.indices) {
            if (lyricLines[i].startMs <= pos) {
                idx = i
            } else {
                break
            }
        }
        return idx
    }

    /** 同一进程共享按歌曲缓存的译文，写盘无需挡住播放和桌面歌词刷新。 */
    fun reloadLyricTranslations() {
        val song = currentSong() ?: return
        if (lyricLines.isEmpty()) return
        val page = lyricPage
        if (page == null || page.mode != TranslationVault.mode(this)) {
            requestLyrics(song, keepOnMiss = true)
            return
        }
        lyricTrans = page.view()
        lyriconBridge.syncSong(song, lyricLines, lyricTrans, durationMs)
        invalidateSessionLyric()
        desktopLyrics?.updateLyrics(lyricLines, lyricTrans, reportedPosition())
        updateMediaSession(isPlaying())
    }

    /**
     * 歌词校准（2.2）：更新本歌「应用内追加偏移」并重载歌词，立即生效。
     * 走 listener.onSongChanged 会把倍速按钮重置为 1x，调用方需重新同步按钮文本。
     */
    fun applyLyricOffset(offsetMs: Int) {
        val song = currentSong() ?: return
        try { LyricOffset.save(this, song.uri.toString(), offsetMs) } catch (e: Exception) { }
        requestLyrics(song)
    }

    fun reloadCurrentLyric() {
        currentSong()?.let { requestLyrics(it) }
    }

    // ---------- 桌面歌词 ----------

    fun isDesktopLyricsOn(): Boolean = getSharedPreferences("player", Context.MODE_PRIVATE)
        .getBoolean(KEY_DESKTOP_ON, false)

    /** 通知栏按钮触发：切换桌面歌词开/关。 */
    fun toggleDesktopLyrics() {
        setDesktopLyrics(!isDesktopLyricsOn())
    }

    /** 开启/关闭桌面歌词；未授权悬浮窗权限时提示并跳转系统设置引导授权。 */
    fun setDesktopLyrics(on: Boolean) {
        val sp = getSharedPreferences("player", Context.MODE_PRIVATE)
        if (on) {
            if (!Settings.canDrawOverlays(this)) {
                toast(getString(R.string.desktop_lyrics_perm_needed))
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (e: Exception) {
                    // 部分 ROM 不支持该页面；上面的 Toast 已提示用户去设置里手动开启
                }
                return
            }
            val overlay = desktopLyrics ?: DesktopLyricsOverlay(this).also { desktopLyrics = it }
            overlay.show()
            overlay.updateLyrics(lyricLines, lyricTrans, reportedPosition())
            sp.edit().putBoolean(KEY_DESKTOP_ON, true).apply()
        } else {
            desktopLyrics?.hide()
            sp.edit().putBoolean(KEY_DESKTOP_ON, false).apply()
        }
        showForeground()
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** 字号/透明度/锁定设置变更后，让已显示的悬浮窗立即刷新样式。 */
    fun refreshDesktopLyricsStyle() {
        desktopLyrics?.refreshStyle()
    }

    /** 补齐预览队列的标签。保留播放顺序、位置和音频引擎状态。 */
    fun refreshQueueMetadata(library: MusicLibrary) {
        if (songs.isEmpty()) return
        val byUri = library.allSongs.associateBy { it.uri }
        val before = currentSong()
        val updated = songs.map { byUri[it.uri] ?: it }
        if (updated == songs) return
        songs = java.util.Collections.unmodifiableList(updated)
        listener?.onQueueChanged()
        if (currentSong() != before) {
            loadNotificationArtwork(currentSong())
            listener?.onSongChanged(currentSong(), lyricLines, lyricName)
            updateMediaSession(isPlaying())
        }
    }

    fun refreshLyricMap(newMap: Map<String, LyricRef>) {
        this.lyricMap = newMap
        val song = currentSong() ?: return
        requestLyrics(song, keepOnMiss = true)
    }

    // ---------- 音频焦点 ----------

    private fun requestFocus(): Boolean {
        // 混合播放模式：不请求音频焦点，也不响应焦点变化
        if (isMixAudioOn()) return true
        val am = audioManager ?: return true
        val afr = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
            .also { audioFocusRequest = it }
        return am.requestAudioFocus(afr) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /** 混合播放开关：开启后不请求/不响应音频焦点，可与其他音频同时播放。 */
    private fun isMixAudioOn(): Boolean =
        getSharedPreferences("player", Context.MODE_PRIVATE).getBoolean(KEY_MIX_AUDIO, false)

    private fun abandonFocus() {
        val am = audioManager ?: return
        audioFocusRequest?.let {
            try {
                am.abandonAudioFocusRequest(it)
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    // ---------- 通知与媒体会话 ----------

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.playback_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun initMediaSession() {
        mediaSession = MediaSession(this, "SubtitlePlayer").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSkipToNext() = playNext()
                override fun onSkipToPrevious() = playPrev()
                override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
                override fun onStop() = pause()
            })
            isActive = true
        }
    }

    private fun showForeground() {
        if (foregroundShown) {
            val playing = isPlaying()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(playing))
            return
        }
        foregroundShown = true
        val notification = buildNotification(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(playing: Boolean): Notification {
        val song = currentSong()
        val title = song?.title ?: getString(R.string.app_name)
        val text = song?.artist ?: song?.folder ?: getString(R.string.no_song)

        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val prevPi = servicePi(ACTION_PREV, 1)
        val ppPi = servicePi(ACTION_PLAY_PAUSE, 2)
        val nextPi = servicePi(ACTION_NEXT, 3)
        val lyricsPi = servicePi(ACTION_TOGGLE_LYRICS, 4)
        val flipPi = servicePi(ACTION_TOGGLE_CHANNEL_FLIP, 5)

        val playIcon = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        val playLabel = getString(if (playing) R.string.pause else R.string.play)
        val lyricsLabel =
            getString(if (isDesktopLyricsOn()) R.string.desktop_lyrics_off else R.string.desktop_lyrics_on)

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music)
            .setContentTitle(title)
            .setContentText(text)
            .setLargeIcon(notificationArtwork)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(R.drawable.ic_prev, getString(R.string.prev), prevPi).build()
            )
            .addAction(
                Notification.Action.Builder(playIcon, playLabel, ppPi).build()
            )
            .addAction(
                Notification.Action.Builder(R.drawable.ic_next, getString(R.string.next), nextPi).build()
            )
            .addAction(
                Notification.Action.Builder(R.drawable.ic_lyric, lyricsLabel, lyricsPi).build()
            )
            // 3.0.3：下拉状态栏即可一键换边（粉丝诉求：不能死等作品本身的编排）
            .addAction(
                Notification.Action.Builder(
                    R.drawable.ic_channel_flip,
                    getString(
                        if (isChannelFlipPrefOn()) R.string.channel_flip_off
                        else R.string.channel_flip_on
                    ),
                    flipPi
                ).build()
            )
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun servicePi(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MediaPlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateMediaSession(playing: Boolean) {
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val ps = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SEEK_TO
            )
            .setState(state, reportedPosition().toLong(), if (playing) 1f else 0f)
            .build()
        mediaSession?.setPlaybackState(ps)

        val song = currentSong()
        val mb = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, song?.title ?: getString(R.string.app_name))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, song?.artist ?: song?.folder ?: "")
            // 通知栏/锁屏进度条读这个字段，漏了会一直显示 00:00/00:00
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs.toLong())
        // 3.1.5：封面位图（粉丝「月宫ルナ」反馈的状态栏歌词不取色）。
        //
        // 第三方媒体岛/状态栏模块取色靠的就是会话里的 artwork —— 以前这里一个位图都没放，
        // 模块日志因此是 `媒体岛光效颜色未准备: reason=no_native_cover_palette`。
        // 三个 key 都填：不同模块读的字段不一样（ART 更通用，ALBUM_ART 有些读相册逻辑的会优先取）。
        sessionArtwork?.let { bmp ->
            if (!bmp.isRecycled) {
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
                mb.putBitmap(MediaMetadata.METADATA_KEY_ART, bmp)
            }
        }
        // 3.1.5：整首歌词（同一条反馈的「状态栏歌词不滚动，始终停留在第一句」）。
        //
        // 以前完全没下发歌词，模块只能从 title/别的渠道猜，自然只能显示一句。
        // 这里给带时间戳的 LRC，模块才能算出「现在第几行」去滚动、高亮。
        //
        // 只在歌词/译文真的变了才重算（[invalidateSessionLyric] 置位）：
        // 本方法在每次 seek 时都会被调用，每次重拼一遍整份歌词是白费。
        if (sessionLyricDirty) {
            lyricCacheText = SessionLyricsRules.buildLrc(lyricLines, lyricTrans)
            sessionLyricDirty = false
        }
        lyricCacheText?.let { mb.putString(KEY_METADATA_LYRICS, it) }
        mediaSession?.setMetadata(mb.build())
    }

    /** 歌词或译文变了 → 下次更新会话时重算 LRC（[updateMediaSession] 里消费）。 */
    private fun invalidateSessionLyric() {
        sessionLyricDirty = true
    }

    /**
     * 异步加载封面：通知用 96px 的小图，会话用 320px 的取色图（3.1.5）。
     *
     * 两件事分开做，是因为它们的诉求不同：通知只要在状态栏里认得出来；
     * 会话的图要给模块取主色，太小会偏色。
     */
    private fun loadNotificationArtwork(song: Song?) {
        if (song == null) {
            notificationArtwork = null
            sessionArtwork = null
            sessionArtworkSongUri = null
            return
        }
        notificationArtwork = null
        CoverLoader.load(this, song.uri, 96, folder = song.folder, songSize = song.size) { bmp ->
            if (currentSong()?.uri != song.uri) return@load
            notificationArtwork = bmp
            showForeground()
            updateMediaSession(isPlaying())
        }
        // 会话封面：换歌时先清掉旧的，避免新歌配上上一首的颜色
        val uriKey = song.uri.toString()
        if (sessionArtworkSongUri != uriKey) {
            sessionArtwork = null
            sessionArtworkSongUri = uriKey
        }
        CoverLoader.load(this, song.uri, 320, folder = song.folder, songSize = song.size) { bmp ->
            // 回调是异步的：期间可能已经切歌，迟到的旧图不能盖上去
            if (currentSong()?.uri?.toString() != uriKey) return@load
            sessionArtwork = bmp
            updateMediaSession(isPlaying())
        }
    }

    private fun decodeText(bytes: ByteArray): String = LyricOffset.decodeLrcText(bytes)
}
