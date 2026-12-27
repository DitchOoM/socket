package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class PosixEngineMemoryTests {
    @Test
    fun whatTheEngineCannotReadIntoItReadsThroughItsOwnMemory() =
        runTest {
            val memory = CountingMemory()
            FileSystem(PosixFileEngine(newPosixLane(), memory))
                .readsThrough(memory, FilePath.of("${newTempDir()}/f").fold({ it }, { error("$it") }))
        }
}
