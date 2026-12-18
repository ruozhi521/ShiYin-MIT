package com.example.subtitleplayer

import android.content.Context
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

typealias TranslationCacheStore =
    MutableMap<String, MutableMap<String, MutableMap<Int, String>>>

/**
 * 多引擎歌词译文缓存：provider -> uri -> { 行号 -> 译文 }。
 * 旧版本的 uri -> { 行号 -> 译文 } 会自动归入 openai，保持 AI 译文兼容。
 */
object LyricTranslationCache {

    private const val FILE_NAME = "translations.json"
    private const val LEGACY_PROVIDER = "openai"
    private val lock = Any()

    private fun parse(text: String): TranslationCacheStore {
        val input = JSONTokener(text)
        val root = JSONObject(input)
        require(input.nextClean() == '\u0000')
        val store: TranslationCacheStore = HashMap()
        // 第一首歌可能没有译文。只把直接含「行号 -> 字符串」的旧格式归到 openai。
        val isLegacy = root.keys().asSequence().any { key ->
            val value = root.optJSONObject(key) ?: return@any false
            value.keys().asSequence().any { it.toIntOrNull() != null && value.opt(it) is String }
        }
        if (isLegacy) {
            store[LEGACY_PROVIDER] = parseUriMap(root)
            return store
        }

        root.keys().forEach { provider ->
            val providerObject = root.optJSONObject(provider) ?: return@forEach
            store[provider] = parseUriMap(providerObject)
        }
        return store
    }

    private fun parseUriMap(root: JSONObject): MutableMap<String, MutableMap<Int, String>> {
        val map = HashMap<String, MutableMap<Int, String>>()
        root.keys().forEach { uri ->
            val obj = root.optJSONObject(uri) ?: return@forEach
            val inner = HashMap<Int, String>()
            obj.keys().forEach { key ->
                val line = key.toIntOrNull()
                val value = obj.opt(key)
                if (line != null && line >= 0 && line.toString() == key && value is String) {
                    inner[line] = value
                }
            }
            map[uri] = inner
        }
        return map
    }

    fun loadByProvider(context: Context): TranslationCacheStore {
        synchronized(lock) {
            for (name in arrayOf(FILE_NAME, "$FILE_NAME.bak")) {
                val file = File(context.filesDir, name)
                if (!file.exists()) continue
                try {
                    return parse(file.readBytes().decodeToString(throwOnInvalidSequence = true))
                } catch (_: Exception) {
                    // 主文件损坏时继续尝试 .bak。
                }
            }
            return HashMap()
        }
    }

    fun loadForProvider(context: Context, provider: String): MutableMap<String, MutableMap<Int, String>> =
        loadByProvider(context).getOrPut(provider) { HashMap() }

    fun saveByProvider(context: Context, data: TranslationCacheStore) {
        synchronized(lock) {
            try {
                val json = JSONObject().apply {
                    for ((provider, uriMap) in data) {
                        val providerObject = JSONObject()
                        for ((uri, inner) in uriMap) {
                            val lineObject = JSONObject()
                            for ((line, value) in inner) lineObject.put(line.toString(), value)
                            providerObject.put(uri, lineObject)
                        }
                        put(provider, providerObject)
                    }
                }.toString()
                val dir = context.filesDir
                val file = File(dir, FILE_NAME)
                val tmp = File(dir, "$FILE_NAME.tmp")
                val bak = File(dir, "$FILE_NAME.bak")
                if (file.exists()) {
                    bak.delete()
                    if (!file.renameTo(bak)) {
                        try { bak.writeText(file.readText()) } catch (_: Exception) { }
                    }
                }
                tmp.writeText(json)
                if (file.exists()) file.delete()
                if (!tmp.renameTo(file)) {
                    file.writeText(json)
                    tmp.delete()
                }
            } catch (_: Exception) {
                // 缓存失败不影响主流程。
            }
        }
    }
}
