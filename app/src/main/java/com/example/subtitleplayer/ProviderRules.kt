package com.example.subtitleplayer

/**
 * 翻译接口的「厂商判定」规则（3.1.5）。
 *
 * ## 为什么需要这个文件
 *
 * B 站粉丝反馈：「up，用的 GLM 的 API 怎么一直弹 400 报错啊，我换了好多个 GLM 的
 * 模型都不中，翻译一点后就卡住了，老报 400」。
 *
 * 根因不是风控，是**请求体里塞了一个厂商专有字段**。`LyricTranslator` 原来无条件发：
 *
 * ```json
 * { "thinking": { "type": "disabled" } }
 * ```
 *
 * 这个字段是 **DeepSeek** 的（用来关掉思维链省钱）。OpenAI 兼容协议本身没有它，
 * 各家对「不认识的顶层字段」处理方式不同：
 *
 * - DeepSeek / 智谱 GLM-4.5+：认，照做；
 * - **智谱 GLM-4 / GLM-4-Flash 等老模型：直接 400**（不认这个参数）；
 * - 通义 / Kimi：多数忽略，但部分网关严格校验也报 400。
 *
 * GLM 恰好横跨「支持」与「不支持」两侧 —— 所以用户换了好几个模型，只要落到不支持
 * 的那几个上就全 400。这就是「换了好多个都不中」的表象。
 *
 * ## 判定顺序：先看通道，再看模型
 *
 * base URL 决定「请求实际经过谁」，这比模型名更重要：经 OpenRouter / SiliconFlow
 * 这类网关转发时，网关自己会校验参数白名单，下面那个 `thinking` 未必认。所以
 * **明确的网关一律不发**，宁可多花一点推理费，也不能让用户看到 400。
 */
object ProviderRules {

    /** 翻译接口的厂商家族。判不准的一律归 [OTHER]。 */
    enum class Family {
        DEEPSEEK,
        /** 智谱 GLM。注意：4.5 及以上才认 `thinking`，老模型收到就 400。 */
        ZHIPU,
        QWEN,
        MOONSHOT,

        /**
         * 其它一切：OpenRouter / SiliconFlow / Ollama / 自建代理 / 未知厂商。
         *
         * 统一按「不发厂商专有字段」处理 —— 这是最保守也最不容易 400 的一侧。
         */
        OTHER
    }

    /**
     * 判定厂商。
     *
     * @param baseUrl 用户填的 Base URL，可能带 `/chat/completions` 后缀、可能为空
     * @param model   模型名，可能为空
     */
    fun familyOf(baseUrl: String?, model: String?): Family {
        val host = hostOf(baseUrl)
        // ---- 1. 先按 base 的域名判（通道优先于模型名）----
        if (host.isNotEmpty()) {
            when {
                host.contains("deepseek") -> return Family.DEEPSEEK
                // 智谱：open.bigmodel.cn / api.zhipuai.cn 两个都见过
                host.contains("bigmodel") || host.contains("zhipu") -> return Family.ZHIPU
                host.contains("dashscope") || host.contains("aliyuncs") -> return Family.QWEN
                host.contains("moonshot") -> return Family.MOONSHOT
                // 转发网关 / 本地推理：明确不发厂商专有字段
                isGateway(host) -> return Family.OTHER
            }
        }
        // ---- 2. base 没给出结论，再看模型名前缀 ----
        val m = model?.trim()?.lowercase().orEmpty()
        if (m.isNotEmpty()) {
            when {
                m.startsWith("deepseek") -> return Family.DEEPSEEK
                m.startsWith("glm") || m.startsWith("chatglm") -> return Family.ZHIPU
                m.startsWith("qwen") || m.startsWith("qwq") -> return Family.QWEN
                m.startsWith("kimi") || m.startsWith("moonshot") -> return Family.MOONSHOT
            }
        }
        return Family.OTHER
    }

