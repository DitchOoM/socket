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
import com.ditchoom.io.LentAfterScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [Lent] bytes in strict mode: a lending's end that lands while a read of them is under way. Forced, not timed: the lent
 * buffer runs the end from inside its own read. Without strict mode the lease-number check has already passed and the read
 * finishes on bytes whose lending is over; in strict mode the end is refused with [ReleasedWhileInUse] and recorded.
 */
@OptIn(InternalIoApi::class, InternalBufferApi::class)
class StrictLentTests {
    @AfterTest
    fun strictOff() {
        StrictBorrows.enabled = false
        StrictBorrows.takeFailures()
    }

    /** A buffer that runs [during] inside its next [readByte]: the instant an end from elsewhere would land. */
    private class ReadHook(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner {
        var during: (() -> Unit)? = null

        override fun readByte(): Byte {
            val hook = during
            during = null
            hook?.invoke()
            return inner.readByte()
        }
    }

    private fun lent(): Pair<Long, ReadHook> {
        val buffer = BufferFactory.managed().allocate(2.bytes)
        buffer.writeByte(42)
        buffer.writeByte(43)
        buffer.resetForRead()
        val hook = ReadHook(buffer)
        return Leases.lend(hook, Leases.stripe()) to hook
    }

    @Test
    fun withoutStrictModeAnEndDuringARunningReadIsMissed() {
        val (lease, hook) = lent()
        var ended = false
        hook.during = {
            Leases.end(lease)
            ended = true
        }
        assertEquals(42, Lent(lease).readByte())
        assertTrue(ended, "the read finished on bytes whose lending was over, and nothing said so")
        assertFailsWith<LentAfterScope> { Lent(lease).readByte() }
    }

    @Test
    fun strictModeRefusesAnEndDuringARunningRead() {
        StrictBorrows.enabled = true
        val (lease, hook) = lent()
        var refused: Throwable? = null
        hook.during = { refused = runCatching { Leases.end(lease) }.exceptionOrNull() }
        assertEquals(42, Lent(lease).readByte())
        assertTrue(refused is ReleasedWhileInUse, "the end that raced the read: $refused")
        assertEquals(listOf(refused), StrictBorrows.takeFailures())
    }
}
