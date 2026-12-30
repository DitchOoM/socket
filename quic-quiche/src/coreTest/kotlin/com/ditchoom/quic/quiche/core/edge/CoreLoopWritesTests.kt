@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** What the loop's own steps write leaves once, at the end of the pass that ran them, whatever the host's rule for other callers. */
class CoreLoopWritesTests {
    private val loops = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)
    private val pair = LoopSet(2, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)

    /**
     * Neither end ends the connection for being idle. These tests are about what a write does to the loop, not about a quiet
     * connection: a step that holds the loop on a slow or paged-out machine (this class's 4 MiB buffer is filled byte by byte)
     * leaves the peer unanswered, and a real-time idle limit would then fail a test for the speed of the machine it ran on.
     * Each test is bounded by its own 60 s instead.
     */
    private val options = coreTestOptions.withIdleTimeout(IdleTimeout.Never)

    @AfterTest
    fun closeLoops() {
        loops.close()
        pair.close()
    }

    /** The datagrams of each of the loop's sends since [clear]. Loop thread. */
    private class SendLog(
        private val real: EndpointLinks,
    ) : EndpointLinks by real {
        val datagrams = ArrayList<Int>()

        fun clear() = datagrams.clear()

        override fun send(batch: SendBatch): BatchSent {
            datagrams += batch.pending
            return real.send(batch)
        }
    }

    private fun run(body: suspend CoroutineScope.(Int) -> Unit) =
        recordedBlocking {
            withCoreServer(
                realClock,
                options = options.forServer(),
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, clocks = realClock.clocks),
                sends = SendRule.InPlace,
                onConnection = { core -> core.public().acceptEachStream { echoOrCount(this as QuicStream) } },
            ) { server -> withTimeout(60.seconds) { body(server.port) } }
        }

    private val counted = CompletableDeferred<Int>()

    /** Echoes a stream whose bytes begin with [ECHO]; counts the bytes of any other until it ends. */
    private suspend fun echoOrCount(stream: QuicStream) {
        val reply = BufferPool.io.allocate((64 * 1024).bytes)
        var total = 0
        var echoes = true
        try {
            while (true) {
                val more =
                    stream.receive.seam
                        .read(READ) {
                            if (total == 0) echoes = it.get(it.position()) == ECHO
                            total += it.remaining()
                            reply.resetForWrite()
                            if (echoes) reply.write(it) else it.position(it.limit())
                        }.fold({ true }, { false })
                if (!more) break
                reply.resetForRead()
                if (echoes) stream.send.seam.write(reply, policy = WRITE)
            }
        } finally {
            // The write copies what it is given: the buffer stays the handler's, and goes back to its pool.
            reply.freeNativeMemory()
        }
        if (!echoes) counted.complete(total)
    }

    private fun bytes(
        size: Int,
        first: Byte = ECHO,
    ): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(first) }
            resetForRead()
        }

    private suspend fun QuicConnection.openOrFail(): QuicStream = open().getOrElse { fail("$it") }

    private suspend fun QuicStream.awaitEcho(size: Int) {
        var got = 0
        while (got < size) {
            receive.seam
                .read(READ) {
                    got += it.remaining()
                    it.position(it.limit())
                }.fold({ }, { fail("the stream ended: $it") })
        }
    }

    /**
     * On real sockets and the machine's clock, what a step itself does: it sends nothing and enters no connection. How much of
     * what it wrote one pass may send is the pacer's and the congestion window's, which the machine's speed moves; that all of
     * it leaves in the step's own pass is asserted on time that stands still, below.
     */
    @Test
    fun aStepThatWritesSendsNothingItself() =
        run { port ->
            val logs = ArrayList<SendLog>()
            val client = connectCore(realClock, port, loops = loops, options = options) { real -> SendLog(real).also { logs += it } }
            val c = client.connection.public()
            val log = logs.single()
            withContext(c.dispatcher) {
                val streams = List(STREAMS) { c.openOrFail() }
                for (s in streams) {
                    s.send.seam.writeAndFree(bytes(MESSAGE), policy = WRITE)
                    s.awaitEcho(MESSAGE)
                }
                val inPlace = client.conn.counts.enteredInPlace
                log.clear()
                coroutineScope {
                    for (s in streams) {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            s.send.seam.writeAndFree(bytes(MESSAGE), policy = WRITE)
                            s.awaitEcho(MESSAGE)
                        }
                    }
                    assertEquals(emptyList(), log.datagrams.toList(), "a step sends nothing itself")
                }
                assertEquals(inPlace, client.conn.counts.enteredInPlace, "no step entered the connection itself")
            }
        }

    /**
     * Sixty streams write in one step of a pass, on virtual time that stands still in it: nothing leaves before the step ends,
     * and the server gets every byte from what left in that pass alone. Whatever the client sends in a later pass, the link
     * keeps, so a byte left over for one never arrives. The connection is at rest before the step: nothing of the warm-up
     * is owed.
     */
    @Test
    fun whatAStepsStreamsWriteLeavesTogetherInThePassThatRanIt() =
        VirtualPair.with(options.withPmtuDiscovery(PmtuDiscovery.Off)) { pair ->
            var arrived = 0
            val server = pair.accept().public()
            val serving = launch { server.acceptEachStream { (this as QuicStream).receive.seam.readEach { arrived += it.remaining() } } }
            try {
                val c = pair.client.connection.public()
                val streams = ArrayList<QuicStream>()
                val opening = launch(c.dispatcher) { repeat(STREAMS) { streams += c.openOrFail() } }
                pair.runUntil { opening.isCompleted }
                pair.runFor(1.seconds)
                val step = launch(c.dispatcher) { writeInOneStep(pair, streams) }
                pair.runUntil { step.isCompleted }
                pair.runFor(1.seconds)
                assertEquals(STREAMS * MESSAGE, arrived, "the server got from the step's pass what the step wrote")
            } finally {
                serving.cancel()
            }
        }

    /** One step on the client's loop: writes on each of [streams]; from then on the link carries only what leaves in this pass. */
    private suspend fun writeInOneStep(
        pair: VirtualPair,
        streams: List<QuicStream>,
    ) {
        val loop = pair.client.loop.counts
        val pass = loop.passes
        val sent = pair.sent.size
        pair.forge = { end, datagram ->
            if (end == End.Client && loop.passes != pass) pair.hold(End.Client)
            datagram
        }
        for (s in streams) assertIs<StreamWrite.Written>(s.send.seam.writeAndFree(bytes(MESSAGE), policy = WRITE))
        assertEquals(pass, loop.passes, "the writes were one step of one pass")
        assertEquals(sent, pair.sent.size, "nothing leaves before the step ends")
    }

    @Test
    fun aWriteOnAnotherConnectionFromALoopsThreadIsThatConnectionsLoopsToSend() =
        run { port ->
            for (set in listOf(loops, pair)) {
                val a = connectCore(realClock, port, loops = set, options = options).connection.public()
                val other = connectCore(realClock, port, loops = set, options = options)
                val b = other.connection.public()
                val s = b.openOrFail()
                s.send.seam.writeAndFree(bytes(MESSAGE), policy = WRITE)
                s.awaitEcho(MESSAGE)
                withContext(a.dispatcher) {
                    val inPlace = other.conn.counts.enteredInPlace
                    repeat(50) {
                        s.send.seam.writeAndFree(bytes(MESSAGE), policy = WRITE)
                        s.awaitEcho(MESSAGE)
                    }
                    assertEquals(inPlace, other.conn.counts.enteredInPlace, "a loop's thread entered another connection")
                }
            }
        }

    @Test
    fun aWriteLargerThanTheRoomWaitsWithoutHoldingTheLoop() =
        run { port ->
            val c = connectCore(realClock, port, loops = loops, options = options).connection.public()
            // Filled here, on the test's own thread: filled in the step it would be the loop's thread that spends seconds on it.
            val large = bytes(LARGE)
            try {
                withContext(c.dispatcher) {
                    val s = c.openOrFail()
                    coroutineScope {
                        launch { assertIs<StreamWrite.Written>(s.send.seam.writeAndFree(large, policy = WRITE)) }
                        s.awaitEcho(LARGE)
                    }
                }
            } finally {
                c.close(Shutdown.Immediate)
            }
        }

    @Test
    fun aGracefulCloseRightAfterAWriteDeliversIt() =
        run { port ->
            val c = connectCore(realClock, port, loops = loops, options = options).connection.public()
            withContext(c.dispatcher) {
                val s = c.openOrFail()
                assertIs<StreamWrite.Written>(s.send.seam.writeAndFree(bytes(20_000, COUNT), policy = WRITE))
                s.send.closeWrite()
                c.close(Shutdown.Graceful())
            }
            assertEquals(20_000, counted.await())
        }

    @Test
    fun aWriterCancelledAfterItsWriteReturnedLosesNoByte() =
        run { port ->
            val c = connectCore(realClock, port, loops = loops, options = options).connection.public()
            withContext(c.dispatcher) {
                val s = c.openOrFail()
                launch(start = CoroutineStart.UNDISPATCHED) {
                    assertIs<StreamWrite.Written>(s.send.seam.writeAndFree(bytes(64, COUNT), policy = WRITE))
                    currentCoroutineContext().cancel()
                }
                s.send.closeWrite()
            }
            assertEquals(64, counted.await())
        }

    @Test
    fun aResetRightAfterAWriteEndsTheStreamAndNothingElse() =
        run { port ->
            val c = connectCore(realClock, port, loops = loops, options = options).connection.public()
            withContext(c.dispatcher) {
                val reset = c.openOrFail()
                reset.send.seam.writeAndFree(bytes(64), policy = WRITE)
                reset.send.reset(QuicAppErrorCode(7L))
                val s = c.openOrFail()
                s.send.seam.writeAndFree(bytes(MESSAGE), policy = WRITE)
                s.awaitEcho(MESSAGE)
            }
        }

    private companion object {
        val READ = Deadline.Within(20.seconds)
        val WRITE = Deadline.Within(20.seconds)
        const val ECHO: Byte = 1
        const val COUNT: Byte = 2
        const val STREAMS = 60
        const val MESSAGE = 100
        const val LARGE = 4 * 1024 * 1024
    }
}
