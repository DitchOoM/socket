package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.JDK_BOXED_HANDLES_PER_OP
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trySend
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What the tier-2 shape costs: a [QuicStreamReceiver] registered once per stream, called on the connection's handler
 * lane with the stream's lent buffer, replying with the non-suspending [com.ditchoom.quic.QuicSendStream.trySend].
 * Bytes per operation on the client's caller, handler lane and loop threads (exact per-thread counters), gated a little
 * over their measurement; and a receiver that blocks holding back only its own stream's peer.
 */
class ReceiverAllocationTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    /** The loop of the connection [connect] made last. */
    private lateinit var gated: GatedLoop

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun anEchoDrivenFromTheReceiverAllocatesNothingOnTheLaneOrTheLoop() =
        measured { port ->
            val connection = connect(port)
            val stream = connection.open().getOrElse { fail("not opened: $it") }
            val pingPong = PingPong(stream)
            // The first ping returns before the receiver is registered: a stream has one sender at a time, and a ping
            // from the lane while this one is still inside trySend would be told SenderBusy.
            pingPong.start()
            assertSame(StreamReceive.Receiving, stream.receive.receive(pingPong))
            pingPong.marks[0].get(WAIT_SECONDS, TimeUnit.SECONDS)
            // As the new-stream case below: a one-off charged to the lane (the process's first stall report, 45 KB of class
            // loading and lambda linkage, when a busy host holds one step over the bound) is in one round, a cost per echo in all.
            val row =
                rowOf(Thread.currentThread().id, ECHO_ROUNDS) { round ->
                    pingPong.start()
                    pingPong.marks[round + 1].get(WAIT_SECONDS, TimeUnit.SECONDS)
                    ECHOES.toLong()
                }
            report("echo 64 B, replies by trySend from the receiver", row)
            stream.send.tryFinish()
            row.gate(ECHO_LANE_GATE, ECHO_LOOP_GATE, CALLER_GATE)
        }

    @Test
    fun aDownloadIntoAReceiverAllocatesNothingPerRead() =
        measured { port ->
            val connection = connect(port)
            val stream = connection.open().getOrElse { fail("not opened: $it") }
            val count = Counting()
            assertSame(StreamReceive.Receiving, stream.receive.receive(count))
            val request = byteOf(DOWNLOAD)

            // A quarter of the download, sent when it is asked for: none of a round's reads can come before its measurement began.
            fun quarter(number: Int) {
                request.position(0)
                stream.send.trySend(request).fold({}, { fail("the request was not queued: $it") })
                count.marks[number].get(WAIT_SECONDS, TimeUnit.SECONDS)
            }
            quarter(0)
            val row =
                rowOf(NO_THREAD, DOWNLOAD_ROUNDS) { round ->
                    val calls = count.calls
                    quarter(round + 1)
                    val reads = count.calls - calls
                    assertTrue(reads >= MIN_MEASURED_READS, "too few reads measured to weigh a read: $reads")
                    reads
                }
            stream.send.tryFinish()
            withTimeout(WAIT_SECONDS.seconds) { count.end.await() }
            assertTrue(count.bytes == QUARTER_BYTES * (DOWNLOAD_ROUNDS + 1), "every byte arrived: ${count.bytes}")
            report("32 MiB one way into a receiver, per call", row)
            row.gate(DOWNLOAD_LANE_GATE, DOWNLOAD_LOOP_GATE, CALLER_GATE)
        }

    @Test
    fun aNewStreamPerEchoWithAReceiverCostsItsOpenAndLittleElse() =
        measured { port ->
            val connection = connect(port)
            val payload = payloadOf(ECHO)

            suspend fun one() {
                val stream = connection.open().getOrElse { fail("not opened: $it") }
                val done = Ended()
                stream.receive.receive(done)
                payload.position(0)
                stream.send.trySend(payload).fold({}, { fail("the echo's send was not queued: $it") })
                stream.send.tryFinish().fold({}, { fail("the echo's finish was not queued: $it") })
                done.end.await()
            }
            repeat(NEW_WARM_UP) { one() }
            // A per-stream cost is paid in every round; a one-off charged to the thread inside one (a JIT compile request
            // resolving its strings, a table growing) is paid in one. The gate takes each thread's smallest round.
            val row =
                rowOf(Thread.currentThread().id, NEW_ROUNDS) {
                    repeat(NEW_STREAMS / NEW_ROUNDS) { one() }
                    (NEW_STREAMS / NEW_ROUNDS).toLong()
                }
            report("new stream per echo, a receiver per stream", row)
            row.gate(NEW_LANE_GATE, NEW_LOOP_GATE, NEW_CALLER_GATE)
        }

    // ---- the receivers ----------------------------------------------------------------------------------------------

    /**
     * Sends a 64 B ping on [start] and again each time its echo arrived, from the lane, until the warm-up's or a round's echoes are in: the next round
     * waits for its own start, so none of its echoes comes before its measurement began.
     */
    private class PingPong(
        private val stream: QuicStream,
    ) : QuicStreamReceiver {
        private val payload = payloadOf(ECHO)
        private var got = 0
        private val echoes = AtomicLong()

        /** The first completes when the warm-up's echoes are in, each later one when a further round's are. */
        val marks = List(ECHO_ROUNDS + 1) { CompletableFuture<Unit>() }

        fun start() = ping()

        /** Sends one ping; a ping not sent ends every wait with what it was told, at once. */
        private fun ping() {
            payload.position(0)
            val sent = stream.send.trySend(payload)
            if (sent.fold({ true }, { false })) return
            val failed = AssertionError("ping ${echoes.get() + 1} was not sent: $sent")
            marks.forEach { it.completeExceptionally(failed) }
        }

        override fun onBytes(bytes: ReadBuffer) {
            got += bytes.remaining()
            bytes.position(bytes.limit())
            while (got >= ECHO) {
                got -= ECHO
                val n = echoes.incrementAndGet().toInt()
                val measured = n - ECHO_WARM_UP
                if (measured >= 0 && measured % ECHOES == 0) marks[measured / ECHOES].complete(Unit) else ping()
            }
        }

        override fun onEnd(end: End) = Unit
    }

    /**
     * Counts what arrives; [marks] number `n` completes once `n + 1` quarters are in. Bytes, not calls: how many reads a download takes is the
     * loop's batching, which this test does not pin.
     */
    private class Counting : QuicStreamReceiver {
        @Volatile var calls = 0L
        var bytes = 0L
        val end = CompletableDeferred<End>()
        val marks = List(DOWNLOAD_ROUNDS + 1) { CompletableFuture<Unit>() }
        private var next = 0

        override fun onBytes(bytes: ReadBuffer) {
            calls++
            this.bytes += bytes.remaining()
            bytes.position(bytes.limit())
            while (next < marks.size && this.bytes >= (next + 1) * QUARTER_BYTES) marks[next++].complete(Unit)
        }

        override fun onEnd(end: End) {
            this.end.complete(end)
        }
    }

    /** Waits for its stream's end. */
    private class Ended : QuicStreamReceiver {
        val end = CompletableDeferred<End>()

        override fun onBytes(bytes: ReadBuffer) {
            bytes.position(bytes.limit())
        }

        override fun onEnd(end: End) {
            this.end.complete(end)
        }
    }

    // ---- harness ----------------------------------------------------------------------------------------------------

    private fun measured(body: suspend (Int) -> Unit) =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(ReceiverAllocationTests::class) {
                    withCoreServer(realClock, onConnection = { serveRawStreams(it) }) { server -> body(server.port) }
                }
            }
        }

    private suspend fun connect(port: Int): QuicConnection {
        val client = connectCore(realClock, port, loops = loops, factory = BufferPool.io)
        gated = GatedLoop.of(loops, client.loop)
        return client.connection.public()
    }

    /** A stream whose first read is the single byte [DOWNLOAD] gets [QUARTER_BYTES] for each such byte; any other is echoed until its FIN. */
    private suspend fun serveRawStreams(connection: CoreConnection) {
        val chunk = payloadOf(CHUNK)
        connection.acceptEachStream { stream ->
            when (val first = stream.read(10.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    val buffer = first
                    if (buffer.remaining() == 1 && buffer.get(buffer.position()) == DOWNLOAD) {
                        buffer.freeIfNeeded()
                        var asked = true
                        while (asked) {
                            repeat(CHUNKS / (DOWNLOAD_ROUNDS + 1)) {
                                chunk.position(0)
                                stream.writeFully(chunk, 10.seconds)
                            }
                            asked =
                                when (val more = stream.read(WAIT_SECONDS.seconds).bufferOrNull()) {
                                    is ReadBuffer -> true.also { more.freeIfNeeded() }
                                    else -> false
                                }
                        }
                    } else {
                        stream.writeFully(buffer, 10.seconds)
                        buffer.freeIfNeeded()
                        while (true) {
                            when (val next = stream.read(10.seconds).bufferOrNull()) {
                                is ReadBuffer -> {
                                    stream.writeFully(next, 10.seconds)
                                    next.freeIfNeeded()
                                }
                                else -> break
                            }
                        }
                    }
                }
                else -> Unit
            }
            stream.close()
        }
    }

    private class Row(
        val caller: Double,
        val lane: Double,
        val loop: Double,
        val rounds: LoopRounds,
    ) {
        fun gate(
            laneGate: Double,
            loopGate: Double,
            callerGate: Double,
        ) {
            assertTrue(
                lane <= laneGate && loop <= stackLoopGate(loopGate) && caller <= callerGate,
                "caller %.1f B/op (gate %.0f), lane %.1f (gate %.0f), loop %.1f (gate %.0f)".format(
                    caller,
                    callerGate,
                    lane,
                    laneGate,
                    loop,
                    stackLoopGate(loopGate),
                ) + rounds.evidence(),
            )
        }
    }

    /**
     * Each thread's smallest round of [rounds], in bytes per operation: what the code allocates every time it runs. [round] waits
     * for or does one round's operations and answers how many there were. A cost per operation is in every round; a one-off
     * charged to a thread inside one (the first stall report's 45 KB of class loading, a table growing) is in one. [callerThread]
     * is [NO_THREAD] where the caller's own allocation is not weighed.
     */
    private inline fun rowOf(
        callerThread: Long,
        rounds: Int,
        round: (Int) -> Long,
    ): Row {
        val lanes = threadsNamed(CLIENT_LANE)
        val callers = if (callerThread == NO_THREAD) emptyList() else listOf(callerThread)
        val measured = gated.measured((lanes + callers).toLongArray(), rounds, round)
        val row =
            Row(
                if (callerThread == NO_THREAD) 0.0 else measured.beside(lanes.size..lanes.size),
                measured.beside(lanes.indices),
                measured.loop(),
                measured,
            )
        println("[receiver allocation] rounds: ${row.rounds.operations()} operations each")
        return row
    }

    private fun report(
        what: String,
        row: Row,
    ) = println("[receiver allocation] %s: caller %.1f B/op, lane %.1f B/op, loop %.1f B/op".format(what, row.caller, row.lane, row.loop))

    private companion object {
        const val CLIENT_LANE = "quic-core-client-handler"
        const val NO_THREAD = -1L
        const val DOWNLOAD: Byte = 'D'.code.toByte()
        const val ECHO = 64
        const val CHUNK = 1024

        /** 32 MiB: a round is 8 MiB of it, at least 128 reads when each takes the 64 KiB a read can (a slow host's do). */
        const val CHUNKS = 32_768
        const val ECHO_WARM_UP = 2_000
        const val ECHOES = 5_000
        const val ECHO_ROUNDS = 4
        const val DOWNLOAD_ROUNDS = 3
        const val QUARTER_BYTES = CHUNK.toLong() * CHUNKS / (DOWNLOAD_ROUNDS + 1)
        const val MIN_MEASURED_READS = 100L
        const val NEW_WARM_UP = 500
        const val NEW_STREAMS = 2_000
        const val NEW_ROUNDS = 4
        const val WAIT_SECONDS = 120L

        // Gates, a little over what JDK 21 on macOS measured: 0 B on every thread for the echo and the download; per new
        // stream 1,584 B on the caller (its open of the stream most of it), 48 B on the lane and 16 B on the loop.
        const val CALLER_GATE = 8.0
        const val ECHO_LANE_GATE = 8.0
        const val ECHO_LOOP_GATE = 8.0
        const val DOWNLOAD_LANE_GATE = 8.0
        const val DOWNLOAD_LOOP_GATE = 8.0
        const val NEW_CALLER_GATE = 1_596.0
        const val NEW_LANE_GATE = 80.0
        const val NEW_LOOP_GATE = 44.0

        fun threadsNamed(prefix: String): List<Long> =
            Thread
                .getAllStackTraces()
                .keys
                .filter { it.name.startsWith(prefix) }
                .map { it.id }

        fun payloadOf(size: Int) =
            BufferPool.io.allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }

        fun byteOf(value: Byte) =
            BufferPool.io.allocate(1.bytes).apply {
                writeByte(value)
                resetForRead()
            }
    }
}

/** [native] on the native stack; on the JDK stack (Windows) it also allows the selector's boxed handles. */
private fun stackLoopGate(native: Double): Double = loopGateOfThisStack(native, native + JDK_BOXED_HANDLES_PER_OP)