    /**
     * 这个厂商（+模型）认不认 `thinking: {"type": "disabled"}`。
     *
     * @param model 智谱要具体到模型：只有 4.5 系及以后认这个字段
     */
    fun supportsThinkingToggle(family: Family, model: String?): Boolean = when (family) {
        // DeepSeek 官方全系都认（deepseek-chat / reasoner / v4-*）
        Family.DEEPSEEK -> true
        // 智谱从 GLM-4.5 起才有 thinking 开关；GLM-4 / GLM-4-Flash / GLM-3 收到即 400
        Family.ZHIPU -> isZhipuThinkingCapable(model)
        // 通义 / Kimi / 网关：一律不发
        else -> false
    }

    /** 把两步合成一步：给定 base + model，要不要带 `thinking`。 */
    fun shouldSendThinking(baseUrl: String?, model: String?): Boolean =
        supportsThinkingToggle(familyOf(baseUrl, model), model)

    /**
     * 智谱的思考开关模型范围。
     *
     * 只认 `glm-4.5` 及以后的大版本：`glm-4.5`、`glm-4.5-air`、`glm-4.6`、`glm-5`…
     * 而 `glm-4`、`glm-4-plus`、`glm-4-flash`、`glm-4v` 这些**没有**该参数。
     *
     * ⚠️ 这里刻意只做「至少 4.5」的判断，不为将来可能出现的 5.x 写特例：
     * 版本号递增时它自然包含在内，不需要每次发版都回来改。
     */
    fun isZhipuThinkingCapable(model: String?): Boolean {
        val m = model?.trim()?.lowercase().orEmpty()
        if (m.isEmpty()) return false
        // 只处理 glm 系列；chatglm-* 是老模型，肯定不支持
        if (m.startsWith("chatglm")) return false
        val idx = m.indexOf("glm")
        if (idx < 0) return false
        // 取 "glm-" 之后的主版本号，如 "4.5-air" -> 4.5，"4" -> 4，"4v-flash" -> 4
        val rest = m.substring(idx + 3).trimStart('-', '_', ' ')
        val version = rest.takeWhile { it.isDigit() || it == '.' }
            .trimEnd('.')
        if (version.isEmpty()) return false
        val majorMinor = version.split('.')
        val major = majorMinor.getOrNull(0)?.toIntOrNull() ?: return false
        val minor = majorMinor.getOrNull(1)?.toIntOrNull() ?: 0
        return major > 4 || (major == 4 && minor >= 5)
    }

    /** 已知的转发网关 / 本地推理服务：参数白名单由它们说了算，不能乱塞字段。 */
    private fun isGateway(host: String): Boolean {
        val gateways = listOf(
            "openrouter", "siliconflow", "siliconflow.cn",
            "ollama", "localhost", "127.0.0.1", "0.0.0.0",
            "lmstudio", "vllm", "groq", "together", "fireworks",
            "volces", "volcengine", "azure", "openai.com"
        )
        return gateways.any { host.contains(it) }
    }

    /**
     * 从 Base URL 里取主机名（小写、去掉协议与路径）。
     *
     * 手写解析而不是用 `java.net.URL`：用户填的内容经常不完整
     * （`api.deepseek.com`、`api.deepseek.com/v1` 都有人填），`URL` 遇到前者会抛异常。
     * 这里只需要「有没有某个关键字」，不必严格。
     */
    internal fun hostOf(baseUrl: String?): String {
        var s = baseUrl?.trim()?.lowercase().orEmpty()
        if (s.isEmpty()) return ""
        // 去掉协议
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        // 去掉路径 / 端口 / 查询
        s = s.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        // 去掉 userinfo（user:pass@host）
        val at = s.lastIndexOf('@')
        if (at >= 0) s = s.substring(at + 1)
        // 去掉端口
        val colon = s.lastIndexOf(':')
        if (colon >= 0 && s.indexOf(']') < colon) s = s.substring(0, colon)
        return s
    }
}
