@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.native.Platform
import kotlin.test.Test

/** Runs [appendBench] when `FILE_BENCH_DIR` names a directory; otherwise it is not a test. */
class PosixAppendBenchRun {
    @Test
    fun run() =
        runBlocking {
            val dir = getenv("FILE_BENCH_DIR")?.toKString() ?: return@runBlocking
            appendBench("native ${Platform.osFamily}", FilePath.of(dir).fold({ it }, { error("$it") }))
        }
}
