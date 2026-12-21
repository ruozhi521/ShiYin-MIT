package com.example.subtitleplayer

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AsrVocabularyTest {
    @Test fun validBlankPrefixGoesThroughToFullTableValidation() {
        val first = "<blk> 0".first().code.toByte()
        assertFalse(AsrVocabulary.rejectsPrefix("tokens.txt", first))
        assertTrue(AsrVocabulary.rejectsPrefix("encoder.onnx", first))
        val tmp = File.createTempFile("wrong-vocabulary", ".txt")
        try {
            for (text in listOf("<html>bad gateway</html>", "<blk> 0\n<sos/eos> 1\n<unk> 2\n")) {
                tmp.writeText(text.repeat(1000))
                for (spec in AsrModelSpecs.ALL) {
                    assertFalse(AsrVocabulary.matches(spec.id, "tokens.txt", tmp))
                }
            }
        } finally {
            tmp.delete()
        }
    }

    @Test fun resumeNeverAppendsWrongRangeOrWholeResponse() {
        assertEquals(512L, ChineseAsrFiles.writeOffset(512L, 206, "bytes 512-1023/1024", 1024L))
        assertEquals(0L, ChineseAsrFiles.writeOffset(512L, 200, null, 1024L))
        for (range in listOf(null, "bytes 0-1023/1024", "bytes 512-1024/1025", "bytes 512-511/1024")) {
            assertNull(ChineseAsrFiles.writeOffset(512L, 206, range, 1024L))
        }
        for (file in AsrModelSpecs.ZH.files.take(3)) {
            for (name in file.candidates) assertTrue(ChineseAsrFiles.size(name)!! >= AsrModelRules.minBytesFor(name))
        }
    }

    @Test fun deletingJapaneseLeavesChineseAndKoreanIntact() {
        val dir = java.nio.file.Files.createTempDirectory("asr").toFile()
        try {
            val files = listOf("tokens.txt", "zh/tokens.txt", "ko/tokens.txt").map {
                File(dir, it).apply { parentFile!!.mkdirs(); writeText("fixture") }
            }
            assertTrue(SpeechRecManager.clearModelFiles(dir, AsrModelSpecs.JA))
            assertFalse(files.first().exists())
            assertTrue(files.drop(1).all { it.isFile })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun manualDownloadUsesSelectedLanguage() {
        val pages = AsrModelSpecs.ALL.map { it.filePage }
        assertEquals(3, pages.distinct().size)
        assertTrue(AsrModelSpecs.ZH.filePage.endsWith("multi-zh-hans-2023-9-2/tree/main"))
        assertTrue(AsrModelSpecs.KO.filePage.contains("korean"))
        assertTrue(AsrModelSpecs.JA.filePage.contains("reazonspeech"))
    }

    @Test fun restoresUtf8AndFirstByteTimeWithoutSentencePieceMarkers() {
        val seq = listOf("▁", "▁手", "<0xE9>", "<0x93>", "<0x90>", "很",
            "<0xE7>", "<0xB4>", "<0xA7>").mapIndexed { i, s -> i.toDouble() to s }
        assertEquals(listOf(1.0 to "手", 2.0 to "铐", 5.0 to "很", 6.0 to "紧"),
            AsrVocabulary.decodeChinese(seq))
    }

    @Test fun incompleteBytesAtWindowBoundaryNeverEscapeToLrc() {
        val seq = listOf("<0x90>", " 你", "<0xE9>", "好", "<0xF0>", "<0x9F>", "<0x8E>", "<0xB5>",
            "<0xE7>").mapIndexed { i, s -> i.toDouble() to s }
        assertEquals(listOf(1.0 to "你", 3.0 to "好", 4.0 to "🎵"), AsrVocabulary.decodeChinese(seq))
    }
}
