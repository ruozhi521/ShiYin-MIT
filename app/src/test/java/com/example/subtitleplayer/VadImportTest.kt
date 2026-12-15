package com.example.subtitleplayer

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VadImportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun matchesSherpaInOrder() {
        fun match(input: String, output: String) =
            AsrEnhance.vadLayout(input.split(','), output.split(',')).name
        assertEquals("V5", match("input,state,sr", "output,stateN"))
        assertEquals("V4", match("input,sr,h,c", "output,hn,cn"))
        assertEquals("K2", match("x,h,c", "prob,new_h,new_c"))
        assertThrows(Exception::class.java) { match("input,sr,state", "output,stateN") }
        assertThrows(Exception::class.java) { match("x,h,c", "prob,new_c,new_h") }
        assertThrows(Exception::class.java) { match("input,state,sr", "output,state") }
        assertThrows(Exception::class.java) { match("input,state", "output,stateN") }
    }

    @Test fun smallModelOnlyAllowedInVerifiedSlot() {
        val dir = folder.root
        val default = File(dir, "silero_vad.onnx")
        default.writeBytes(ByteArray(600000))
        assertNull(AsrEnhance.selectVad(dir))
        default.writeBytes(ByteArray(1000000))
        assertEquals(default, AsrEnhance.selectVad(dir))
        val custom = File(dir, "silero_vad_imported.onnx")
        custom.writeBytes(ByteArray(600000))
        assertEquals(custom, AsrEnhance.selectVad(dir))
        custom.writeBytes(byteArrayOf(0))
        assertEquals(default, AsrEnhance.selectVad(dir))
    }

    @Test fun failedReadOrInvalidSizeKeepsPreviousModel() {
        val dir = folder.root
        val old = File(dir, "silero_vad_imported.onnx")
        val bytes = ByteArray(600000) { 7 }
        old.writeBytes(bytes)
        for (size in listOf(0, 262143, 8 * 1024 * 1024 + 1)) {
            assertThrows(Exception::class.java) {
                AsrEnhance.installVad(dir) { ByteArray(size).inputStream() }
            }
        }
        assertThrows(IOException::class.java) {
            AsrEnhance.installVad(dir) { throw IOException() }
        }
        assertArrayEquals(bytes, old.readBytes())
        assertEquals(listOf(old), dir.listFiles()!!.toList())
    }
}
