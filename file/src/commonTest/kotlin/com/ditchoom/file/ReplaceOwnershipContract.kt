@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What `replace` does with the owner and group of the file it replaces, which a test of one user cannot show: each case runs in
 * a container that made the files first (`scripts/replace-ownership-lane.sh`) and names the case and the old file in the
 * environment (`REPLACE_CASE`, `REPLACE_FILE`); with no case named every test passes without doing anything. A run as root, a
 * run as a user of the same folder and a user outside the file's group are the three cases.
 */
abstract class ReplaceOwnershipContract {
    protected abstract fun env(name: String): String

    /** The owner, group and permission bits (0777) of the file at [path], links not followed. */
    protected abstract fun ownershipOf(path: String): Triple<Long, Long, Int>

    protected abstract fun namesIn(dir: String): List<String>

    private fun filePath(text: String): FilePath = FilePath.of(text).fold({ it }, { error("not a path: $text: $it") })

    private fun case(): String = env("REPLACE_CASE")

    private suspend fun replaceOld(path: String): Outcome<Unit, Failure> =
        FileSystem.System.replace(filePath(path), Durability.InSystem) {
            write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
        }

    /** As root, the file of user 1000 (group 1000, 0600) keeps its owner, group and bits. */
    @Test
    fun rootKeepsOwnerGroupAndBits() =
        runTest {
            if (case() != "root-keeps") return@runTest
            val path = env("REPLACE_FILE")
            replaceOld(path).fold({ }, { error("replace failed: $it") })
            assertEquals(Triple(1000L, 1000L, 384), ownershipOf(path))
        }

    /** As user 1000 in a folder it may write, a file of user 1001 is not replaced: AccessDenied, the old file as it was, nothing beside. */
    @Test
    fun anotherUsersFileIsRefusedAndLeftAsItWas() =
        runTest {
            if (case() != "other-owner") return@runTest
            val path = env("REPLACE_FILE")
            val before = ownershipOf(path)
            val failure = replaceOld(path).fold({ error("a file of another user was replaced") }, { it })
            assertIs<FileFailure.AccessDenied>(failure)
            assertEquals(before, ownershipOf(path))
            val dir = path.substringBeforeLast('/')
            assertEquals(listOf(path.substringAfterLast('/')), namesIn(dir), "nothing is left beside")
        }

    /** As user 1000, a file of user 1000 in a group the user is not in (0664): the group's bits are gone, the others' as before. */
    @Test
    fun aGroupTheUserIsNotInLosesItsBits() =
        runTest {
            if (case() != "foreign-group") return@runTest
            val path = env("REPLACE_FILE")
            replaceOld(path).fold({ }, { error("replace failed: $it") })
            val (owner, _, mode) = ownershipOf(path)
            assertEquals(1000L, owner)
            assertEquals(388, mode, "0604: owner as before, group none, others as before")
        }

    /** A volume that keeps no owners or bits (a vfat mount): the replace works and the new file is no wider than the old one. */
    @Test
    fun aVolumeThatKeepsNoBitsStillReplaces() =
        runTest {
            if (case() != "no-bits") return@runTest
            val path = env("REPLACE_FILE")
            val before = ownershipOf(path)
            replaceOld(path).fold({ }, { error("replace failed: $it") })
            val after = ownershipOf(path)
            assertEquals(0, after.third and before.third.inv(), "no bit the old file lacked")
        }
}
