package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.End
import com.ditchoom.socket.quic.FlowControl
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.read
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.read
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Both sides of a connection, each on a pool of its own: a stream that has nothing to read or send holds no buffer, and
 * every way a stream or the connection ends gives back what it held.
 */
class StreamMemoryGoesBackTests {
    private val loops = LoopSet(1, stack = testNetStack)
    private val clientPool = CountedPool()
    private val serverPool = CountedPool()
    private val plainPool = CountedPool()

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun openStreamsThatAreIdleAfterUseHoldNothing() =
        ended(serves = { echo(it) }) { connection, before ->
            val streams = List(STREAMS) { open(connection) }
            streams.forEach { echoed(it, BIG) }
            before.settles("$STREAMS open streams, each echoed on and idle")
            streams.forEach { echoed(it, 1) }
            before.settles("$STREAMS open streams, each used again and idle")
        }

    @Test
    fun anIdleReceiverHoldsNothing() =
        ended(serves = { echo(it) }) { connection, before ->
            val took = Took()
            val (send, receive) = open(connection)
            receive.receive(took)
            assertIs<StreamWrite.Written>(send.seam.write(bytes(BIG)))
            took.untilAll()
            before.settles("a receiver that took every byte")
        }

    @Test
    fun finished() =
        ended(serves = { echo(it) }) { connection, before ->
            val stream = open(connection)
            echoed(stream, BIG)
            stream.send.finish()
            stream.receive.seam.readEach { }
            before.settles("a stream finished both ways")
        }

    @Test
    fun reset() =
        // Nothing may arrive: a close right behind the reset can overtake it, and the server's end then keeps what arrived for its reader.
        ended(window = 0L, serves = { neverReads() }) { connection, before ->
            val stream = open(connection)
            val stuck = launch { stream.send.seam.write(bytes(STUCK), policy = WritePolicy.Bounded(WAIT)) }
            before.holdsSome()
            stream.send.reset(QuicAppErrorCode(7))
            withTimeout(WAIT) { stuck.join() }
            before.clientSettles("a reset send direction with bytes queued")
        }

    @Test
    fun stoppedByThePeer() =
        ended(serves = {
            it.receive.seam.read { }
            delay(100)
            it.receive.stop(QuicAppErrorCode(8))
            neverReads()
        }) { connection, before ->
            val stream = open(connection)
            val stuck = async { stream.send.seam.write(bytes(STUCK), policy = WritePolicy.Bounded(WAIT)) }
            withTimeout(WAIT) { stuck.await() }
            before.clientSettles("a send direction its peer stopped")
        }

    @Test
    fun stoppedHereWithBytesKept() =
        ended(serves = { echo(it) }) { connection, before ->
            val stream = open(connection)
            assertIs<StreamWrite.Written>(stream.send.seam.write(bytes(10)))
            stream.receive.read { it.readByte() }
            before.holdsSome()
            stream.receive.stop(QuicAppErrorCode(9))
            before.settles("a stopped receive direction that kept bytes")
        }

    @Test
    fun aReadThatIsCancelledOrPassesItsDeadline() =
        ended(serves = { echo(it) }) { connection, before ->
            val stream = open(connection)
            echoed(stream, 1)
            val parked = launch(start = CoroutineStart.UNDISPATCHED) { stream.receive.seam.read { } }
            parked.cancel()
            parked.join()
            before.settles("a cancelled read")
            stream.receive.seam.read(ReadPolicy.Bounded(20.milliseconds)) { }
            before.settles("a read whose deadline passed")
            echoed(stream, BIG)
            before.settles("the stream used after them")
        }

    @Test
    fun aCancelledSendsBytesGoOutAndTheirMemoryGoesBack() {
        val goOn = CompletableDeferred<Unit>()
        ended(serves = {
            goOn.await()
            it.receive.seam.readEach { }
        }) { connection, before ->
            val stream = open(connection)
            val stuck = launch { stream.send.seam.write(bytes(STUCK), policy = WritePolicy.Bounded(WAIT)) }
            before.holdsSome()
            stuck.cancel()
            stuck.join()
            goOn.complete(Unit)
            before.settles("a cancelled send whose peer read on")
        }
    }

