@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.transport.datagram.close
import java.util.function.IntSupplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What a loop's poller asks the kernel once a link's descriptor was closed under it and its number is another link's. */
class QnetPollerNumbersTests {
    /** A kernel that takes every change, and says which ones it was asked for. */
    private class Kernel : QnetPollerCalls {
        val changed = ArrayList<Pair<Int, Int>>()
        val taken = ArrayList<Int>()

        override fun open(capacity: Int): Long = 1L

        override fun add(
            poller: Long,
            fd: Int,
            token: Int,
        ): Int = 0

        override fun modify(
            poller: Long,
            fd: Int,
            token: Int,
            watch: Int,
        ): Int = 0.also { changed += fd to token }

        override fun remove(
            poller: Long,
            fd: Int,
        ): Int = 0.also { taken += fd }

        override fun wait(
            poller: Long,
            mode: Int,
            nanos: Long,
        ): Int = 0

        override fun readyAt(
            poller: Long,
            index: Int,
        ): Int = 0

        override fun wake(poller: Long): Int = 0

        override fun close(poller: Long) = Unit
    }

    @Test
    fun aDescriptorNumberThatChangedHandsBelongsToTheTokenAddedLast() {
        val kernel = Kernel()
        val poller = QnetPoller(kernel)
        assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { NUMBER }), 3))
        assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { NUMBER }), 9))
        assertIs<PollerAnswer.Refused>(poller.interest(3, WriteInterest.Wanted))
        poller.remove(3)
        assertEquals(emptyList(), kernel.changed, "the first link's interest was set on the second")
        assertEquals(emptyList(), kernel.taken, "the second link was taken off with the first one's token")
        assertSame(PollerAnswer.Taken, poller.interest(9, WriteInterest.Wanted))
        poller.remove(9)
        assertEquals(listOf(NUMBER to 9), kernel.changed)
        assertEquals(listOf(NUMBER), kernel.taken)
        poller.close()
    }

    private companion object {
        const val NUMBER = 60_000
    }
}
