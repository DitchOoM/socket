@file:OptIn(InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.testkit.contract

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.outcome.Value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Whether a test can make an endpoint's send room run out. The engine says which; the contract asserts what that allows. */
@ExperimentalIoApi
sealed interface FullQueue {
    /**
     * The room is a queue of [bound] datagrams, empty when the rig is made, and nothing takes from it while the contract sends in
     * [undrained]: the dispatcher of the one thread that drains it, or `EmptyCoroutineContext` where only a receive does. The contract
     * asserts that [bound] sends are [DatagramSend.Sent] and the next one is [DatagramSend.Dropped.Full], then that room comes back
     * ([DatagramsRig.awaitRoom]). A queue that is merely slower to drain than a sender is to fill is not this: that is a race.
     */
    @Value
    class CanBeForced(
        val bound: Int,
        val undrained: CoroutineContext,
    ) : FullQueue

    /**
     * The room is the host's (a kernel socket buffer on loopback never fills, because the receiver's drops are silent): the
     * contract asserts the weaker rule that a flood is only ever answered [DatagramSend.Sent] or [DatagramSend.Dropped.Full].
     */
    data object HostDecides : FullQueue

    /**
     * The room can be filled as for [CanBeForced], but this rig cannot see the engine's room event: its queue is the one another rig's
     * endpoint type shares and proves. The contract asserts the full queue and nothing about when room is back.
     */
    @Value
    class CanBeForcedRoomIsAnotherRigs(
        val bound: Int,
        val undrained: CoroutineContext,
    ) : FullQueue
}

/** What a rig's receiver holds of the system's, and how the contract gets it back. */
@ExperimentalIoApi
sealed interface ReceiverPort {
    /** The receiver has no socket of its own (in memory, or datagrams of a connection): closing it frees no port. */
    data object NoneOfItsOwn : ReceiverPort

    /** The receiver is a bound socket. */
    interface Bound : ReceiverPort {
        /**
         * The suspending close of the receiver, for [within] at the most; whether it says that nothing was left open. A receive that is
         * waiting may be held back by the caller meanwhile.
         */
        suspend fun endReceiver(within: Duration): Ended

        /** Binds the receiver's address again and closes that socket; throws what the bind throws. */
        suspend fun bindAgain()
    }

    /** What a suspending close said of the socket. */
    enum class Ended { Clean, StillHeld }
}

/** A pair of datagram endpoints under test: [sender] sends, [receiver] receives what [send] sends. */
@ExperimentalIoApi
interface DatagramsRig {
    /** The endpoint whose sends are under test. */
    val sender: Datagrams

    /** The endpoint that receives what [send] sends. */
    val receiver: Datagrams

    /** The peer the [receiver] must see on a datagram from [sender]. */
    val senderAsSeenByReceiver: SocketAddress

    /** Whether a flood of sends can be made to find the room full. */
    val fullQueue: FullQueue

    /** Whether the [receiver] is a socket whose port can be bound again. */
    val receiverPort: ReceiverPort

    /** Sends [payload] from [sender], addressed to [receiver] (for a one-peer sender it is the fixed peer). */
    fun send(payload: ReadBuffer): DatagramSend

    /**
     * Suspends until the sender's engine has room again after it answered [DatagramSend.Dropped.Full], by the engine's own event
     * (a send queue's low-water wake), never by a delay or a retry. A rig whose room is the receiver's mailbox returns at once: the
     * receive that came before this call was the event. Called only for [FullQueue.CanBeForced].
     */
    suspend fun awaitRoom() = Unit

    /** Ends the rig: closes every endpoint it made. */
    fun close()
}

/**
 * What every [Datagrams] does, whatever carries it: a connected UDP socket, a bound one, in memory. Each engine subclasses it
 * once, saying how to make a [DatagramsRig] ([rig]), and inherits one test per rule:
 *
 * - a send never suspends (it is not a `suspend` function, and a thousand in a row, from code that cannot suspend, answer);
 * - a send borrows the buffer: it leaves the caller's position where it was, so the same buffer can be sent again;
 * - when the room is full the answer is [DatagramSend.Dropped.Full], never a wait and never an exception;
 * - a payload past [Datagrams.maxPayload] is [DatagramSend.Dropped.TooBig], and one at the limit is not;
 * - a send on a closed endpoint is [DatagramSend.Dropped.Closed];
 * - a suspending close that says `Clean` has given the port back, also when a receive was waiting: it can be bound again at once;
 * - every received datagram carries its peer;
 * - a received datagram is lent to the block that received it: using it after the block throws [LentAfterScope], and `copy()`
 *   keeps the bytes.
 *
 * The checks run under JUnit 4 and JUnit 5 alike: each test carries both frameworks' annotation.
 */
@ExperimentalIoApi
abstract class DatagramsContract {
    /** A fresh pair of endpoints for every test. */
    protected abstract suspend fun rig(): DatagramsRig

    /** The payloads a test made, freed when it ends: memory that is not garbage collected (wasm) must go back. */
    private val made = mutableListOf<ReadBuffer>()

    private suspend fun withRig(body: suspend (DatagramsRig) -> Unit) {
        val rig = rig()
        try {
            body(rig)
        } finally {
            rig.close()
            made.forEach { it.freeIfNeeded() }
            made.clear()
        }
    }

    private fun payloadOf(
        size: Int,
        fill: Byte,
    ): ReadBuffer {
        val buffer = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { buffer.writeByte(fill) }
        buffer.resetForRead()
        made += buffer
        return buffer
    }

    /** From a function that cannot suspend: if `send` could, this would not compile. */
    private fun sendWithoutSuspending(
        rig: DatagramsRig,
        payload: ReadBuffer,
    ): DatagramSend = rig.send(payload)

    @Test
    @JupiterTest
    fun aSendNeverSuspendsAndAlwaysAnswers() =
        runTest {
            withRig { rig ->
                val payload = payloadOf(32, 1)
                repeat(1_000) {
                    val answer = sendWithoutSuspending(rig, payload)
                    assertTrue(answer === DatagramSend.Sent || answer === DatagramSend.Dropped.Full, "a send answered $answer")
                }
            }
        }

    @Test
    @JupiterTest
    fun aSendBorrowsTheBufferAndLeavesItsPosition() =
        runTest {
            withRig { rig ->
                val payload = payloadOf(16, 7)
                val before = payload.position()
                val first = sendWithoutSuspending(rig, payload)
                assertEquals(before, payload.position(), "a send moved the caller's position")
                assertEquals(16, payload.remaining(), "a send consumed the caller's bytes")
                val second = sendWithoutSuspending(rig, payload)
                assertEquals(before, payload.position(), "a second send moved the caller's position")
                assertTrue(first === DatagramSend.Sent || first === DatagramSend.Dropped.Full)
                assertTrue(second === DatagramSend.Sent || second === DatagramSend.Dropped.Full)
            }
        }

    @Test
    @JupiterTest
    fun aFullQueueAnswersFullAndNeverWaits() =
        runTest {
            withRig { rig ->
                val payload = payloadOf(64, 2) // borrowed by every send: one buffer serves them all
                when (val queue = rig.fullQueue) {
                    is FullQueue.CanBeForced -> {
                        assertFullAfter(queue.bound, queue.undrained, rig, payload)
                        // Room comes back as the receiver takes a datagram, and as the engine drains its own queue: Full is a state
                        // of the moment, not an end. The rig names the engine's event, awaited once; then one send is asserted.
                        receiveOne(rig) { it.copy() }.freeIfNeeded()
                        withContext(kotlinx.coroutines.Dispatchers.Default) { rig.awaitRoom() }
                        assertSame(DatagramSend.Sent, sendWithoutSuspending(rig, payload), "a send after room was made")
                    }
                    is FullQueue.CanBeForcedRoomIsAnotherRigs -> assertFullAfter(queue.bound, queue.undrained, rig, payload)
                    FullQueue.HostDecides ->
                        repeat(FLOOD) {
                            val answer = sendWithoutSuspending(rig, payload)
                            assertTrue(answer === DatagramSend.Sent || answer === DatagramSend.Dropped.Full, "a flood answered $answer")
                        }
                }
            }
        }

    /** One step in [undrained], which holds what drains the queue until the last answer is in. */
    private suspend fun assertFullAfter(
        bound: Int,
        undrained: CoroutineContext,
        rig: DatagramsRig,
        payload: ReadBuffer,
    ) = withContext(undrained) {
        repeat(bound) { assertSame(DatagramSend.Sent, sendWithoutSuspending(rig, payload), "send ${it + 1} of the $bound that fit") }
        assertSame(DatagramSend.Dropped.Full, sendWithoutSuspending(rig, payload), "the send after the $bound that fit")
    }

    @Test
    @JupiterTest
    fun aPayloadPastTheLimitIsTooBig() =
        runTest {
            withRig { rig ->
                val limit = rig.sender.maxPayload.toIntOrThrow()
                assertSame(DatagramSend.Dropped.TooBig, sendWithoutSuspending(rig, payloadOf(limit + 1, 3)))
                assertSame(DatagramSend.Dropped.TooBig, sendWithoutSuspending(rig, payloadOf(limit + 1000, 3)))
            }
        }

    @Test
    @JupiterTest
    fun aSendOnAClosedEndpointIsClosed() =
        runTest {
            withRig { rig ->
                rig.sender.close()
                assertSame(DatagramSend.Dropped.Closed, sendWithoutSuspending(rig, payloadOf(8, 4)))
                rig.sender.close() // closing again is harmless
            }
        }

    @Test
    @JupiterTest
    fun aPortCanBeBoundAgainOnceTheSuspendingCloseReturned() =
        runTest {
            withRig { rig ->
                when (val port = rig.receiverPort) {
                    ReceiverPort.NoneOfItsOwn -> Unit
                    is ReceiverPort.Bound ->
                        withContext(kotlinx.coroutines.Dispatchers.Default) {
                            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { rig.receiver.receive { } }
                            assertSame(ReceiverPort.Ended.Clean, port.endReceiver(RELEASE_LIMIT), "nothing held the receiver")
                            port.bindAgain()
                            waiting.join()
                        }
                }
            }
        }

    /** The waiting receive ends only when it is let go, so a close that does not wait for it cannot say that the port is free. */
    @Test
    @JupiterTest
    fun aCloseWhoseReceiverIsHeldBackDoesNotSayThatThePortIsFree() =
        runTest {
            withRig { rig ->
                when (val port = rig.receiverPort) {
                    ReceiverPort.NoneOfItsOwn -> Unit
                    is ReceiverPort.Bound ->
                        withContext(kotlinx.coroutines.Dispatchers.Default) {
                            val held = HeldBack()
                            val waiting = launch(held, start = CoroutineStart.UNDISPATCHED) { rig.receiver.receive { } }
                            // Where the engine closes the socket without the receiver (NIO, Node) it says Clean, and that must be true.
                            try {
                                when (port.endReceiver(HELD_LIMIT)) {
                                    ReceiverPort.Ended.Clean -> port.bindAgain()
                                    ReceiverPort.Ended.StillHeld -> Unit
                                }
                            } finally {
                                held.letGo()
                            }
                            waiting.join()
                            assertSame(ReceiverPort.Ended.Clean, port.endReceiver(RELEASE_LIMIT), "the receiver was let go")
                            port.bindAgain()
                        }
                }
            }
        }

    /** Keeps what is dispatched to it until it is let go: a receiver whose thread is busy with something else. */
    private class HeldBack : CoroutineDispatcher() {
        private val kept = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            // Refused once it was let go: then there is nothing to keep it for.
            if (kept.trySend(block).isFailure) {
                kotlinx.coroutines.Dispatchers.Default
                    .dispatch(context, block)
            }
        }

        fun letGo() {
            kept.close()
            while (true) {
                val block = kept.tryReceive().getOrNull() ?: return
                kotlinx.coroutines.Dispatchers.Default
                    .dispatch(EmptyCoroutineContext, block)
            }
        }
    }

    @Test
    @JupiterTest
    fun everyReceivedDatagramCarriesItsPeer() =
        runTest {
            withRig { rig ->
                assertSame(DatagramSend.Sent, sendWithoutSuspending(rig, payloadOf(5, 9)))
                val received = receiveOne(rig) { datagram -> Seen(datagram.peer, datagram.payload.remaining) }
                assertEquals(rig.senderAsSeenByReceiver, received.peer)
                assertEquals(5, received.size)
            }
        }

    @Test
    @JupiterTest
    fun aReceivedDatagramIsLentToItsBlockOnly() =
        runTest {
            withRig { rig ->
                assertSame(DatagramSend.Sent, sendWithoutSuspending(rig, payloadOf(4, 5)))
                // The block hands out everything it was lent: the datagram, its bytes, and a copy it is entitled to keep.
                val out = receiveOne(rig) { datagram -> Escaped(datagram, datagram.payload, datagram.copy()) }
                assertEquals(4, out.kept.remaining(), "copy() keeps the bytes past the block")
                out.kept.freeIfNeeded()
                assertFailsWith<LentAfterScope> { out.datagram.payload.remaining }
                assertFailsWith<LentAfterScope> { out.datagram.peer }
                assertFailsWith<LentAfterScope> { out.bytes.copy() }
            }
        }

    private class Escaped(
        val datagram: ReceivedDatagram,
        val bytes: Lent,
        val kept: ReadBuffer,
    )

    private data class Seen(
        val peer: SocketAddress,
        val size: Int,
    )

    private suspend fun <R : Any> receiveOne(
        rig: DatagramsRig,
        block: (ReceivedDatagram) -> R,
    ): R =
        withContext(kotlinx.coroutines.Dispatchers.Default) {
            val result = withTimeoutOrNull(RECEIVE_TIMEOUT_MS) { rig.receiver.receive { block(it) } } ?: fail("no datagram arrived")
            when (result) {
                is DatagramReceipt.Received -> result.value
                is DatagramReceipt.Closed -> fail("the receiver closed before the datagram arrived: ${result.end}")
            }
        }

    private companion object {
        const val FLOOD = 100_000
        const val RECEIVE_TIMEOUT_MS = 10_000L

        /** Far more than a socket nobody holds needs. */
        val RELEASE_LIMIT = 10.seconds

        /** How long the close of a held socket waits: it always runs out where the receiver holds the socket. */
        val HELD_LIMIT = 200.milliseconds
    }
}
