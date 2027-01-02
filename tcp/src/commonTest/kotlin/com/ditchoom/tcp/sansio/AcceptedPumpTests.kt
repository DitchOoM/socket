@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp.sansio

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.tcp.MockTcpClientConnection
import com.ditchoom.tcp.OrderedWrites
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpEngine
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.tcp.bindLoopback
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.tcp.tcpAvailable
import com.ditchoom.tcp.transport
import com.ditchoom.tcp.writeOrThrow
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An accepted connection's session is pumped as a dialled one's: its steps (the lane, the reader, the writer) take turns on one view of
 * the shared pool, whoever accepted it.
 */
class AcceptedPumpTests {
    /**
     * The read and the write that one turn of the lane asked for are both ready to run. Each holds its thread until the other is
     * inside too, or [HOLD] passed: with a thread each they always meet, taking turns they cannot.
     */
    @Test
    fun aReadAndAWriteOfOneTurnNeverRunAtOnce() =
        runTest {
            val steps = Steps()
            withContext(Dispatchers.Default) { echoing(SteppedConnection(steps).asTestConnection()) }
            assertEquals(1, steps.most.load(), "steps of one pump inside at once")
        }

    @Test
    fun everyStepRunsOnOneViewOfTheSharedPool() =
        runTest {
            val steps = Steps(hold = Duration.ZERO)
            withContext(Dispatchers.Default) { echoing(SteppedConnection(steps).asTestConnection()) }
            val reader = steps.reader.load()
            assertNotNull(reader, "the reader ran")
            assertSame(reader, steps.writer.load(), "the reader and the writer share the pump's dispatcher")
            if (spreadsOverThreads(Dispatchers.Default)) assertNotSame<Any?>(Dispatchers.Default, reader, "the pool itself, not a view")
        }

    /** The peer's end while our answer is still owed: the answer arrives whole, then our end. */
    @Test
    fun aHalfClosedPeerStillGetsTheWholeAnswer() =
        onLoopback { client, closed ->
            client.writeOrThrow(message(), 5.seconds)
            client.closeWrite()
            assertEquals(MESSAGE, client.readAll())
            assertSame<Failure>(End.PeerFinished, closed.await())
        }

    /** A close from another thread while the pump waits in its read ends the session. */
    @Test
    fun anAbortFromAnotherThreadEndsThePump() =
        onLoopback { client, closed, accepted ->
            client.writeOrThrow(message(), 5.seconds)
            var got = 0
            while (got <
                MESSAGE
            ) {
                got += client.read(Deadline.Within(5.seconds)) { remaining.also { skip() } }.fold({ it }, { error("$it") })
            }
            withContext(Dispatchers.Default) { accepted.abort() }
            assertIs<End>(closed.await())
        }

    /** Cancelling the run while the pump waits in its read returns, and closes the connection: the peer sees its end. */
    @Test
    fun aCancelledRunClosesTheConnection() =
        onLoopback { client, closed ->
            client.writeOrThrow(message(), 5.seconds)
            var got = 0
            while (got <
                MESSAGE
            ) {
                got += client.read(Deadline.Within(5.seconds)) { remaining.also { skip() } }.fold({ it }, { error("$it") })
            }
            closed.cancelAndJoin()
            assertEquals(0, client.readAll())
        }

    private fun onLoopback(test: suspend (TcpConnection, Deferred<Failure>) -> Unit) =
        onLoopback { client, closed, _ -> test(client, closed) }

