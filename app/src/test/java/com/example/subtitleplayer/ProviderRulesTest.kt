package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 厂商判定规则（3.1.5）。
 *
 * 直接对应 B 站粉丝的反馈：「用的 GLM 的 API 怎么一直弹 400 报错啊，
 * 我换了好多个 GLM 的模型都不中，翻译一点后就卡住了，老报 400」。
 *
 * 这条反馈的关键在「**换了好多个模型**都不中」—— 说明不是某个模型坏了，
 * 而是请求体里有所有（老）GLM 模型都不认的东西。测试要钉住的就是这一点：
 * 对不支持的模型，`thinking` 必须**一个字节都不发**。
 */
class ProviderRulesTest {

    // ---- 域名识别 ----

    @Test
    fun `deepseek 官方域名判为 DeepSeek`() {
        assertEquals(
            ProviderRules.Family.DEEPSEEK,
            ProviderRules.familyOf("https://api.deepseek.com/v1", null)
        )
    }

    @Test
    fun `base 未带协议也能识别`() {
        // 用户经常只填 api.deepseek.com/v1，java.net.URL 解析这种会抛异常
        assertEquals(
            ProviderRules.Family.DEEPSEEK,
            ProviderRules.familyOf("api.deepseek.com/v1", null)
        )
    }

    @Test
    fun `智谱两个域名都判为 ZHIPU`() {
        assertEquals(
            ProviderRules.Family.ZHIPU,
            ProviderRules.familyOf("https://open.bigmodel.cn/api/paas/v4", null)
        )
        assertEquals(
            ProviderRules.Family.ZHIPU,
            ProviderRules.familyOf("https://api.zhipuai.cn/v4", null)
        )
    }

    @Test
    fun `通义与 Kimi 分别识别`() {
        assertEquals(
            ProviderRules.Family.QWEN,
            ProviderRules.familyOf("https://dashscope.aliyuncs.com/compatible-mode/v1", null)
        )
        assertEquals(
            ProviderRules.Family.MOONSHOT,
            ProviderRules.familyOf("https://api.moonshot.cn/v1", null)
        )
    }

    @Test
    fun `转发网关一律归 OTHER`() {
        // 网关有自己的参数白名单，不能把厂商专有字段塞过去
        for (url in listOf(
            "https://openrouter.ai/api/v1",
            "https://api.siliconflow.cn/v1",
            "http://localhost:11434/v1",
            "http://127.0.0.1:8000/v1"
        )) {
            assertEquals(url, ProviderRules.Family.OTHER, ProviderRules.familyOf(url, null))
        }
    }

    @Test
    fun `未知域名归 OTHER`() {
        assertEquals(
            ProviderRules.Family.OTHER,
            ProviderRules.familyOf("https://my-proxy.example.com/v1", null)
        )
    }

    // ---- 模型名兜底 ----

    @Test
    fun `base 为空时用模型名前缀判定`() {
        assertEquals(
            ProviderRules.Family.ZHIPU,
            ProviderRules.familyOf(null, "glm-4.5")
        )
        assertEquals(
            ProviderRules.Family.DEEPSEEK,
            ProviderRules.familyOf("", "deepseek-chat")
        )
    }

    @Test
    fun `通道优先级高于模型名`() {
        // 经本地网关跑 glm，网关说了算 —— 不能因为模型名是 glm 就发智谱字段
        assertEquals(
            ProviderRules.Family.OTHER,
            ProviderRules.familyOf("http://127.0.0.1:11434/v1", "glm-4.5")
        )
    }

    // ---- thinking 开关能力（本次修复的核心）----

    @Test
    fun `DeepSeek 全系都发 thinking`() {
        assertTrue(ProviderRules.shouldSendThinking("https://api.deepseek.com/v1", "deepseek-chat"))
        assertTrue(ProviderRules.shouldSendThinking("https://api.deepseek.com/v1", "deepseek-reasoner"))
        assertTrue(ProviderRules.shouldSendThinking("https://api.deepseek.com/v1", "deepseek-v4-flash"))
    }

    @Test
    fun `智谱老模型绝不能发 thinking`() {
        // ⚠️ 这几条正是粉丝 400 的来源：GLM-4 / GLM-4-Flash / GLM-3 没有 thinking 参数
        for (model in listOf(
            "glm-4",
            "glm-4-plus",
            "glm-4-flash",
            "glm-4-air",
            "glm-4v",
            "glm-4v-flash",
            "glm-3-turbo",
            "chatglm3-6b"
        )) {
            assertFalse(
                "$model 不该带 thinking",
                ProviderRules.shouldSendThinking("https://open.bigmodel.cn/api/paas/v4", model)
            )
        }
    }

    @Test
    fun `智谱 4点5 及以后才发 thinking`() {
        for (model in listOf("glm-4.5", "glm-4.5-air", "glm-4.6", "glm-5", "glm-5-flash")) {
            assertTrue(
                "$model 应支持 thinking",
                ProviderRules.shouldSendThinking("https://open.bigmodel.cn/api/paas/v4", model)
            )
        }
    }

    @Test
    fun `通义与 Kimi 不发 thinking`() {
        assertFalse(ProviderRules.shouldSendThinking("https://dashscope.aliyuncs.com/v1", "qwen-plus"))
        assertFalse(ProviderRules.shouldSendThinking("https://api.moonshot.cn/v1", "kimi-k2"))
    }

    @Test
    fun `模型名为空且域名判不出时不发 thinking`() {
        // 保守：宁可多花点推理费，也不能让用户看到 400
        assertFalse(ProviderRules.shouldSendThinking("https://unknown.example.com/v1", null))
        assertFalse(ProviderRules.shouldSendThinking(null, null))
    }

    // ---- hostOf 的容错 ----

    @Test
    fun `hostOf 处理端口、路径、查询串`() {
        assertEquals("api.deepseek.com", ProviderRules.hostOf("https://api.deepseek.com:443/v1?x=1"))
        assertEquals(
            "open.bigmodel.cn",
            ProviderRules.hostOf("  HTTPS://Open.BigModel.CN/api/paas/v4  ")
        )
        assertEquals("", ProviderRules.hostOf(null))
        assertEquals("", ProviderRules.hostOf("   "))
    }
}
