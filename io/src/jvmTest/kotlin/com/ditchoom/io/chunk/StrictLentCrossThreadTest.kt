package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReleasedWhileInUse
import com.ditchoom.buffer.StrictBorrows
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [Lent] bytes read on one thread while the lending ends on another, the order forced with latches: the reader is inside a
 * read (past the lease check) when the other thread ends the lending, then the read finishes. Without strict mode the end
 * goes through and the read takes bytes whose lending was over; in strict mode the end is refused with [ReleasedWhileInUse].
 * The blocking hand-off needs threads that can block, so this is the JVM's; the common [StrictLentTests] forces the same
 * order on one thread on every platform.
 */
@OptIn(InternalIoApi::class, InternalBufferApi::class)
class StrictLentCrossThreadTest {
    @AfterTest
    fun strictOff() {
        StrictBorrows.enabled = false
        StrictBorrows.takeFailures()
    }

    /** Parks the reading thread inside its read until the other thread has tried to end the lending. */
    private class HeldRead(
        private val inner: PlatformBuffer,
        private val inside: CountDownLatch,
        private val endTried: CountDownLatch,
    ) : PlatformBuffer by inner {
        override fun readByte(): Byte {
            inside.countDown()
            check(endTried.await(30, TimeUnit.SECONDS)) { "the end never came" }
            return inner.readByte()
        }
    }

    private class Race(
        val endFailure: Throwable?,
        val endedBeforeTheReadFinished: Boolean,
        val read: Byte,
    )

    private fun readRacingAnEnd(): Race {
        val buffer = BufferFactory.managed().allocate(1.bytes)
        buffer.writeByte(42)
        buffer.resetForRead()
        val inside = CountDownLatch(1)
        val endTried = CountDownLatch(1)
        val lease = Leases.lend(HeldRead(buffer, inside, endTried), Leases.stripe())
        var endFailure: Throwable? = null
        var ended = false
        val ender =
            thread(name = "ender") {
                check(inside.await(30, TimeUnit.SECONDS)) { "the read never started" }
                endFailure = runCatching { Leases.end(lease) }.exceptionOrNull()
                ended = endFailure == null
                endTried.countDown()
            }
        val read = Lent(lease).readByte()
        ender.join()
        return Race(endFailure, ended, read)
    }

    @Test
    fun withoutStrictModeAnEndOnAnotherThreadDuringARead() {
        val race = readRacingAnEnd()
        assertEquals(null, race.endFailure)
        assertTrue(race.endedBeforeTheReadFinished, "the miss: the lending ended under the read, which finished anyway")
        assertEquals(42, race.read)
    }

    @Test
    fun strictModeRefusesAnEndOnAnotherThreadDuringARead() {
        StrictBorrows.enabled = true
        val race = readRacingAnEnd()
        assertTrue(race.endFailure is ReleasedWhileInUse, "the end that raced the read: ${race.endFailure}")
        assertEquals(listOf(race.endFailure), StrictBorrows.takeFailures())
        assertEquals(42, race.read)
    }
}
