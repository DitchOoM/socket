@file:OptIn(
    ExperimentalAtomicApi::class,
    ExperimentalDatagramApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalCoroutinesApi::class,
    WaitsWithoutBound::class,
)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.udp.LentDrops
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * When a closed pump's channel is free, with the threads its coroutines run on held: the test gives each turn, so every order here is the
 * one written down. A machine that gives those threads no turn for seconds is the same order.
 */
class LentPumpEndTests {
    /** Its coroutines wait, one for a datagram and one for something to send: the close needs no thread but its own. */
    @Test
    fun aPumpWhoseCoroutinesWaitHasEndedWhenItsCloseReturns() {
        val rig = Rig()
        rig.pump.close()
        assertTrue(claimable(rig.channel), "the channel is free with no turn given")
        rig.turns.giveAll()
    }

    /** What the loop put in the outbox while the pump's sender waited is sent by the close, and the channel is free after it. */
    @Test
    fun whatAWaitingSenderHoldsIsSentBeforeTheChannelIsFree() {
        val rig = Rig()
        rig.offer()
        rig.pump.close()
        assertEquals(1, rig.channel.sent, "the last datagram")
        assertTrue(claimable(rig.channel), "the channel is free with no turn given")
        rig.turns.giveAll()
    }

    /**
     * The sender was given its turn before the close and the thread has not come yet: the close cannot take the turn back, and says so at
     * its bound. The channel is free once that turn is over.
     */
    @Test
    fun aTurnThatIsOnItsWayIsToldByTheClose() =
        recordedTest {
            val rig = Rig()
            rig.offer()
            rig.pump.offered()
            rig.pump.close()
            assertFalse(claimable(rig.channel), "a thread is about to be inside the channel")

            val clock = HandClock()
            val letGo = async(start = CoroutineStart.UNDISPATCHED) { rig.hold.letGo(clock.clocks()) }
            clock.advance(1.seconds)
            assertFalse(letGo.isCompleted, "within the bound the close waits")
            clock.advance(1.seconds)
            assertSame(LetGo.StillHeld, letGo.await())

            rig.turns.giveAll()
            assertEquals(1, rig.channel.sent, "the last datagram")
            assertSame(LetGo.Free, rig.hold.letGo(clock.clocks()))
            assertTrue(claimable(rig.channel), "the turn is over")
        }

    /**
     * A connect that failed while a thread was inside the channel answers at the bound of a close, and until that thread left the next connect
     * or serve is refused at once: neither waits for the thread.
     */
    @Test
    fun aConnectThatFailedWaitsNoLongerThanACloseAndTheNextIsRefusedAtOnce() =
        recordedTest {
            val rig = Rig()
            rig.offer()
            rig.pump.offered()
            rig.pump.close()
            val clock = HandClock()
            rig.claim.entryFailed()
            val waits = async(start = CoroutineStart.UNDISPATCHED) { rig.claim.letGo(clock.clocks()) }
            clock.advance(2.seconds)
            runCurrent()
            assertTrue(waits.isCompleted, "the connect that failed answers")
            assertSame(LetGo.StillHeld, waits.await())
            assertSame(Claimed.InUse, LentChannels.claim(rig.channel), "the next is told, at once")

            rig.turns.giveAll()
            assertTrue(claimable(rig.channel), "the turn is over")
        }

