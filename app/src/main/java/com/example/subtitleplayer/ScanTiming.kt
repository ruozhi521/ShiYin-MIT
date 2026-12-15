package com.example.subtitleplayer

import android.os.Debug

/** 同一线程上分段取差。wall 包括等待，CPU 只计该线程，异步 worker 单独求和。 */
internal class ScanTiming {
    var cacheReaderCpuNs = 0L
    private val start = System.nanoTime()
    private val startCpu = Debug.threadCpuTimeNanos()
    private var wall = start
    private var cpu = startCpu
    private val parts = StringBuilder()

    fun mark(stage: String) {
        val now = System.nanoTime()
        val used = Debug.threadCpuTimeNanos()
        parts.append(" $stage=${(now - wall) / 1_000_000}ms ${stage}Cpu=${(used - cpu) / 1_000_000}ms")
        wall = now
        cpu = used
    }

    fun summary(): String =
        "wall=${(wall - start) / 1_000_000}ms threadCpu=${(cpu - startCpu) / 1_000_000}ms$parts"
}