    @Test
    fun theConnectionCloses() =
        // Nothing may arrive, so the end holds nothing for the server's reader: all of it is in the client's queue.
        ended(window = 0L, serves = { neverReads() }) { connection, before ->
            val stream = open(connection)
            val stuck = async { stream.send.seam.write(bytes(STUCK), policy = WritePolicy.Bounded(WAIT)) }
            before.holdsSome()
            connection.close()
            stuck.await()
        }

    /** What both pools have out before any stream, and the waits for them to come back to it. */
    private inner class Before(
        private val client: Int,
        private val server: Int,
    ) {
        suspend fun settles(what: String) {
            clientSettles(what)
            withTimeoutOrNull(WAIT) { while (serverPool.out() > server) delay(5) }
            assertTrue(serverPool.out() <= server, "$what: the server holds ${serverPool.out() - server} buffers")
        }

        suspend fun clientSettles(what: String) {
            withTimeoutOrNull(WAIT) { while (clientPool.out() > client) delay(5) }
            assertTrue(clientPool.out() <= client, "$what: the client holds ${clientPool.out() - client} buffers")
        }

        /** The client's stream holds a buffer now, so the end under test has something to give back. */
        suspend fun holdsSome() {
            withTimeoutOrNull(WAIT) { while (clientPool.out() <= client) delay(5) }
            assertTrue(clientPool.out() > client, "nothing is held")
        }
    }

    /** [uses] a connection whose server [serves] each stream, then closes it and the server: each pool has every buffer back. */
    private fun ended(
        serves: suspend (QuicStream) -> Unit,
        window: Long = WINDOW,
        uses: suspend kotlinx.coroutines.CoroutineScope.(QuicConnection, Before) -> Unit,
    ) = recordedBlocking {
        withCoreServer(
            factory = serverPool.pool,
            options = coreTestOptions.copy(flowControl = FlowControl(initialMaxStreamDataBidiRemote = window)),
            onConnection = { core -> core.public().handleStreams { serves(it as QuicStream) } },
        ) { server ->
            // The first connection's pool holds the loop's memory; what the second leaves out, any connection does.
            for (pool in listOf(CountedPool(), plainPool)) {
                connectCore(server.port, loops = loops, factory = pool.pool).connection.public().close()
            }
            val core = connectCore(server.port, loops = loops, factory = clientPool.pool).connection
            // The loops make some of their own memory on first use.
            repeat(3) { open(core.public()).send.reset(QuicAppErrorCode(1)) }
            delay(SETTLE)
            val before = Before(clientPool.out(), serverPool.out())
            uses(core.public(), before)
            core.public().close()
        }
        withTimeoutOrNull(WAIT) { while (clientPool.out() > 1 || plainPool.out() > 1 || serverPool.out() > 0) delay(5) }
        assertEquals(
            plainPool.out(),
            clientPool.out(),
            "the client's buffers out after the connection closed, as one with no stream leaves",
        )
        assertEquals(0, serverPool.out(), "the server's buffers out after it closed")
    }

    private suspend fun neverReads(): Nothing = awaitCancellation()

    private suspend fun echo(stream: QuicStream) {
        stream.receive.seam.readEach { stream.send.seam.write(it) }
        stream.send.finish()
    }

    private suspend fun open(connection: QuicConnection): QuicStream =
        connection.openStream().getOrElse { throw AssertionError("no stream was opened: $it") }

    private suspend fun echoed(
        stream: QuicStream,
        length: Int,
    ) {
        assertIs<StreamWrite.Written>(stream.send.seam.write(bytes(length)))
        var got = 0
        while (got < length) {
            stream.receive.seam
                .read { got += it.remaining() }
                .getOrElse { throw AssertionError("ended after $got B: $it") }
        }
    }

    private fun bytes(length: Int): ReadBuffer =
        BufferFactory.network().allocate(length).apply {
            repeat(length) { writeByte(it.toByte()) }
            resetForRead()
        }

    private class Took : QuicStreamReceiver {
        private val all = CompletableDeferred<Unit>()
        private var got = 0

        override fun onBytes(bytes: ReadBuffer) {
            got += bytes.remaining()
            bytes.position(bytes.limit())
            if (got >= BIG) all.complete(Unit)
        }

        override fun onEnd(end: End) = Unit

        suspend fun untilAll() = withTimeout(WAIT) { all.await() }
    }

    private companion object {
        const val STREAMS = 20
        const val BIG = 100_000
        const val STUCK = 600_000
        const val WINDOW = 262_144L
        val WAIT = 10.seconds
        val SETTLE = 200.milliseconds
    }
}
