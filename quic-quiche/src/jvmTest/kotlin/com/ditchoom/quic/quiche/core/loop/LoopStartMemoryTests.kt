package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.edge.TrackedFactory
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.LoopClock
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A loop that could not be started gives back what it had taken, wherever the start failed: its memory and its poller. */
class LoopStartMemoryTests {
    private val factory = TrackedFactory()
    private val planted = IOException("too many open files")

    /** This process's native stack, its poller opened as [opened] says. */
    private class Kernel(
        private val real: NetShim,
        private val opened: (NetShim, Int) -> Long,
    ) : NetShim by real {
        var opens = 0
            private set
        var closes = 0
            private set

        override fun pollerOpen(capacity: Int): Long {
            opens++
            return opened(real, capacity)
        }

        override fun pollerClose(poller: Long) {
            closes++
            real.pollerClose(poller)
        }
    }

    private fun kernel(opened: (NetShim, Int) -> Long): Kernel {
        assumeNativeStack()
        return Kernel(assertIs<NetStack.Native>(testNetStack).shim, opened)
    }

    private fun set(
        kernel: Kernel,
        clock: LoopClock = VirtualClock(),
    ) = LoopSet(1, clock = clock, stack = NetStack.Native(kernel, (testNetStack as NetStack.Native).waits))

    @Test
    fun aPollerThatThrowsLeavesNoMemoryTaken() {
        val kernel = kernel { _, _ -> throw planted }
        assertSame(planted, assertFailsWith<IOException> { set(kernel).place(factory, StubQuicheApi()) })
        assertEquals(1, kernel.opens)
        assertEquals(0, factory.live())
    }

    @Test
    fun aPollerTheSystemRefusesLeavesNoMemoryTaken() {
        assertIs<Placement.PollerRefused>(set(kernel { _, _ -> REFUSED }).place(factory, StubQuicheApi()))
        assertEquals(0, factory.live())
    }

    @Test
    fun aStartThatFailsAfterThePollerWasOpenedClosesItAndLeavesNoMemoryTaken() {
        val kernel = kernel(NetShim::pollerOpen)
        val broken =
            object : LoopClock by VirtualClock() {
                override fun now() = throw planted
            }
        assertSame(planted, assertFailsWith<IOException> { set(kernel, broken).place(factory, StubQuicheApi()) })
        assertEquals(1, kernel.closes, "the poller stayed open")
        assertEquals(0, factory.live())
    }

    private companion object {
        /** As `qnet` answers a poller the system refused: a small negated code, here "no memory". */
        const val REFUSED = -13L
    }
}
