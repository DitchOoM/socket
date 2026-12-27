package com.ditchoom.file

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class JvmEngineMemoryTests {
    private val memory = CountingMemory()
    private val fs = FileSystem(JvmFileEngine(newJvmLane(), memory))
    private val dir = Files.createTempDirectory("engine-memory")

    private fun path(name: String): FilePath = FilePath.of(dir.resolve(name).toString()).fold({ it }, { error("$it") })

    @Test
    fun whatTheEngineCannotReadIntoItReadsThroughItsOwnMemory() = runTest { fs.readsThrough(memory, path("f")) }

    /** An application's own wrapper: its bytes can be read, and it shows neither an address nor an array. */
    private class Hidden(
        inner: ReadBuffer,
    ) : ReadBuffer by inner

    @Test
    fun whatTheEngineCannotWriteFromItCopiesIntoItsOwnMemory() =
        runTest {
            fs
                .append(path("a")) {
                    append(Hidden("ab".toReadBuffer())).fold({ }, { error("$it") })
                    append(listOf(Hidden("cd".toReadBuffer()), "ef".toReadBuffer()))
                }.fold({ }, { error("$it") })
            fs.write(path("w")) { write(FilePosition.Start, Hidden("gh".toReadBuffer())) }.fold({ }, { error("$it") })
            assertEquals("abcdef" to "gh", Files.readString(dir.resolve("a")) to Files.readString(dir.resolve("w")))
            assertEquals(3 to 0, memory.given to memory.out)
        }
}
