@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.writeFully
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server connection whose handshake completed is offered to the application exactly once, whether it ended in the pass
 * that completed it or later, and the application reads what arrived before the end and learns the typed end. The client's
 * packets are held on the link and handed to the server either all in one receive batch (one pass) or one per pass; the
 * application sees the same either way, and whether its accept waited or came once the connection was over. One with nothing
 * to read goes only to an accept that waited.
 */
class CoreOfferedWhenEndedVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(DatagramSupport.Enabled())

    /** How the held packets of the client reach the server. */
    private enum class Delivery { OnePass, OnePerPass, ServerStopsInThePass }

    /** When the application accepts: before the client's packets reach the server, or once the server's part of the connection is freed. */
    private enum class Accepts { Waiting, AfterTheEnd }

    /** What the application sees of an offered connection. */
    data class Seen(
        val end: String,
        val datagrams: List<Int>,
        val streamBytes: Int,
        val streamEnd: String,
    )

    private fun immediate(error: QuicError) = CloseChoice.Immediate(error)

    private val closeAtOnce: suspend (CoreConnection) -> Unit = { it.close(immediate(QuicError.ApplicationError(CODE))) }
    private val sendDatagram: suspend (CoreConnection) -> Unit = { it.datagramChannel().send(payload(DATAGRAM)) }
    private val streamWithFin: suspend (CoreConnection) -> Unit = {
        val stream = it.openStream()
        stream.writeFully(payload(STREAM), 1.hours)
        stream.finishWriting()
    }

    @Test
    fun aClientThatClosesAtOnceIsOfferedEndedWithItsCode() {
        val seen = seenWaiting("closes at once", closeAtOnce)
        assertEquals("ByPeerApplication", seen.end)
    }

    @Test
    fun aClientThatSendsADatagramThenClosesIsOfferedEndedAndItsDatagramIsRead() {
        val seen = seenAlways("datagram then close", sendDatagram, closeAtOnce)
        assertEquals("ByPeerApplication", seen.end)
        assertEquals(listOf(DATAGRAM), seen.datagrams, "the datagram delivered before the close is read after it")
    }

    @Test
    fun aClientThatFinishesAStreamThenClosesAtOnceIsOfferedEndedAndItsStreamIsRead() {
        val seen = seenAlways("stream with FIN then close at once", streamWithFin, closeAtOnce)
        assertEquals("ByPeerApplication", seen.end)
        assertEquals(STREAM, seen.streamBytes)
        assertEquals("Finished", seen.streamEnd)
    }

    @Test
    fun aClientThatFinishesAStreamThenClosesGracefullyIsOfferedAndItsStreamIsRead() {
        val graceful: suspend (CoreConnection) -> Unit = {
            it.close(CloseChoice.Graceful(CloseChoice.DEFAULT_LIMIT_NANOS, DrainUntil.Acknowledged))
        }
        val seen = seenAlways("stream with FIN then graceful close", streamWithFin, graceful)
        assertEquals(STREAM, seen.streamBytes)
        assertEquals("Finished", seen.streamEnd)
    }

    @Test
    fun aClientThatEndsWithATransportErrorIsOfferedEndedWithIt() {
        val seen = seenWaiting("transport error", { it.close(immediate(QuicError.ProtocolViolation)) })
        assertEquals("ByPeerTransport", seen.end)
    }

    @Test
    fun aClientThatSendsADatagramAndAStreamThenClosesHasBothRead() {
        val seen = seenAlways("datagram and stream then close", sendDatagram, streamWithFin, closeAtOnce)
        assertEquals(listOf(DATAGRAM), seen.datagrams)
        assertEquals(STREAM, seen.streamBytes)
    }

    @Test
    fun aServerThatStopsInThePassThatCompletedAHandshakeStillOffersWhatItsClientSent() {
        val seen = seen(Delivery.ServerStopsInThePass, Accepts.AfterTheEnd, listOf(sendDatagram))
        assertEquals(listOf(DATAGRAM), seen.datagrams)
        assertEquals("ServerClosed", seen.end)
    }

    /** The server's stop ended it before its offer ran and it held nothing: nobody gets it, and the accept hears of the stop. */
    @Test
    fun aServerThatStopsInThePassThatCompletedAHandshakeOffersNothing() {
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            val next = async { pair.server.next() }
            pair.hold(End.Client)
            pair.runUntil { pair.heldFrom(End.Client) > 0 }
            pair.release(End.Client)
            pair.hold(End.Client)
            pair.runUntil { pair.client.connection.state.value is ConnectionPhase.Established }
            // The packets are at the server's socket and its stop is asked before its next pass reads them.
            pair.deliverHeldNow(End.Client)
            pair.server.parts.beginShutdown()
            pair.runUntil { pair.server.parts.connections == 0 }
            pair.stopServer()
            assertIs<ServerNext.Stopped>(withTimeout(OFFER_WAIT) { next.await() })
        }
    }

    @Test
    fun anEndedConnectionNobodyAcceptedIsGivenBackWhenTheListenerStops() {
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            pair.hold(End.Client)
            pair.runUntil { pair.heldFrom(End.Client) > 0 }
            pair.release(End.Client)
            pair.hold(End.Client)
            pair.runUntil { pair.client.connection.state.value is ConnectionPhase.Established }
            launch { closeAtOnce(pair.client.connection) }
            pair.runFor(SETTLE)
            pair.release(End.Client)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            pair.runFor(PASS)
            pair.stopServer()
            assertIs<ServerNext.Stopped>(withTimeout(OFFER_WAIT) { pair.server.next() }, "nothing is left queued once the listener stopped")
        }
    }

    /** What an accept that waited saw. */
    private fun seenWaiting(
        what: String,
        vararg steps: suspend (CoreConnection) -> Unit,
    ): Seen = same(what, Accepts.Waiting, steps.toList())

    /** What any accept sees: one that waited, and one that came after the end. */
    private fun seenAlways(
        what: String,
        vararg steps: suspend (CoreConnection) -> Unit,
    ): Seen {
        val waiting = same(what, Accepts.Waiting, steps.toList())
        val after = same(what, Accepts.AfterTheEnd, steps.toList())
        assertEquals(waiting, after, "$what: an accept after the end sees what one that waited sees")
        return after
    }

    private fun same(
        what: String,
        accepts: Accepts,
        steps: List<suspend (CoreConnection) -> Unit>,
    ): Seen {
        val onePass = seen(Delivery.OnePass, accepts, steps)
        val perPass = seen(Delivery.OnePerPass, accepts, steps)
        assertEquals(perPass, onePass, "$what: the application sees the same whether the packets come in one pass or one per pass")
        return onePass
    }

    private fun seen(
        delivery: Delivery,
        accepts: Accepts,
        steps: List<suspend (CoreConnection) -> Unit>,
    ): Seen {
        var seen: Seen? = null
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            val client = pair.client.connection
            // The client's first flight leaves; every packet it sends after that waits on the link.
            pair.hold(End.Client)
            pair.runUntil { pair.heldFrom(End.Client) > 0 }
            pair.release(End.Client)
            pair.hold(End.Client)
            pair.runUntil { client.state.value is ConnectionPhase.Established }
            // Each step leaves the client's connection and is let to write its packets before the next: a close that waits
            // on the peer is not awaited, the packets it leaves are held.
            for (step in steps) {
                launch { step(client) }
                pair.runFor(SETTLE)
            }
            // An accept after the end is asked for only then.
            val offered = async(start = if (accepts == Accepts.Waiting) CoroutineStart.DEFAULT else CoroutineStart.LAZY) { pair.accept() }
            val held = pair.heldFrom(End.Client)
            assertTrue(held >= 2, "the handshake's last flight and what the client did are held: $held")
            when (delivery) {
                Delivery.OnePass -> pair.release(End.Client)
                Delivery.ServerStopsInThePass -> {
                    // The packets are at the server's socket and its stop is asked before its next pass reads them.
                    pair.deliverHeldNow(End.Client)
                    pair.server.parts.beginShutdown()
                }
                Delivery.OnePerPass -> {
                    while (pair.heldFrom(End.Client) > 0) {
                        pair.releaseFirst(End.Client)
                        pair.runFor(PASS)
                    }
                    pair.release(End.Client)
                }
            }
            pair.runUntil { client.end() is EdgeEnd.Ended }
            pair.runFor(PASS)
            if (accepts == Accepts.AfterTheEnd) pair.runUntil { pair.server.parts.connections == 0 }
            val server =
                try {
                    withTimeout(OFFER_WAIT) { offered.await() }
                } catch (never: TimeoutCancellationException) {
                    throw AssertionError("$delivery: the server connection was never offered, the handshake completed", never)
                }
            var read: Seen? = null
            launch { read = read(server) }
            pair.runUntil { read != null }
            seen = read
        }
        return assertNotNull(seen)
    }

    private suspend fun read(server: CoreConnection): Seen {
        val ended = assertIs<EdgeEnd.Ended>(server.end(), "the offered connection has ended")
        val datagrams = ArrayList<Int>()
        val channel = server.datagramChannel()
        while (true) {
            val result =
                try {
                    channel.receiveCopied()
                } catch (closed: QuicCloseException) {
                    break
                }
            when (result) {
                is CopiedReceive.Received -> {
                    datagrams += result.datagram.payload.remaining()
                    // The received datagram is the taker's: given back once counted.
                    result.datagram.payload.freeIfNeeded()
                }
                is CopiedReceive.Closed -> break
            }
        }
        var bytes = 0
        var streamEnd = "NoStream"
        try {
            val stream = server.acceptStream()
            streamEnd = "Open"
            while (true) {
                when (val got = stream.read(1.hours) { bytes += it.remaining() }) {
                    is ScopedReadResult.Data<*> -> Unit
                    is ScopedReadResult.End -> {
                        streamEnd = "Finished"
                        break
                    }
                    is ScopedReadResult.Reset -> {
                        streamEnd = "Reset"
                        break
                    }
                }
            }
        } catch (closed: QuicCloseException) {
            if (streamEnd == "Open") streamEnd = "ClosedBeforeFin"
        }
        return Seen(ended.end::class.simpleName.orEmpty(), datagrams, bytes, streamEnd)
    }

    private fun payload(size: Int) =
        BufferFactory.deterministic().allocate(size.bytes).also {
            it.position(size)
            it.resetForRead()
        }

    private companion object {
        const val CODE = 7L
        const val DATAGRAM = 40
        const val STREAM = 2_000
        val SETTLE = 5.milliseconds
        val PASS = 100.milliseconds
        val OFFER_WAIT = 20.seconds
    }
}
