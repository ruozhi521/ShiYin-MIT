package com.example.subtitleplayer

/**
 * 歌词来源优先级（3.1.5）。
 *
 * ## 为什么需要这个开关
 *
 * B 站粉丝「月宫ルナ」：「外置歌词优先级大于内嵌歌词，我觉得这算是一个小瑕疵」。
 *
 * 他说的「瑕疵」是个真实的取舍问题，两种排序各有道理：
 *
 * - **外置优先**（原有行为）：`.lrc` 文件是用户自己放/校准/导出过的，
 *   通常比曲子自带的那份准 —— 尤其识别歌词、翻译导出都写在外置文件里，
 *   若内嵌优先，用户辛苦生成的歌词反而看不到。
 * - **内嵌优先**：有些歌的内嵌歌词跟这个版本的音频是配套的（多语言、台本版），
 *   而文件夹里躺着的 `.lrc` 可能是另一个版本配的，时间轴对不上。
 *
 * 没有普遍正确的答案 —— 所以按弱志的决定做成开关，默认保持外置优先（老行为不变）。
 *
 * ## 为什么是纯逻辑
 *
 * 判定只有「谁排前面」这一件事，抽出来就能在 JVM 单测里钉死；
 * 留在 [MediaPlaybackService.parseLyric] 里的话，那种一长串 try/catch 的
 * IO 代码很难覆盖到，顺序改错了也没人发现。
 */
object LyricSourceRules {

    /**
     * 歌词来源。
     *
     * 顺序常量 [DEFAULT_ORDER] / [EMBEDDED_FIRST_ORDER] 直接用数组表达优先级，
     * 调用方按数组顺序依次尝试即可 —— 比写一串 if 更难改错。
     */
    enum class Source { EXTERNAL, ASR, EMBEDDED }

    /** 外置优先（默认，1.x 起的既有行为）：`.lrc/.vtt` → 应用内识别 → 内嵌。 */
    val DEFAULT_ORDER = arrayOf(Source.EXTERNAL, Source.ASR, Source.EMBEDDED)

    /** 内嵌优先：内嵌 → `.lrc/.vtt` → 应用内识别。 */
    val EMBEDDED_FIRST_ORDER = arrayOf(Source.EMBEDDED, Source.EXTERNAL, Source.ASR)

    /** prefs 里的开关（同一份 "player" 偏好，Activity 与 Service 都读）。 */
    const val KEY_EMBEDDED_FIRST = "lyric_embedded_first"

    /**
     * 按开关取本次的尝试顺序。
     *
     * @param embeddedFirst true = 内嵌优先
     */
    fun order(embeddedFirst: Boolean): Array<Source> =
        if (embeddedFirst) EMBEDDED_FIRST_ORDER else DEFAULT_ORDER

    /**
     * 「内嵌歌词」这个来源在界面上叫什么。
     *
     * 抽出来是因为它有俩用途：歌词来源角标、设置里的说明文字。
     * 两处各写一份字符串，改一处忘另一处就会出现「设置里叫内嵌、角标说嵌入」。
     */
    const val EMBEDDED_LABEL = "内嵌歌词"
}
