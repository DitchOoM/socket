package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** Runs [appendBench] when `FILE_BENCH_DIR` names a directory; otherwise it is not a test. */
class NodeAppendBenchRun {
    @Test
    fun run() =
        runTest(timeout = 10.minutes) {
            val dir: dynamic = js("process.env.FILE_BENCH_DIR")
            if (dir != undefined) appendBench("Node", FilePath.of(dir as String).fold({ it }, { error("$it") }))
        }
}
