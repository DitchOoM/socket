package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.FlowControl
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.core.testing.withDescriptorsAbove127
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.skipOnMissingNativeLib
import com.ditchoom.socket.testkit.flight.StateNotes
import com.ditchoom.socket.testkit.flight.captureNow
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A pool buffer that counts how often it went back. */
internal class Tracked(
    val id: Int,
    val inner: PlatformBuffer,
) : PlatformBuffer by inner {
    val frees = AtomicInteger()

    override fun freeNativeMemory() {
        frees.incrementAndGet()
        inner.freeNativeMemory()
    }
}

/** The connection's pool, every buffer it makes [Tracked], numbered in the order made. */
internal class TrackingFactory(
    private val inner: BufferFactory = BufferFactory.network(),
) : BufferFactory by inner {
    val made = ConcurrentLinkedQueue<Tracked>()
    private val ids = AtomicInteger()

    override fun allocate(
        size: Int,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Tracked(ids.getAndIncrement(), inner.allocate(size, byteOrder)).also { made += it }

    /** Every buffer made, by id: its size and how often it went back; one never back is still out. */
    fun report(): String {
        val all = made.toList()
        val out = all.filter { it.frees.get() == 0 }
        val twice = all.filter { it.frees.get() > 1 }
        return "${all.size} pool buffers made, ${out.size} still out, ${twice.size} went back more than once\n" +
            "out: ${out.joinToString { "#${it.id} (${it.capacity} B)" }}\n" +
            "back more than once: ${twice.joinToString { "#${it.id} ${it.frees.get()}x" }}"
    }
}

/** Where a test body is, for its failure's state notes. */
internal class BodyStep {
    @Volatile
    var now: String = "starting"
}

/** Adds the client send side's live state to the evidence if the test fails or stalls: the stream, its pool, the test's step. */
internal fun noteSendSide(
    send: QuicSendStream,
    pool: TrackingFactory,
    step: BodyStep,
) {
    StateNotes.add("test step") { step.now }
    StateNotes.add("client send stream") { (send as CoreSendStream).report() }
    StateNotes.add("client pool buffers") { pool.report() }
}

/**
 * The public lent-buffer send on the real loop: a refused buffer comes back whole and untouched, a buffer handed over
 * goes back to the pool exactly once, after quiche took it, and a send cancelled while it waits for room returns its
 * buffer to the pool exactly once and queues none of it.
 */
class LentSendTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSendAfterOurFinIsRefusedWithTheSameBufferUntouched() =
        withStuckPeer { send ->
            if (send.tryFinish() !== StreamSend.Sent) fail("the FIN was not asked for")
            val lent = filled(send, 1_024)
            val refused = send.trySend(lent) as? LentSend.NotSent ?: fail("a send after our FIN was taken")
            assertSame(lent.bytes, refused.lent.bytes, "the refusal hands back the buffer it was given")
            assertEquals(StreamSend.NotSent.Finished, refused.why)
            assertEquals(0, refused.lent.bytes.position(), "the refused buffer's position is where it was")
            assertEquals(1_024, refused.lent.bytes.remaining())
            assertEquals(0, (lent.bytes as Tracked).frees.get(), "a refused buffer is the caller's: the stream did not free it")
            lent.bytes.freeIfNeeded()
        }

    @Test
    fun aSendIntoAFullQueueIsRefusedWithTheSameBufferUntouched() =
        withStuckPeer { send ->
            val refused = fillTheQueue(send)
            assertTrue(refused.why is StreamSend.NotSent.WindowFull, "the queue was full: ${refused.why}")
            assertEquals(0, refused.lent.bytes.position())
            assertEquals(FILL, refused.lent.bytes.remaining())
            assertEquals(0, (refused.lent.bytes as Tracked).frees.get())
            refused.lent.bytes.freeIfNeeded()
        }

    /**
     * The interleaving is forced, not looped for: the queue is full and the peer reads nothing, the send is seen parked
     * waiting for room, and only then is it cancelled.
     */
    @Test
    fun aSendCancelledWhileItWaitsForRoomReturnsItsBufferExactlyOnce() =
        withStuckPeer { send ->
            fillTheQueue(send).lent.bytes.freeIfNeeded()
            val core = send as CoreSendStream
            val outbox = core.outbox as StreamOutbox
            val queued = outbox.queuedEver()
            val lent = filled(send, 1_024)
            val sending = launch(Dispatchers.Default) { send.send(lent, WritePolicy.UntilClosed) }
            withTimeout(10.seconds) { while (core.gate.now() !is OutboxSender.Waiting) yield() }
            sending.cancelAndJoin()
            assertEquals(1, (lent.bytes as Tracked).frees.get(), "the cancelled send returned its buffer once")
            assertEquals(queued, outbox.queuedEver(), "the cancelled send queued none of its bytes")
        }

    @Test
    fun everyBufferHandedOverGoesBackOnceAndTheBytesArriveInOrderWithCopiedOnes() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(LentSendTests::class) {
                    withCoreServer(onConnection = { core ->
                        core.public().handleStreams { incoming ->
                            val stream = incoming as QuicStream
                            StateNotes.add("server echo send stream") { (stream.send as CoreSendStream).report() }
                            stream.receive.readEach { if (stream.send.write(it) !== StreamWrite.Written) fail("no echo") }
                            stream.send.finish()
                        }
                    }) { server ->
                        val pool = TrackingFactory()
                        val client = connectCore(server.port, loops = loops, factory = pool).connection.public()
                        val stream = client.openStream().getOrElse { fail("not opened: $it") }
                        val step = BodyStep()
                        noteSendSide(stream.send, pool, step)
                        val expected = ByteArray(ROUNDS * (LENT + COPIED)) { (it * 31 + 7).toByte() }
                        val got = ReceivedBytes(expected.size)
                        StateNotes.add("client echo reader") { "${got.size} of ${expected.size} echoed bytes read" }
                        val echoed =
                            async(Dispatchers.Default) {
                                stream.receive.readEach { got.add(it) }
                                got.toByteArray()
                            }
                        val handed = CopyOnWriteArrayList<Tracked>()
                        StateNotes.add("lent buffers handed over, by round") {
                            handed.withIndex().joinToString("\n") { (round, it) -> "round $round: #${it.id}, went back ${it.frees.get()}x" }
                        }
                        var at = 0
                        bounded(ECHO_BOUND, "the lent sends and their echo") {
                            repeat(ROUNDS) { round ->
                                step.now = "round $round of $ROUNDS: lending and handing over $LENT B"
                                val lent = stream.send.lend(LENT)
                                lent.bytes.writeBytes(expected, at, LENT)
                                lent.bytes.resetForRead()
                                at += LENT
                                handed += lent.bytes as Tracked
                                if (stream.send.send(lent) !== LentSend.Sent) fail("a lent buffer was refused")
                                step.now = "round $round of $ROUNDS: writing $COPIED copied B"
                                val copied = BufferFactory.network().allocate(COPIED)
                                copied.writeBytes(expected, at, COPIED)
                                copied.resetForRead()
                                at += COPIED
                                if (stream.send.write(copied) !== StreamWrite.Written) fail("a copied write was refused")
                                copied.freeIfNeeded()
                            }
                            step.now = "finishing: waiting for quiche to take our FIN"
                            assertEquals(StreamWrite.Written, stream.send.finish())
                            step.now = "awaiting the whole echo"
                            assertEquals(listOf(1), handed.map { it.frees.get() }.distinct(), "every buffer handed over went back once")
                            assertSameBytes(expected, echoed.await())
                        }
                        client.close()
                    }
                }
            }
        }

    /**
     * A stream to a peer that never reads and lets this side send [PEER_WINDOW] bytes, so quiche takes that much and no
     * more, and the stream's queue fills and stays full.
     */
    private fun withStuckPeer(body: suspend CoroutineScope.(QuicSendStream) -> Unit) =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(LentSendTests::class) {
                    val stuck = coreTestOptions.copy(flowControl = FlowControl(initialMaxStreamDataBidiRemote = PEER_WINDOW))
                    withCoreServer(options = stuck, onConnection = { core ->
                        core.public().handleStreams { awaitCancellation() }
                    }) { server ->
                        val pool = TrackingFactory()
                        val client = connectCore(server.port, loops = loops, factory = pool).connection.public()
                        val stream = client.openStream().getOrElse { fail("not opened: $it") }
                        noteSendSide(stream.send, pool, BodyStep().also { it.now = "the test's own body, on a peer that reads nothing" })
                        body(stream.send)
                        client.close()
                    }
                }
            }
        }

    /**
     * [block], bounded: past [bound] the evidence is written while [block] still waits, its state notes included, and
     * only then does the test fail, which cancels it.
     */
    private suspend fun <T> bounded(
        bound: Duration,
        what: String,
        block: suspend CoroutineScope.() -> T,
    ): T =
        coroutineScope {
            val watch =
                launch {
                    delay(bound)
                    captureNow("$what still waits after $bound")
                    fail("$what did not finish within $bound")
                }
            try {
                block()
            } finally {
                watch.cancel()
            }
        }

    /** A compact verdict: a whole-array message is megabytes, too large for a test report to carry. */
    private fun assertSameBytes(
        expected: ByteArray,
        actual: ByteArray,
    ) {
        val same = minOf(expected.size, actual.size)
        val differing = (0 until same).indexOfFirst { expected[it] != actual[it] }
        assertTrue(
            expected.size == actual.size && differing == -1,
            "expected ${expected.size} B, got ${actual.size} B; the first differing index is ${if (differing == -1) same else differing}",
        )
    }

    /** Hands over lent buffers until the queue refuses one: the peer reads nothing, so it fills and stays full. */
    private fun fillTheQueue(send: QuicSendStream): LentSend.NotSent {
        repeat(MAX_FILLS) {
            when (val sent = send.trySend(filled(send, FILL))) {
                is LentSend.Sent -> Unit
                is LentSend.NotSent -> return sent
            }
        }
        fail("the queue never filled")
    }

    private fun filled(
        send: QuicSendStream,
        size: Int,
    ): LentBuffer =
        send.lend(size).also { lent ->
            repeat(size) { lent.bytes.writeByte(it.toByte()) }
            lent.bytes.resetForRead()
        }

    private companion object {
        const val FILL = 16_384
        const val PEER_WINDOW = 16_384L
        const val MAX_FILLS = 100_000
        const val ROUNDS = 200
        const val LENT = 3_000
        const val COPIED = 700
        val ECHO_BOUND = 60.seconds
    }
}
