package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.quic.AcceptQueueLength
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.LeftUnread
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The line of connections that wait for an accept, at a real server: how many it keeps, whom it refuses, and who leaves it. */
class RefusedAtFirstPacketTests {
    private val one = assertIs<AcceptQueueLength.Made.Ok>(AcceptQueueLength.of(1)).length

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout(assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(30.seconds)).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)

    private fun withPair(
        line: AcceptQueueLength = one,
        earlyData: EarlyDataRule = EarlyDataRule.Refused,
        serverConfig: (Clocks) -> ServerConfig = { ServerConfig(clocks = it) },
        body: suspend CoroutineScope.(VirtualPair) -> Unit,
    ) = VirtualPair.with(
        options,
        tls = platformTlsConfig(),
        serverConfig = serverConfig,
        serverOptions = { it.withAcceptQueue(line).withEarlyDataRule(earlyData) },
        body = body,
    )

    /** The network drops what the client's present socket sends: its server hears nothing of its end. */
    private fun VirtualPair.vanishClient() {
        deadClientPorts += clientPort()
    }

    @Test
    fun aClientThatFindsTheLineFullIsRefusedAndNothingIsKeptOfIt() =
        withPair { pair ->
            pair.vanishClient()
            val accepted = pair.server.counts.accepted
            val refused = pair.reconnect(options)
            pair.runUntil(within = 1.seconds) { refused.connection.end() is EdgeEnd.Ended }
            val end = assertIs<ConnEnd.ByPeerTransport>(assertIs<EdgeEnd.Ended>(refused.connection.end()).end)
            assertEquals(QuicError.ConnectionRefused, end.error)
            assertEquals(1L, pair.server.counts.refusalsSent)
            assertEquals(accepted, pair.server.counts.accepted, "quiche was asked for a connection")
            assertEquals(1, pair.server.parts.connections)
            assertEquals(0L, pair.server.parts.handshakesInProgress())

            // The one that waits is accepted, so there is room.
            pair.accept()
            pair.vanishClient()
            val next = pair.reconnect(options)
            pair.runUntil { pair.server.waiting == 1 }
            assertIs<EdgeEnd.Open>(next.connection.end())
        }

    /** Handshakes that ran while the line had room can finish when it has none: the bound holds, and the client is told. */
    @Test
    fun aConnectionThatShookHandsAsTheLineFilledIsClosedAsRefused() =
        withPair { pair ->
            val server = pair.accept()
            val line = AcceptLine<CoreConnection>(one, 16.MiB)
            ServerOffer(line, server, pair.server.counts).run()
            assertEquals(1, line.waiting)
            ServerOffer(line, server, pair.server.counts).run()
            assertEquals(1L, pair.server.counts.refusedAtLine)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            val end = assertIs<ConnEnd.ByPeerTransport>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertEquals(QuicError.ConnectionRefused, end.error)
        }

    /** What its client sent was acknowledged, so an accept that comes later gets it; until then it is one of those that wait. */
    @Test
    fun aConnectionThatEndsWithUnreadBytesWaitsOnAndIsAcceptedWithThem() =
        withPair { pair ->
            endWithBytes(pair, 100)
            assertEquals(1, pair.server.waiting)
            val refused = pair.reconnect(options)
            pair.runUntil(within = 1.seconds) { refused.connection.end() is EdgeEnd.Ended }
            assertEquals(1L, pair.server.counts.refusalsSent)

            val accepted = pair.accept()
            assertIs<ConnEnd.ByPeerTransport>(assertIs<EdgeEnd.Ended>(accepted.end()).end)
            var read = 0
            val stream = accepted.acceptStream()
            while (true) {
                when (stream.read(1.hours) { read += it.remaining() }) {
                    is ScopedReadResult.Data<*> -> Unit
                    is ScopedReadResult.End -> break
                    is ScopedReadResult.Reset -> error("the stream was finished")
                }
            }
            assertEquals(100, read)
            assertEquals(0, pair.server.waiting)
        }

    /** Those that ended hold as much as they may: no client is let in for more, until an accept takes them. */
    @Test
    fun whileTheEndedOnesHoldAsMuchAsTheyMayANewClientIsRefused() =
        withPair(AcceptQueueLength.Default, serverConfig = { ServerConfig(waitingRoom = 100.bytes, clocks = it) }) { pair ->
            endWithBytes(pair, 100)
            val refused = pair.reconnect(options)
            pair.runUntil(within = 1.seconds) { refused.connection.end() is EdgeEnd.Ended }
            assertEquals(1L, pair.server.counts.refusalsSent)

            pair.accept()
            val next = pair.reconnect(options)
            pair.runUntil { pair.server.waiting == 1 }
            assertIs<EdgeEnd.Open>(next.connection.end())
        }

    /** An open one that nobody accepts yet counts with what it received; it is not cut for that. */
    @Test
    fun whileTheOpenOnesHoldAsMuchAsTheyMayANewClientIsRefusedAndTheyGoOn() =
        withPair(AcceptQueueLength.Default, serverConfig = { ServerConfig(waitingRoom = 1_000.bytes, clocks = it) }) { pair ->
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(bytes(1_000), 1.hours)
                stream.finishWriting()
            }
            pair.runFor(1.seconds)
            assertEquals(1, pair.server.waiting)
            pair.vanishClient()
            val refused = pair.reconnect(options)
            pair.runUntil(within = 1.seconds) { refused.connection.end() is EdgeEnd.Ended }
            assertEquals(1L, pair.server.counts.refusalsSent)

            assertIs<EdgeEnd.Open>(pair.accept().end())
            pair.vanishClient()
            pair.reconnect(options)
            pair.runUntil { pair.server.waiting == 1 }
        }

    /** One that was let in before and ends with bytes too is let go, and counted. */
    @Test
    fun oneThatEndsWhileTheEndedOnesHoldAsMuchAsTheyMayIsLetGoAndCounted() =
        withPair { pair ->
            val server = pair.accept()
            val line = AcceptLine<CoreConnection>(AcceptQueueLength.Default, 100.bytes)
            val first = line.ticket()
            line.offer(first, server)
            assertEquals(Settled.Stays, line.ends(first, LeftUnread.Held(100L)))

            val offer = ServerOffer(line, server, pair.server.counts)
            offer.run()
            assertEquals(2, line.waiting)
            endWithBytes(pair, 100)
            assertTrue(assertIs<EdgeEnd.Ended>(server.end()).held.unread().bytes > 0L)
            offer.ended()
            assertEquals(1, line.waiting)
            assertEquals(1L, pair.server.counts.endedNotKept)
            assertEquals(0L, assertIs<EdgeEnd.Ended>(server.end()).held.unread().bytes, "what it held went back")
        }

    /** The pair's client sends [count] bytes on a finished stream and closes; returns once the server's part of the connection is freed. */
    private suspend fun CoroutineScope.endWithBytes(
        pair: VirtualPair,
        count: Int,
    ) {
        launch {
            val stream = pair.client.connection.openStream()
            stream.writeFully(bytes(count), 1.hours)
            stream.finishWriting()
        }
        pair.runFor(1.seconds)
        pair.client.connection.closeNow(QuicError.NoError)
        pair.runUntil { pair.server.parts.connections == 0 }
    }

    @Test
    fun aConnectionThatEndsWithNothingToReadLeavesTheLine() =
        withPair { pair ->
            assertEquals(1, pair.server.waiting)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.server.parts.connections == 0 }
            assertEquals(0, pair.server.waiting)

            val accept = async { CoreListener(pair.server, Serves.Confirmed).accept(Deadline.UntilClosed) }
            pair.runFor(1.seconds)
            assertFalse(accept.isCompleted, "a connection that ended was accepted")
            val next = pair.reconnect(options)
            pair.runUntil { accept.isCompleted }
            assertIs<QuicAccept.Accepted<*>>(accept.await())
            assertIs<EdgeEnd.Open>(next.connection.end())
        }

    /** Four came and two of them ended with nothing to read: who asks for four gets the other two, and waits on for the next two that come. */
    @Test
    fun acceptsForAllThatCameGetTheOnesThatStayedAndWaitForMore() =
        withPair(AcceptQueueLength.Default) { pair ->
            // The first and the fourth stay: their server hears nothing of the end their clients come to when the next one takes their place.
            pair.vanishClient()
            pair.reconnect(options)
            pair.runUntil { pair.server.waiting == 2 }
            repeat(2) {
                pair.client.connection.closeNow(QuicError.NoError)
                pair.runUntil { pair.server.waiting == 1 && pair.server.parts.connections == 1 }
                pair.reconnect(options)
                pair.runUntil { pair.server.waiting == 2 }
            }
            assertEquals(4L, pair.server.counts.accepted)

            var taken = 0
            val all =
                launch {
                    repeat(4) {
                        pair.accept()
                        taken++
                    }
                }
            pair.runFor(1.seconds)
            assertEquals(2, taken)
            assertEquals(0, pair.server.waiting)
            assertFalse(all.isCompleted, "one that ended with nothing to read was accepted")

            pair.vanishClient()
            pair.reconnect(options)
            pair.runUntil { taken == 3 }
            pair.vanishClient()
            pair.reconnect(options)
            pair.runUntil { taken == 4 }
        }

    /** Offered at its 0-RTT, and its client is never heard again: its handshake fails while it waits. */
    @Test
    fun aConnectionWhoseHandshakeFailsAfterItsEarlyDataWasAcceptedIsNeverAccepted() {
        withPair(earlyData = EarlyDataRule.Accepted) { pair ->
            pair.accept()
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            val ticket = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
            val resumption =
                QuicResumption.ResumeWithEarlyData(ticket) {
                    open()
                }
            val lost = pair.reconnect(options.withResumption(resumption))
            val block = launch { lost.connection.runEarlyData(resumption, lost.offer) { lost.connection.established() } }
            pair.runUntil { pair.server.waiting == 1 }
            assertEquals(1L, pair.server.parts.handshakesInProgress(), "it was offered before its handshake completed")
            pair.vanishClient()
            pair.runUntil(within = 60.seconds) { pair.server.parts.handshakesInProgress() == 0L }
            block.cancel()

            val next = async { CoreListener(pair.server, Serves.Confirmed).accept(Deadline.UntilClosed) }
            pair.runFor(1.seconds)
            assertFalse(next.isCompleted, "a connection that was never established was accepted")
            pair.reconnect(options)
            pair.runUntil { next.isCompleted }
            assertIs<QuicAccept.Accepted<*>>(next.await())
        }
    }

    private fun bytes(count: Int) =
        BufferFactory.managed().allocate(count.bytes).apply {
            repeat(count) { writeByte(1) }
            resetForRead()
        }
}
