package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** Runs [appendBench] when `FILE_BENCH_DIR` names a directory; otherwise it is not a test. */
class JvmAppendBenchRun {
    @Test
    fun run() =
        runBlocking {
            val dir = System.getenv("FILE_BENCH_DIR") ?: return@runBlocking
            appendBench("JVM ${System.getProperty("java.version")}", FilePath.of(dir).fold({ it }, { error("$it") }))
        }
}
