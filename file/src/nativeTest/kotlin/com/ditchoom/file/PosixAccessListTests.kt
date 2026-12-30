@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.native.ditchoom_file_access_list
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.toKString
import kotlinx.coroutines.test.runTest
import platform.posix.R_OK
import platform.posix.access
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An access list on the old file (macOS's extended ACL, Linux's POSIX ACL) is copied to the new file by the native engines, or the replace is
 * refused; the nine bits alone would let in people the old file shut out (on Linux the group bits are the list's mask).
 */
abstract class PosixAccessListTests {
    private fun fp(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    /**
     * Gives [path] (mode 0644) an access list that the nine bits do not show, by the system call the engine copies it with. [ListGiven.Refused] when
     * this volume keeps none (the one reason a test may skip), which is counted and said, and fails where `FILE_ACL_LANES=required` says the lane
     * is known to keep them.
     */
    protected abstract fun giveList(path: String): ListGiven

    protected sealed interface ListGiven {
        data object Given : ListGiven

        class Refused(
            val why: String,
        ) : ListGiven
    }

    @Test
    fun anAccessListOfTheOldFileIsCopiedToTheNewFile() =
        runTest {
            val dir = newTempDir()
            val old = "$dir/f"
            FileSystem.System.write(
                fp(old),
            ) { write(FilePosition.Start, "old".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) }) }
            when (val given = giveList(old)) {
                ListGiven.Given -> println("RAN anAccessListOfTheOldFileIsCopiedToTheNewFile: the old file has a real list")
                is ListGiven.Refused -> {
                    println("SKIPPED anAccessListOfTheOldFileIsCopiedToTheNewFile: this volume keeps no access list (${given.why})")
                    check(
                        getenv("FILE_ACL_LANES")?.toKString() != "required",
                    ) { "this lane must keep access lists, and the volume refused: ${given.why}" }
                    return@runTest
                }
            }
            assertEquals(1, ditchoom_file_access_list(old, -1), "the old file has a list")
            val readableBefore = access(old, R_OK) == 0
            var whileWritten = -1
            FileSystem.System
                .replace(fp(old), Durability.InSystem) {
                    whileWritten = ditchoom_file_access_list(path.text, -1)
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            assertEquals(1, whileWritten, "the new file has the list from its creation, before the block runs")
            assertEquals(1, ditchoom_file_access_list(old, -1), "the new file keeps the list")
            assertEquals(readableBefore, access(old, R_OK) == 0, "whether the file can be read, before and after")
        }
}
