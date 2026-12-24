package com.ditchoom.io.loop

import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedChannelException
import java.nio.channels.Pipe
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A channel closed under the loop is refused by name, never thrown out of the pass, and the others are watched on. */
class SelectorRefusalTests {
    private val pipes = ArrayList<Pipe>()
    private val poller = SelectorPoller(selectedKeysOfThisRuntime())

    @AfterTest
    fun close() {
        poller.close()
        for (p in pipes) {
            p.source().close()
            p.sink().close()
        }
    }

    private fun pipe(): Pipe = Pipe.open().also { it.source().configureBlocking(false) }.also { pipes += it }

    @Test
    fun aClosedChannelIsRefusedAndTheOthersAreWatched() {
        val gone = pipe().also { it.source().close() }
        assertIs<ClosedChannelException>(assertIs<PollerAnswer.Refused>(poller.add(SocketRef(gone.source()), 3)).failure)
        poller.remove(3)
        othersAreWatched()
    }

    @Test
    fun aChannelClosedAfterItWasAddedTakesNoInterest() {
        val gone = pipe()
        assertSame(PollerAnswer.Taken, poller.add(SocketRef(gone.source()), 3))
        gone.source().close()
        assertIs<CancelledKeyException>(assertIs<PollerAnswer.Refused>(poller.interest(3, WriteInterest.Wanted)).failure)
        poller.remove(3)
        othersAreWatched()
    }

    private fun othersAreWatched() {
        val other = pipe()
        assertSame(PollerAnswer.Taken, poller.add(SocketRef(other.source()), 3))
        other.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
        val ready = ReadyTokens(4)
        assertEquals(WakeCause.Readable, poller.await(NextDue.None, ready, Nanos(0L)))
        assertEquals(3, ready.tokenAt(0))
    }
}
