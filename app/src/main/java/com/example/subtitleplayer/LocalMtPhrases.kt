package com.example.subtitleplayer

/** 只处理独立成句的固定说法。疑问、引语、未完句等仍由模型按原文翻译。 */
internal object LocalMtPhrases {
    private val phrases = mapOf(
        "いってきます" to "我出门了",
        "行ってきます" to "我出门了",
        "いってらっしゃい" to "路上小心",
        "行ってらっしゃい" to "路上小心",
        "ただいま" to "我回来了",
        "おかえり" to "欢迎回来",
        "お帰りなさい" to "欢迎回来",
        "おかえりなさい" to "欢迎回来",
        "おはよう" to "早上好",
        "おはようございます" to "早上好",
        "こんばんは" to "晚上好",
        "おやすみ" to "晚安",
        "おやすみなさい" to "晚安",
        "ありがとう" to "谢谢",
        "ありがとうございます" to "谢谢您",
        "どういたしまして" to "不客气",
        "ごめんなさい" to "对不起",
        "無理しないで" to "别勉强自己",
        "無理しないでね" to "别勉强自己哦",
        "無理しないでください" to "请别勉强自己",
        "気にしなくていいよ" to "不用在意哦",
        "心配しないで" to "别担心",
        "眠くないわけじゃない" to "也不是不困",
        "眠くないわけじゃないよ" to "也不是不困哦",
        "痛かったらすぐに言ってね" to "疼的话就马上告诉我哦"
    )

    // 条件半句经常在时间戳处分开。只匹配独立片段，不对后面的主句做推断。
    private val temporal = mapOf(
        "明日" to "明天", "あした" to "明天", "朝" to "早上", "夜" to "晚上",
        "春" to "春天", "夏" to "夏天", "秋" to "秋天", "冬" to "冬天",
        "来年" to "明年", "来月" to "下个月", "週末" to "周末"
    )
    fun standalone(text: String): Boolean = text.trim() in phrases

    fun lookup(text: String): String? {
        val raw = text.trim()
        phrases[raw]?.let { return it }
        val fragment = raw.trimEnd('、', ',', '，', '。')
        if (fragment.endsWith("になったら")) {
            temporal[fragment.removeSuffix("になったら")]?.let { return "等到$it，" }
        }
        val end = raw.lastOrNull() ?: return null
        if (end !in "。.!！") return null
        return phrases[raw.dropLast(1)]?.plus(end)
    }
}