    /**
     * A caller with no dispatcher of its own is resumed on another thread. Its cancel ends the wait before the channel is free, and one that
     * comes while that resume is on its way ends it too, once: the claim lets go in both orders.
     */
    @Test
    fun aWaitThatIsCancelledAroundTheLettingGoEndsOnce() =
        recordedTest {
            for (cancelledFirst in listOf(true, false)) {
                val lent = assertIs<Claimed.Lent>(LentChannels.claim(SilentChannel())).channel
                val ends = AtomicInt(0)
                val waits =
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        try {
                            lent.claim.awaitReleased()
                        } finally {
                            ends.incrementAndFetch()
                        }
                    }
                if (cancelledFirst) waits.cancelAndJoin()
                lent.claim.entryFailed()
                waits.cancelAndJoin()
                assertEquals(1, ends.load(), "cancelled first: $cancelledFirst")
                lent.claim.awaitReleased()
            }
        }

    /** What a close reports of a channel that is still held: one item more, beside what the connection left. */
    @Test
    fun aHeldChannelIsOneMoreItemOfTheReport() {
        val at = Where.Link("quic#t")
        assertEquals(emptyList(), emptyList<Unfinished>().plusHeld(LetGo.Free) { at })
        val told = emptyList<Unfinished>().plusHeld(LetGo.StillHeld) { at }.single()
        assertEquals(at, told.at)
        assertSame(UnfinishedWhy.LimitReached, told.why)
    }

    /** A close and a wait for the end may both find the channel held: the observer hears it from the first. */
    @Test
    fun aHeldChannelIsToldOnce() {
        val rig = Rig()
        var told = 0
        rig.hold.tellOnce(LetGo.Free) { told++ }
        assertEquals(0, told, "a free channel is nothing to tell")
        repeat(2) { rig.hold.tellOnce(LetGo.StillHeld) { told++ } }
        assertEquals(1, told)
        rig.pump.close()
    }

    /**
     * The close runs in the loop's pass. The pump's news wakes nothing in place, and a send that asks the loop for more is taken by the
     * sender's own run, once: neither goes back into the pass that closes.
     */
    @Test
    fun theCloseRunsEachEndOnceAndNothingAfterIt() {
        val rig = Rig()
        rig.offer()
        rig.offer()
        rig.channel.onSend = { rig.pump.offered() }
        rig.pump.close()
        assertEquals(2, rig.channel.sent, "each datagram once")
        assertEquals(1, rig.channel.deepest, "no send inside a send")
        rig.pump.close()
        rig.turns.giveAll()
        assertEquals(2, rig.channel.sent)
        assertTrue(claimable(rig.channel))
    }

    /** A pump that runs over a channel nothing arrives on, its coroutines waiting. */
    private class Rig {
        val channel = SilentChannel()
        val turns = HeldTurns()
        private val lent = lentChannelOf(channel)
        val claim = lent.claim
        private val drops = LentDrops()
        val hold = ChannelHold.Lent(claim, drops)
        val pump: LentPump

        init {
            claim.slotsMade(lentSlotsOf(leakedMemory()))
            pump = LentPump(lent, LentPeers.Every, assertIs<Start.Taken>(claim.start()).slots, drops, wake = {}, threads = turns)
            turns.giveAll()
        }

        fun offer() {
            val payload = BufferFactory.Default.allocate(1.bytes)
            payload.writeByte(1)
            payload.resetForRead()
            pump.outbox.fillNext(payload, 1)
            pump.outbox.publish(1, PEER)
        }
    }

    /** Threads that run nothing until they are told to. */
    private class HeldTurns : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
        }

        fun giveAll() {
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
    }

    private class SilentChannel : AnyPeerDatagramChannel {
        var sent = 0
        var deepest = 0
        var onSend: () -> Unit = {}
        private var inside = 0
        override val localAddress: SocketAddress = PEER
        override val isOpen: Boolean get() = true
        override val capabilities: DatagramCapabilities = DatagramCapabilities { }
        override val maxPayload: ByteCount get() = 1_200.bytes
        override val delivery: DatagramDelivery = DatagramDelivery.Raw

        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = awaitCancellation()

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend {
            sent++
            deepest = maxOf(deepest, ++inside)
            onSend()
            inside--
            return DatagramSend.Sent
        }

        override fun close() = Unit
    }

    private companion object {
        val PEER = SocketAddress(IpAddress(LENT_LOOPBACK), Port(1))
    }
}
