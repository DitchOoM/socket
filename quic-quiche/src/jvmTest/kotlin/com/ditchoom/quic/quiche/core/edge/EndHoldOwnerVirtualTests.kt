@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.readEach
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.LoopHandlers
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * What a connection's end read out of quiche for its streams (one 64 KiB chunk or more per stream with bytes no read took) has one
 * owner at every moment: the end's held state until a read takes a chunk or the connection's owner lets the connection go. Each
 * order here is forced on a connection whose loop runs only when the test lets it, and counts the chunks through a factory that
 * keeps every [EndHold] allocation, not the pool's runs.
 *
 * The orders that end with the owner's close or give-up find every chunk freed. The two that leaked are a connection the server
 * never hands out: the endpoint stopped before its offer could run, or by the time it ran. Nobody accepts such a connection, so
 * nobody would close it, and what its end held stayed out of the pool for good.
 */
class EndHoldOwnerVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(
                listOf(
                    com.ditchoom.transport.tls
                        .ApplicationProtocol("test"),
                ),
            ).withPeerVerification(PeerVerification.Skipped)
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
            assertTrue(factory.heldCount() > 0, "the end held the unread bytes, and nothing freed them yet")
            body(pair, server, factory)
        }
    }

    private fun FreeCountingFactory.heldCount() = edgeBuffers().count { it.frees.get() == 0 }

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
            val pool = HandlerPool(HandlerThreads.Own(1), "refused-offer", ::poolContained)
            val loop = LoopHandlers(Runnable { }, "refused-offer-loop", HandlerPool.DEFAULT_STALL_BOUND)
            try {
                pool.stop()
                val seat = HandlerSeats(HandlerHome.Workers(pool), loop).seat(QuicSessionId("refused"))
                val accepted = Channel<CoreConnection>(Channel.UNLIMITED)
                offered(seat, accepted, server)
                assertTrue(accepted.tryReceive().isFailure, "nobody was offered the connection")
                assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the connection nobody can accept gave back what its end held")
            } finally {
                pool.stop()
            }
        }

    @Test
    fun aConnectionOfferedToAServerThatStoppedAcceptingIsGivenBack() =
        withHeldAtEnd { pair, server, factory ->
            val accepted = Channel<CoreConnection>(Channel.UNLIMITED)
            accepted.close()
            handedOut(accepted, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the connection nobody can accept gave back what its end held")
        }

    @Test
    fun aConnectionOfferedToAServerStillAcceptingStaysTheAcceptorsToClose() =
        withHeldAtEnd { pair, server, factory ->
            val accepted = Channel<CoreConnection>(Channel.UNLIMITED)
            handedOut(accepted, server)
            assertTrue(accepted.tryReceive().isSuccess, "the offer reached the queue")
            assertTrue(factory.heldCount() > 0, "its acceptor owns it, so what its end held is still held")
            closeByOwner(pair, server)
            assertEquals(emptyList(), factory.unfreedAfter(5.seconds), "the acceptor's close frees it")
        }

    private companion object {
        const val BYTES = 65_536
    }
}