    /** A real loopback connection whose accepted end runs an echo on the shared pool; [test] has the other end and the run. */
    private fun onLoopback(test: suspend (TcpConnection, Deferred<Failure>, TcpConnection) -> Unit) =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val pool = CoroutineScope(Dispatchers.Default)
            val accepting = pool.async { flow.first() }
            val client = TcpConnection.allocate(TransportConfig.Default)
            try {
                client.open(Dial("127.0.0.1", server.port()))
                val accepted = withTimeout(10.seconds) { accepting.await() }
                val closed = pool.async { echoing(accepted.asTestConnection()) }
                withTimeout(30.seconds) { test(client.asTestConnection(), closed, accepted.asTestConnection()) }
                closed.cancelAndJoin()
            } finally {
                client.close()
                server.close()
            }
        }

    private fun message(): ReadBuffer =
        BufferFactory.Default.allocate(MESSAGE.bytes).also { b ->
            repeat(MESSAGE) { b.writeByte(it.toByte()) }
            b.resetForRead()
        }

    /** The bytes until the peer's end, or the reset that ended them. */
    private suspend fun TcpConnection.readAll(): Int {
        var got = 0
        while (true) got += read(Deadline.Within(10.seconds)) { remaining.also { skip() } }.fold({ it }, { return got })
    }

    private suspend fun echoing(connection: TcpConnection): Failure =
        Session(Echo, Limits.Default, Reconnect.Never).runOn(connection.transport(TransportConfig.Default)).last

    /** What the steps of one pump saw: the most inside at once, and the dispatcher of each. */
    private class Steps(
        private val hold: Duration = HOLD,
    ) {
        private val inside = AtomicInt(0)
        val most = AtomicInt(0)
        val reader = AtomicReference<Any?>(null)
        val writer = AtomicReference<Any?>(null)

        /** One step: holds its thread until another is inside, or [hold] passed. No suspension: only another thread can enter. */
        fun step() {
            val now = inside.incrementAndFetch()
            if (now > most.load()) most.store(now)
            val began = TimeSource.Monotonic.markNow()
            while (most.load() < 2 && began.elapsedNow() < hold) Unit
            inside.decrementAndFetch()
        }
    }

    /** A connection in memory: [ROUNDS] reads of [MESSAGE] bytes that are there at once, then the peer's end. */
    private class SteppedConnection(
        private val steps: Steps,
        private val inner: MockTcpClientConnection = MockTcpClientConnection(),
    ) : TcpEngine by inner {
        private var reads = 0

        override val isOpen: Boolean get() = true

        override val scopedReads: TcpReads =
            TcpReads(
                object : ChunkReads {
                    override suspend fun next(deadline: Duration): Any {
                        steps.reader.store(currentCoroutineContext()[ContinuationInterceptor])
                        steps.step()
                        if (reads++ == ROUNDS) throw TransportException(TransportFailure.Closed.EndOfStream)
                        return BufferFactory.Default.allocate(MESSAGE.bytes).also {
                            repeat(MESSAGE) { i -> it.writeByte(i.toByte()) }
                            it.resetForRead()
                        }
                    }
                },
            )

        override val scopedSends: ChunkedSends =
            ScopedSends(OrderedWrites(VirtualClock(), { bytes, _ -> take(listOf(bytes)) }, { buffers, _ -> take(buffers) }), scopedReads)

        private suspend fun take(buffers: List<ReadBuffer>) {
            steps.writer.store(currentCoroutineContext()[ContinuationInterceptor])
            steps.step()
            for (buffer in buffers) buffer.position(buffer.limit())
        }

        override suspend fun closeWrite() = Outcome.ok(Unit)
    }

    private object Echo : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = EchoMachine()

        override fun verdict(end: Failure): Failure = end
    }

    /** Copies back what it reads, as far as the room goes, and ends after the peer did. */
    private class EchoMachine : Machine {
        private val owed = ArrayDeque<Byte>()
        private var peer = Mark.None

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            while (input.bytes.hasRemaining()) owed.addLast(input.bytes.readByte())
            if (mark == Mark.Finished) peer = mark
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            val room = out.takeIf { owed.isNotEmpty() }?.buffer()
            while (room != null && owed.isNotEmpty() && room.remaining() > 0) room.writeByte(owed.removeFirst())
            if (peer == Mark.Finished && owed.isEmpty()) {
                peer = Mark.None
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private companion object {
        const val MESSAGE = 1024
        const val ROUNDS = 2
        val HOLD = 200.milliseconds
    }
}
