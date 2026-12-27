package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class NodeEngineMemoryTests {
    @Test
    fun whatTheEngineCannotReadIntoItReadsThroughItsOwnMemory() =
        runTest {
            val memory = CountingMemory()
            val dir = js("require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'file-memory-'))") as String
            FileSystem(NodeFileEngine(memory)).readsThrough(memory, FilePath.of("$dir/f").fold({ it }, { error("$it") }))
        }
}
