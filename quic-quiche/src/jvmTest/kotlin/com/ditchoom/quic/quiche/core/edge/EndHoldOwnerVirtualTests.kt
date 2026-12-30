@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.AcceptQueueLength
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.LoopHandlers
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.quic.takenOnto
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * What a connection received and nobody read when it ended is there for a read as long as somebody has the connection, and takes nothing from the
 * connection's memory while it waits: whoever closes the connection or does not, owner or not, the factory has every buffer back. Each order is forced on
 * a connection whose loop runs only when the test lets it, and every buffer the end or a read after it took is counted.
 */
class EndHoldOwnerVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(
                listOf(
                    com.ditchoom.transport.tls
                        .ApplicationProtocol("test"),
                ),
            ).withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private fun pattern(size: Int) =
        BufferFactory.Default.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private suspend fun receiveOf(server: CoreConnection): CoreReceiveStream =
        when (val it = PublicStreams(server, server.codes).incoming(server.halves.accept())) {
            is CoreReceiveStream -> it
            is CoreBidiStream -> it.receive
        }

    /**
     * The client sends [size] bytes on a stream nobody on the server reads, and closes: the server's end holds them. [body] runs
     * once the server connection ended, with what its end read out still out of the pool.
     */
    private fun withHeldAtEnd(
        size: Int = BYTES,
        body: suspend CoroutineScope.(VirtualPair, CoreConnection, FreeCountingFactory) -> Unit,
    ) {
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.EndHold))
        VirtualPair.with(options, serverFactory = factory) { pair ->
            val server = pair.accept()
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(pattern(size), 1.hours)
                pair.client.connection.close(QuicError.NoError)
            }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            assertEquals(size.toLong(), server.unreadBytes(), "the unread bytes are there for a read")
            assertEquals(emptyList(), factory.notFreedOnce(), "and nothing of the connection's memory is out for them")
            body(pair, server, factory)
        }
    }

    private fun CoreConnection.unreadBytes(): Long = assertIs<EdgeEnd.Ended>(end()).held.unread().bytes

    private suspend fun CoroutineScope.closeByOwner(
        pair: VirtualPair,
        server: CoreConnection,
    ) {
        var closed = false
        launch {
            server.close(QuicError.NoError)
            closed = true
        }
        pair.runUntil { closed }
    }

    @Test
    fun anEndBeforeAnyReadIsFreedByTheOwnersClose() =
        withHeldAtEnd { pair, server, factory ->
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "what the end held is freed by the close")
        }

    @Test
    fun anEndBeforeAHandlerThatReadsAllOfItAndReturnsLeavesNothingToTheClose() =
        withHeldAtEnd(size = 3 * BYTES) { pair, server, factory ->
            var done = false
            launch {
                receiveOf(server).readEach { }
                done = true
            }
            pair.runUntil { done }
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "what the read took is the read's, the rest is freed by the close")
        }

    @Test
    fun anEndBeforeAHandlerCancelledInsideItsFirstPieceIsFreedByTheOwnersClose() =
        withHeldAtEnd(size = 3 * BYTES) { pair, server, factory ->
            var first = false
            val handler: Job =
                launch {
                    receiveOf(server).readEach {
                        first = true
                        skip(remaining)
                        awaitCancellation()
                    }
                }
            pair.runUntil { first }
            handler.cancelAndJoinOn(pair)
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the cancelled read's piece and the pieces it never took are freed")
        }

    private suspend fun Job.cancelAndJoinOn(pair: VirtualPair) {
        cancel()
        pair.runUntil { isCompleted }
    }

    @Test
    fun aStreamNeverAcceptedIsFreedByTheOwnersClose() =
        withHeldAtEnd { pair, server, factory ->
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "a stream the app never accepted holds nothing after the close")
        }

    @Test
    fun aStreamTheAppClosedBeforeTheEndWasHandledByTheLoopIsFreedByTheOwnersClose() {
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.EndHold))
        VirtualPair.with(options, serverFactory = factory) { pair ->
            val server = pair.accept()
            var written = false
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(pattern(BYTES), 1.hours)
                written = true
            }
            var receive: CoreReceiveStream? = null
            launch { receive = receiveOf(server) }
            pair.runUntil { receive != null && written }
            // The app lets the stream go; its work waits in the loop's queue, and the client's close reaches the loop first.
            receive!!.seam.stop(com.ditchoom.quic.QuicAppErrorCode(1L))
            launch { pair.client.connection.close(QuicError.NoError) }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "what the end held for the closed stream is freed")
        }
    }

    @Test
    fun aConnectionTheStoppedEndpointRefusedToOfferIsGivenBack() =
        withHeldAtEnd { pair, server, factory ->
            val pool = HandlerPool(HandlerThreads.Own(1), "refused-offer", ::poolContained, clock = StillClock)
            val loop = LoopHandlers(Runnable { }, "refused-offer-loop", HandlerPool.DEFAULT_STALL_BOUND, clock = StillClock)
            try {
                pool.stop()
                val seat = HandlerSeats(HandlerHome.Workers(pool), loop).seat(QuicSessionId("refused"))
                val accepted = AcceptLine<CoreConnection>(AcceptQueueLength.Default, 16.MiB)
                ServerOffer(accepted, server, ServerCounts()).from(seat)
                assertEquals(0, accepted.waiting, "nobody was offered the connection")
                assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the connection nobody can accept gave back what its end held")
            } finally {
                pool.stop()
            }
        }

    @Test
    fun aConnectionOfferedToAServerThatStoppedAcceptingIsGivenBack() =
        withHeldAtEnd { pair, server, factory ->
            val accepted = AcceptLine<CoreConnection>(AcceptQueueLength.Default, 16.MiB)
            accepted.close()
            ServerOffer(accepted, server, ServerCounts()).run()
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the connection nobody can accept gave back what its end held")
        }

    @Test
    fun aConnectionOfferedToAServerStillAcceptingStaysTheAcceptorsToClose() =
        withHeldAtEnd { pair, server, factory ->
            val accepted = AcceptLine<CoreConnection>(AcceptQueueLength.Default, 16.MiB)
            ServerOffer(accepted, server, ServerCounts()).run()
            assertSame(server, accepted.next({ it }, { fail("nothing was offered") }), "the offer reached the queue")
            assertEquals(BYTES.toLong(), server.unreadBytes(), "its acceptor has it, so what it received is still there")
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the acceptor's close frees it")
        }

    /** The app had the connection from an accept and lost interest: it reads nothing and closes nothing. */
    @Test
    fun aConnectionThatEndsWithUnreadBytesAndIsNeverClosedGivesItsMemoryBack() =
        withHeldAtEnd(size = 3 * BYTES) { _, _, factory -> assertEquals(emptyList(), factory.notFreedOnce()) }

    @Test
    fun aConnectionThatEndsWithUnreadBytesGivesItsMemoryBackBeforeAndAfterItsOwnerEnds() {
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.EndHold))
        VirtualPair.with(options, serverFactory = factory) { pair ->
            val server = pair.accept()
            val config = TransportConfig.Default.withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
            val owner = ConnectionScope(this, config)
            var taken = false
            launch {
                owner.takenOnto(server.public(), OnThrow.Cut).getOrElse { error("$it") }
                taken = true
            }
            pair.runUntil { taken }
            sendAndClose(pair, BYTES)
            pair.runUntil { server.end() is EdgeEnd.Ended }
            assertEquals(BYTES.toLong(), server.unreadBytes(), "there to be read")
            assertEquals(emptyList(), factory.notFreedOnce(), "while its owner lives")
            var over = false
            launch {
                owner.shutdown(Shutdown.Immediate)
                over = true
            }
            pair.runUntil { over }
            assertEquals(emptyList(), factory.notFreedOnce(), "and after")
        }
    }

    private fun CoroutineScope.sendAndClose(
        pair: VirtualPair,
        size: Int,
    ) = launch {
        val stream = pair.client.connection.openStream()
        stream.writeFully(pattern(size), 1.hours)
        pair.client.connection.close(QuicError.NoError)
    }

    /** A block that keeps what it leaves read half of the first bytes before the end; nobody reads on. */
    @Test
    fun aStreamReadHalfWhenItsConnectionEndsGivesItsMemoryBackAndIsReadOnInOrder() {
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.Core))
        VirtualPair.with(options, serverFactory = factory) { pair ->
            val server = pair.accept()
            val stream = pair.client.connection.openStream()
            var written = false
            launch {
                stream.writeFully(pattern(BYTES), 1.hours)
                written = true
            }
            var receive: CoreReceiveStream? = null
            launch { receive = receiveOf(server) }
            pair.runUntil { receive != null && written }
            val seen = ArrayList<Byte>()
            launch { receive!!.read { repeat(remaining / 2) { seen += readByte() } } }
            pair.runUntil { seen.isNotEmpty() }
            val before = seen.size
            launch { pair.client.connection.close(QuicError.NoError) }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            val out = factory.edgeBuffers().filter { it.frees.get() == 0 && "LentBytes" in it.allocatedAt.joinToString() }
            assertEquals(emptyList(), out, "the read buffer went back with the end")
            var over = false
            launch {
                receive!!.readEach { while (remaining > 0) seen += readByte() }
                over = true
            }
            pair.runUntil { over }
            assertTrue(before < BYTES, "read half")
            assertEquals(List(BYTES) { it.toByte() }, seen, "the rest came in order")
        }
    }

    /** What a read after the end is lent can be written to another connection: it is the connection's own memory, as before the end. */
    @Test
    fun whatAReadAfterTheEndIsLentIsMemoryAWriteTakes() =
        withHeldAtEnd { pair, server, factory ->
            var native = 0
            launch { native = if (receiveOf(server).read { unguarded().nativeMemoryAccess != null }.fold({ it }, { false })) 1 else -1 }
            pair.runUntil { native != 0 }
            assertEquals(1, native)
            assertEquals(emptyList(), factory.notFreedOnce(), "the read gave its copy back")
        }

    /** The client's end, over real sockets: the server sends and closes, and the app never reads, never closes. */
    @Test
    fun aClientWhoseServerClosedWithBytesUnreadGivesItsMemoryBack() =
        recordedBlocking(Dispatchers.IO) {
            val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.EndHold))
            withCoreServer(
                realClock,
                options = coreTestOptions.forServer(),
                onConnection = {
                    // The client's stream, answered: a client takes no streams of the server's unless it says so.
                    val asked = PublicStreams(it, it.codes).incoming(it.halves.accept()) as CoreBidiStream
                    assertIs<StreamWrite.Written>(asked.send.seam.writeAndFree(pattern(BYTES)))
                    it.close(QuicError.NoError)
                },
            ) { server ->
                val client = connectCore(realClock, server.port, factory = factory, loops = realClock.loops).connection
                client.openStream().writeFully(pattern(1), 10.seconds)
                withTimeout(30.seconds) { client.edge.closed.await() }
                assertTrue(client.unreadBytes() > 0, "there to be read, as much as came before the close")
                assertEquals(emptyList(), factory.notFreedOnce())
            }
        }

    /** Small steps copy a few times what they read: a copy of all that is left at every step would be a hundred times as much here. */
    @Test
    fun readingInSmallStepsAfterTheEndCopiesInProportionToWhatIsRead() =
        withHeldAtEnd(size = MANY) { pair, server, factory ->
            val through = factory.edgeBuffers().size
            var read = 0
            var over = false
            launch {
                receiveOf(server).readEach {
                    val step = minOf(STEP, remaining)
                    repeat(step) {
                        assertEquals(read.toByte(), readByte())
                        read++
                    }
                }
                over = true
            }
            pair.runUntil { over }
            assertEquals(MANY, read)
            val copied = factory.edgeBuffers().drop(through).sumOf { it.asked.inWholeBytes }
            assertTrue(copied <= 4L * MANY, "$copied bytes copied to read $MANY in steps of $STEP")
            assertEquals(emptyList(), factory.notFreedOnce())
        }

    private companion object {
        const val MANY = 512 * 1024
        const val STEP = 1024
        const val BYTES = 65_536
    }
}
