package com.example.subtitleplayer

import android.content.Context

/**
 * 识别（生成歌词）的「阶段记录」，用于事后定位无日志闪退（3.1.5）。
 *
 * ## 为什么需要它：闪退发生在 native 层，Java 抓不到
 *
 * B 站粉丝「月十焰火」：
 * > 模型下好了，一点生成歌词点确定就闪退 app
 * > 闪退后本地文件夹下生成一个 1b 的 txt 同名字文本
 *
 * 「闪退后留下一个 **1 字节** 的 txt」是这条线索里最有价值的部分 ——
 * 它是 [SpeechRecManager.createLrcTarget] 建完文件后写入的那个 `" "`（正好 1 字节）。
 * 也就是说：**文件建好了、识别还没开始就崩了**。
 *
 * 而 [CrashCatcher] 抓不到它：那套机制依赖 Java 的 `UncaughtExceptionHandler`，
 * 只对 Java/Kotlin 异常有效。sherpa-onnx 在加载模型、建 recognizer 时若崩在
 * C++ 侧（SIGSEGV / SIGABRT），或者抛 `UnsatisfiedLinkError` 这类 **Error**，
 * 进程往往是直接死，`CrashCatcher` 一个字都收不到。
 *
 * ## 做法：把「现在到哪一步了」同步写进 SharedPreferences
 *
 * 每个关键阶段开始前写一次（用 `commit()` 同步落盘 —— 进程下一刻就会死，
 * `apply()` 的异步写可能来不及）。正常走完就清掉。
 *
 * 于是下次启动时：
 * - 标记还在 → 上次是在识别中途崩的，且 [STAGE] 告诉我们是哪一步；
 * - 标记不在 → 正常结束（或根本没跑过）。
 *
 * 这样即便拿不到堆栈，也能从用户嘴里问出「卡在哪一步」，比反复猜强得多。
 *
 * ## 为什么不写文件日志
 *
 * [PlaybackLog] 已经在落盘，但它同样只记「我们主动打的字」。区别在于：
 * 阶段记录要能**跨进程死亡**保留，且必须极短、同步写、绝不出错 ——
 * SharedPreferences 的 `commit()` 正好符合，写日志文件还要考虑轮转/加锁。
 */
object AsrStage {

    private const val PREF = "asr_stage"
    private const val KEY_STAGE = "stage"
    private const val KEY_AT = "at"
    private const val KEY_SONG = "song"

    /** 阶段名。**只加不改**：老版本写下的名字，新版本仍要能读懂。 */
    object Steps {
        /** 识别按钮按下、准备开始。 */
        const val BEGIN = "begin"

        /** 正在建 lrc 目标文件（粉丝那个 1 字节文件就是这一步之后留下的）。 */
        const val TARGET = "target"

        /** 正在加载模型、构造 recognizer（native 崩溃的高发区）。 */
        const val RECOGNIZER = "recognizer"

        /** 正在逐窗识别。 */
        const val DECODING = "decoding"

        /** 收尾写盘。 */
        const val WRITING = "writing"
    }

    /** 进入某阶段（同步落盘）。 */
    fun mark(context: Context, step: String, song: String? = null) {
        try {
            val p = context.applicationContext
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val e = p.edit().putString(KEY_STAGE, step).putLong(KEY_AT, System.currentTimeMillis())
            if (song != null) e.putString(KEY_SONG, song)
            // commit 而非 apply：下一行可能就跑进 native 崩溃，异步写来不及
            e.commit()
        } catch (_: Exception) {
            // 记录失败绝不能影响识别本身
        }
    }

    /** 正常结束：清掉标记。 */
    fun clear(context: Context) {
        try {
            context.applicationContext
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().remove(KEY_STAGE).remove(KEY_AT).remove(KEY_SONG).commit()
        } catch (_: Exception) {
        }
    }

    /** 上次是否在识别中途死掉；是则返回 (阶段, 时间戳, 歌名)，并清空记录。 */
    fun takePendingCrash(context: Context): PendingCrash? {
        return try {
            val p = context.applicationContext
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val step = p.getString(KEY_STAGE, null) ?: return null
            val at = p.getLong(KEY_AT, 0L)
            val song = p.getString(KEY_SONG, null)
            // 取走即清，避免每次启动都弹
            p.edit().remove(KEY_STAGE).remove(KEY_AT).remove(KEY_SONG).commit()
            PendingCrash(step, at, song)
        } catch (_: Exception) {
            null
        }
    }

    data class PendingCrash(val step: String, val atMs: Long, val song: String?)

    /**
     * 阶段 → 人话（给用户看的提示里用）。
     *
     * 抽成纯函数是为了能单测：这段文字要直接抄给用户，写错一个字都会误导排查方向。
     */
    fun describe(step: String): String = when (step) {
        Steps.BEGIN -> "刚点下「生成歌词」，还没开始处理"
        Steps.TARGET -> "正在创建歌词文件（如果本地留下一个 1 字节的同名 txt，就崩在这一步之后）"
        Steps.RECOGNIZER -> "正在加载识别模型（这一步崩溃通常是模型文件损坏或机型不兼容）"
        Steps.DECODING -> "正在识别音频（这一步崩溃通常是某个音频文件的解码问题）"
        Steps.WRITING -> "识别已完成，正在写入歌词文件"
        else -> "未知阶段（$step）"
    }

    /**
     * 是否需要提示用户。
     *
     * 只对「真的崩在识别里」的阶段提示 —— [Steps.BEGIN] 还没碰任何 native 代码，
     * 它出现在标记里几乎都是「用户点了但马上退出」，不值得拿一条提示吓人。
     */
    fun shouldWarn(step: String): Boolean = step != Steps.BEGIN && step.isNotEmpty()
}
