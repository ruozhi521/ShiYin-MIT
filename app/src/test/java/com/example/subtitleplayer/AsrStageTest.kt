package com.example.subtitleplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 识别阶段记录（3.1.5）。
 *
 * 对应粉丝「月十焰火」：「模型下好了，一点生成歌词点确定就闪退 app，
 * 闪退后本地文件夹下生成一个 1b 的 txt 同名字文本」。
 *
 * 「1 字节的 txt」= [SpeechRecManager] 建完文件后写的那一个空格。
 * 说明崩溃发生在**文件已建、识别未开始**之间 —— 那是 native 层，
 * Java 的 UncaughtExceptionHandler 收不到任何堆栈。这套阶段记录就是为了
 * 在这种情况下还能问出「崩在哪一步」。
 *
 * 这里能测的是纯逻辑（阶段名 → 人话、是否该提示）；
 * SharedPreferences 的读写交给真机验证。
 */
class AsrStageTest {

    @Test
    fun `每个阶段都能翻译成人话`() {
        // 提示文字会直接抄给用户，不能出现「未知阶段」
        for (step in listOf(
            AsrStage.Steps.BEGIN,
            AsrStage.Steps.TARGET,
            AsrStage.Steps.RECOGNIZER,
            AsrStage.Steps.DECODING,
            AsrStage.Steps.WRITING
        )) {
            val text = AsrStage.describe(step)
            assertTrue("$step 没有对应文案", text.isNotEmpty())
            assertFalse("$step 落到了未知分支", text.startsWith("未知阶段"))
        }
    }

    @Test
    fun `创建歌词文件阶段要提到那个 1 字节文件`() {
        // 粉丝是靠「1 字节 txt」认出崩在哪的，说明里必须提它，
        // 否则用户无法把现象和阶段对上号
        assertTrue(AsrStage.describe(AsrStage.Steps.TARGET).contains("1 字节"))
    }

    @Test
    fun `加载模型阶段要指向模型文件问题`() {
        assertTrue(AsrStage.describe(AsrStage.Steps.RECOGNIZER).contains("模型"))
    }

    @Test
    fun `未知阶段不崩且带出原始值`() {
        // 老版本写下的阶段名，新版本要能读出来而不是崩
        val text = AsrStage.describe("some_future_step")
        assertTrue(text.startsWith("未知阶段"))
        assertTrue(text.contains("some_future_step"))
    }

    @Test
    fun `BEGIN 阶段不提示用户`() {
        // 只点了按钮就退出属于正常操作，不该吓人
        assertFalse(AsrStage.shouldWarn(AsrStage.Steps.BEGIN))
    }

    @Test
    fun `真正碰到 native 的阶段都要提示`() {
        assertTrue(AsrStage.shouldWarn(AsrStage.Steps.TARGET))
        assertTrue(AsrStage.shouldWarn(AsrStage.Steps.RECOGNIZER))
        assertTrue(AsrStage.shouldWarn(AsrStage.Steps.DECODING))
        assertTrue(AsrStage.shouldWarn(AsrStage.Steps.WRITING))
    }

    @Test
    fun `空阶段不提示`() {
        assertFalse(AsrStage.shouldWarn(""))
    }

    @Test
    fun `阶段名互不相同`() {
        // 重名的两个阶段会让「崩在哪」失去意义
        val all = listOf(
            AsrStage.Steps.BEGIN,
            AsrStage.Steps.TARGET,
            AsrStage.Steps.RECOGNIZER,
            AsrStage.Steps.DECODING,
            AsrStage.Steps.WRITING
        )
        assertEquals(all.size, all.toSet().size)
    }
}
