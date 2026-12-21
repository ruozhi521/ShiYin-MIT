package com.example.subtitleplayer

import android.content.Context
import java.security.MessageDigest

/** 识别任务以启动时的模型为准。重载已保存的歌词时只匹配同一音轨、同一份原文。 */
internal object AsrTranslationPolicy {
    fun allowAutomatic(spec: AsrModelSpecs.Spec) = spec.id != AsrModelSpecs.ZH.id

    private fun fingerprint(text: List<String>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        for (line in text) {
            hash.update(line.trim().toByteArray())
            hash.update(0.toByte())
        }
        return android.util.Base64.encodeToString(hash.digest(), android.util.Base64.NO_WRAP)
    }

    private fun store(context: Context) =
        context.getSharedPreferences("asr_chinese_sources", Context.MODE_PRIVATE)

    fun saved(context: Context, uri: String, spec: AsrModelSpecs.Spec, lines: List<LrcLine>) {
        val prefs = store(context)
        if (allowAutomatic(spec)) {
            if (prefs.contains(uri)) prefs.edit().remove(uri).apply()
        } else {
            prefs.edit().putString(uri, fingerprint(lines.map { it.text })).apply()
        }
    }

    // 中文模型也会识别出数字、英文缩写等短句，不能只靠汉字占比判断是否要翻译。
    fun isChineseSource(context: Context, uri: String, lines: List<SubtitleLine>): Boolean {
        val saved = store(context).getString(uri, null) ?: return false
        return saved == fingerprint(lines.map { it.text })
    }
}
