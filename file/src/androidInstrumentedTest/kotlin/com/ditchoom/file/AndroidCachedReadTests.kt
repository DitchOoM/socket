@file:OptIn(InternalBufferApi::class)

package com.ditchoom.file

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

private fun freshIn(dir: File): File = Files.createTempDirectory(dir.toPath(), "cached").toFile()

private fun path(file: File): FilePath = FilePath.of(file.path).fold({ it }, { error("$it") })

/** The same contract on the storage apps share, which has no read that never waits: every read there is the lane's. */
@RunWith(AndroidJUnit4::class)
class AndroidSharedStorageContractTests : FileContract() {
    override suspend fun rig(): FileRig = FileRig(FileSystem.System, path(freshIn(context.getExternalFilesDir(null)!!)))
}

/** The reads that never wait, with the kernel and the file systems of a device. */
@RunWith(AndroidJUnit4::class)
class AndroidCachedReadTests {
    private val lane = newJvmLane()

    private fun opened(file: File) = openFile(path(file), Opening.Read, lane).fold({ it }, { error("$it") })

    private val OpenFile.reads get() = assertIs<FileCache.Of>(cache).reads

    private val room get() = BufferFactory.Default.allocate(8.bytes)

    private fun own() = File(freshIn(context.filesDir), "f")

    /**
     * From API 31 on (kernel 5.4 and later: Android 12 devices launch with 5.4, 5.10 or 5.15) every device has the read and every volume of
     * the app's own files answers it, so a device that does not is a fast path lost and no device to skip: a library that did not load, a
     * seccomp rule, a kernel without the call all show here. Before 31 a kernel may lack it (API 28: kernel 4.4).
     */
    private fun assumeNoSuchReadBefore31(answer: FromCache) {
        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue(
                answer != FromCache.Unsupported && answer != FromCache.NoLibrary,
                "no cached reads on API ${Build.VERSION.SDK_INT}: $answer",
            )
        } else {
            assumeTrue("this kernel has no such read", answer != FromCache.Unsupported && answer != FromCache.NoLibrary)
        }
    }

    @Test
    fun whatWasJustWrittenIsReadInPlaceUntilTheFileIsClosed() {
        val open = opened(own().apply { writeText("0123456789") })
        val into = room
        val answer = open.reads.read(1, into)
        assumeNoSuchReadBefore31(answer)
        assertEquals(FromCache.got(8), answer)
        into.resetForRead()
        assertEquals("12345678", into.readText(8))
        assertEquals(FromCache.NoBytes, open.reads.read(10, room))
        open.reads.close().fold({ }, { error("$it") })
        assertEquals(FromCache.Closed, open.reads.read(1, room))
        open.channel.close()
    }

    /** A file made longer has no page in memory until somebody reads it, as one the system put out of memory. */
    @Test
    fun whatIsNotInMemoryIsNoAnswerHereAndTheLanesToRead() =
        runBlocking {
            val file = own()
            RandomAccessFile(file, "rw").use { it.setLength(1 shl 20) }
            val open = opened(file)
            val answer = open.reads.read(1 shl 19, room)
            open.reads.close().fold({ }, { error("$it") })
            open.channel.close()
            assumeNoSuchReadBefore31(answer)
            assertEquals(FromCache.Missing, answer)
            FileSystem.System
                .read(path(file)) {
                    assertEquals(8, read(FilePosition.endOf((1L shl 19).bytes), room).fold({ it.count }, { error("$it") }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun sharedStorageSaysThatItHasNoSuchRead() {
        val file = File(freshIn(context.getExternalFilesDir(null)!!), "f").apply { writeText("0123456789") }
        val open = opened(file)
        assertEquals(FromCache.Unsupported, open.reads.read(0, room))
        open.reads.close().fold({ }, { error("$it") })
        open.channel.close()
    }

    @Test
    fun theFailuresOfAnOpenAreTyped() {
        val dir = freshIn(context.filesDir)
        val missing = path(File(dir, "missing"))
        assertEquals(FileFailure.NotFound(missing), openFile(missing, Opening.Read, lane).fold({ error("opened") }, { it }))
        val there = path(File(dir, "there").apply { writeText("x") })
        assertEquals(
            FileFailure.AlreadyExists(there),
            openFile(there, Opening.ReadWrite(Create.New), lane).fold({ error("opened") }, { it }),
        )
        val system = path(File("/system/build.prop"))
        assertTrue(
            openFile(system, Opening.ReadWrite(Create.Existing), lane).fold({ error("opened") }, { it }) in
                listOf(FileFailure.AccessDenied(system), FileFailure.ReadOnlyVolume),
        )
    }
}
