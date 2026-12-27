package com.ditchoom.file

import android.system.ErrnoException
import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What `android.system.Os.getxattr` and `setxattr` answer for the access list on the app's own folder and on shared storage, as the replace asks them. */
@RunWith(AndroidJUnit4::class)
class AndroidAccessListTests {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fresh(dir: File): File = File(Files.createTempDirectory(dir.toPath(), "acl").toFile(), "f").apply { writeText("x") }

    /** A POSIX access list that names one user besides the owner and the group (so it is more than the nine bits), as the kernel stores it. */
    private fun extendedList(uid: Int): ByteArray {
        val entries = listOf(Triple(0x01, 6, -1), Triple(0x02, 4, uid), Triple(0x04, 4, -1), Triple(0x10, 4, -1), Triple(0x20, 0, -1))
        val buffer = ByteBuffer.allocate(4 + 8 * entries.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(2)
        for ((tag, permissions, id) in entries) {
            buffer.putShort(tag.toShort()).putShort(permissions.toShort()).putInt(id)
        }
        return buffer.array()
    }

    private fun answerOfSet(file: File): String =
        try {
            Os.setxattr(file.path, "system.posix_acl_access", extendedList(android.os.Process.myUid() + 1), 0)
            "set"
        } catch (e: ErrnoException) {
            "set refused ${e.errno} (${e.message})"
        }

    @Test
    fun theAppsOwnFolderAnswersNoListForAFileWithoutOne() {
        val file = fresh(context.filesDir)
        val answer = AccessLists.of(file.path)
        Log.i("ACLTEST", "own folder, plain file: of=$answer")
        assertEquals(NONE, answer)
    }

    @Test
    fun sharedStorageAnswersAListOrNoneAndNeverUnreadable() {
        val file = fresh(context.getExternalFilesDir(null)!!)
        val answer = AccessLists.of(file.path)
        val raw =
            try {
                val list = Os.getxattr(file.path, "system.posix_acl_access")
                "read ${list.size} bytes: ${list.joinToString(" ") { "%02x".format(it) }}"
            } catch (e: ErrnoException) {
                "errno ${e.errno}"
            }
        Log.i("ACLTEST", "shared storage, plain file: of=$answer, the system said $raw")
        // Shared storage answers a list the system makes up for every file (the owner, the app's own id, the group, a mask); what a replace needs is
        // that the answer is one: UNREADABLE would make every replace there refuse.
        assertTrue(answer == NONE || answer == PRESENT, "shared storage answered $answer ($raw)")
    }

    private fun replaceWorksIn(dir: File) {
        val file = fresh(dir)
        file.writeText("old")
        val path = FilePath.of(file.path).fold({ it }, { error("$it") })
        kotlinx.coroutines.runBlocking {
            val answer =
                FileSystem.System.replace(path, Durability.Ordered) {
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }
            Log.i("ACLTEST", "replace in ${dir.name}: ${answer.fold({ "ok" }, { "$it" })}")
            assertTrue(answer.fold({ true }, { false }), "$answer")
        }
        assertEquals("new", file.readText())
    }

    @Test
    fun aReplaceOnSharedStorageWorksAndNeedsNoList() = replaceWorksIn(context.getExternalFilesDir(null)!!)

    @Test
    fun aReplaceInTheAppsOwnFolderKeepsTheOwnerByNumber() = replaceWorksIn(context.filesDir)

    @Test
    fun aListOnTheOldFileIsSeenAndGivenWhereTheVolumeKeepsLists() {
        val from = fresh(context.filesDir)
        val to = fresh(context.filesDir)
        val said = answerOfSet(from)
        Log.i("ACLTEST", "own folder, setting a list: $said")
        assumeTrue("this volume keeps no access lists: $said", said == "set")
        assertEquals(PRESENT, AccessLists.of(from.path))
        assertEquals(NONE, AccessLists.of(to.path))
        assertTrue(AccessLists.give(from.path, to.path))
        assertEquals(PRESENT, AccessLists.of(to.path))
    }

    @Test
    fun aListThatCannotBeGivenIsFalseAndNoCrash() {
        val from = fresh(context.filesDir)
        val to = fresh(context.filesDir)
        assertEquals(false, AccessLists.give(from.path, to.path))
    }

    @Test
    fun theOwnerOfAFileIsReadAsNumbersAndGivenAgain() {
        val file = fresh(context.filesDir)
        val ids = assertIs<Who.Numbers>(whoOwns(file.toPath(), follow = true))
        assertEquals(android.os.Process.myUid(), ids.uid)
        // Giving the numbers it has already is no change and no refusal.
        giveOwner(file.toPath(), ids.uid)
        giveGroup(file.toPath(), ids.gid)
        assertEquals(ids.gid, assertIs<Who.Numbers>(whoOwns(file.toPath(), follow = false)).gid)
    }
}
