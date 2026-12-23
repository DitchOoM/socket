@file:OptIn(InternalBufferApi::class)

package com.ditchoom.file

import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    private fun opened(file: File) = openFile(path(file), Opening.Read).fold({ it }, { error("$it") })

    private val OpenFile.reads get() = assertIs<FileCache.Of>(cache).reads

    private val room get() = BufferFactory.Default.allocate(8.bytes)

    private fun own() = File(freshIn(context.filesDir), "f")

    @Test
    fun whatWasJustWrittenIsReadInPlaceUntilTheFileIsClosed() {
        val open = opened(own().apply { writeText("0123456789") })
        val into = room
        val answer = open.reads.read(1, into)
        assumeTrue("this kernel has no such read", answer != FromCache.Unsupported)
        assertEquals(FromCache.got(8), answer)
        into.resetForRead()
        assertEquals("12345678", into.readText(8))
        assertEquals(FromCache.End, open.reads.read(10, room))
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
            assumeTrue("this kernel has no such read", answer != FromCache.Unsupported)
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
        assertEquals(FileFailure.NotFound(missing), openFile(missing, Opening.Read).fold({ error("opened") }, { it }))
        val there = path(File(dir, "there").apply { writeText("x") })
        assertEquals(FileFailure.AlreadyExists(there), openFile(there, Opening.ReadWrite(Create.New)).fold({ error("opened") }, { it }))
        val system = path(File("/system/build.prop"))
        assertTrue(
            openFile(system, Opening.ReadWrite(Create.Existing)).fold({ error("opened") }, { it }) in
                listOf(FileFailure.AccessDenied(system), FileFailure.ReadOnlyVolume),
        )
    }

    /**
     * What StrictMode calls disk access by this module while [block] runs on the main thread. It tells once that thread is back at its queue, and
     * only to the policy the thread has then, which is why the old one comes back in a turn of its own.
     */
    private fun diskAccessOnTheMainThread(block: suspend () -> Unit): Int {
        val seen = AtomicInteger()
        val before = AtomicReference<StrictMode.ThreadPolicy>()
        val policy =
            StrictMode.ThreadPolicy
                .Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .penaltyListener({ it.run() }, { told ->
                    if (told.stackTrace.any { it.className.startsWith("com.ditchoom.file.") }) seen.incrementAndGet()
                })
                .build()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            instrumentation.runOnMainSync {
                before.set(StrictMode.getThreadPolicy())
                StrictMode.setThreadPolicy(policy)
                runBlocking { block() }
            }
        } finally {
            instrumentation.runOnMainSync { StrictMode.setThreadPolicy(before.get()) }
        }
        return seen.get()
    }

    @Test
    fun aReadOnTheMainThreadIsNoDiskAccessThere() {
        val file = own().apply { writeText("0123456789") }
        assertTrue(diskAccessOnTheMainThread { assertEquals(10, file.readBytes().size) } > 0, "StrictMode sees nothing at all")
        assertEquals(
            0,
            diskAccessOnTheMainThread {
                FileSystem.System
                    .read(path(file)) {
                        repeat(100) { assertEquals(8, read(FilePosition.Start, room).fold({ it.count }, { error("$it") })) }
                        // Past the end, which older kernels answer like a miss.
                        assertTrue(read(FilePosition.Start + 10.bytes, room).fold({ it.isEnd }, { error("$it") }))
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            },
        )
    }
}
