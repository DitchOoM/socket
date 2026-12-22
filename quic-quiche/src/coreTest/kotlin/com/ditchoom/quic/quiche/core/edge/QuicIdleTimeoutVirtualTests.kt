package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.resolveStreamReadPolicy
import com.ditchoom.quic.quiche.resolveStreamWritePolicy
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The idle-timeout, keepalive, stream-silence and stalled-handshake claims, on a real core client and server on one
 * virtual clock over a link of 30 ms each way: the twin of what `QuicIdleTimeoutTestSuite` waited out in real seconds on
 * four platforms. Every time here is exact, and the suite keeps one real test of the real clock and socket.
 */
class QuicIdleTimeoutVirtualTests {
    private fun options(
        idle: Duration,
        configure: QuicOptions.() -> QuicOptions = { this },
    ) = QuicOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("test")))
        .withPeerVerification(PeerVerification.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(idle) as IdleTimeout.After.Made.Ok).timeout)
        .withPmtuDiscovery(PmtuDiscovery.Off)
        .withIncomingStreams(IncomingStreams.Accept())
        .configure()

    // ---- idle timeout ------------------------------------------------------------------------------

    @Test
    fun anIdleConnectionEndsAPendingReadWithTheLocalIdleTimeoutOneIdleTimeoutAfterItsProbe() =
        VirtualPair.with(options(IDLE)) { pair ->
            val serverCore = pair.accept()
            val server = serverCore.public()
            val client = pair.client.connection.public()
            val serving = launch { server.handleStreams { echo(this as QuicStream) } }
            try {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertEquals("warmup", roundTrip(pair, stream, "warmup"))
                // From now on nothing the server sends reaches the client: its last receipt is fixed, and the probe it sends is
                // the last thing that restarts its idle timer (RFC 9000 10.1); the server hears it a half round trip later.
                pair.link.impair(End.Client) { drop(probability = 1.0) }
                val lostBefore = pair.link.counts.lost
                val probeAt = pair.now()
                put(pair, stream, "probe")
                var ended: String? = null
                var endedAt = -1L
                val seen = ArrayList<Any>()
                launch {
                    val noData =
                        stream.receive.seam
                            .read(Deadline.Within(READ_TIMEOUT)) { it.remaining() }
                            .fold({ throw AssertionError("a read pending across the idle timeout delivered $it bytes") }, { it })
                    seen += noData
                    endedAt = pair.now()
                }
                pair.runUntil(within = READ_TIMEOUT) { endedAt >= 0 }
                val read =
                    assertIs<ScopedRead.End.ConnectionEnded>(
                        seen.single(),
                        "the pending read ends with the connection, within $READ_TIMEOUT",
                    )
                assertIs<QuicConnectionEnd.TimedOut.Idle>(read.end, "the read ends in the local idle timeout that ended the connection")
                assertEquals(2_000_000_000L, endedAt - probeAt, "the client idles out one idle timeout after its probe, exactly")
                assertTrue(
                    pair.link.counts.lost > lostBefore,
                    "the server answered into the void, which the deaf client dropped, so the probe proved something",
                )
                pair.runUntil(within = IDLE * 3) { serverCore.end() is EdgeEnd.Ended }
                assertTrue(
                    pair.now() - probeAt > 2_000_000_000L,
                    "the server's idle timer is the later one, so the client's is the one that fired",
                )
            } finally {
                serving.cancel()
            }
        }

    /**
     * Nothing is cancelled when an idle connection ends: a block waiting on it returns with the end, a client's and a server handler's.
     * It ran on real sockets with a timeout of a second, until a server loop first run 1.17 s after it was made (an iOS simulator at a
     * load of 240) let the client idle out in its own handshake, before there was a connection to wait on.
     */
    @Test
    fun aWaitingBlockOfEitherEndReturnsWithTheIdleTimeout() =
        VirtualPair.with(options(IDLE)) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var handled: QuicConnectionEnd? = null
            var waited: QuicConnectionEnd? = null
            var handledAt = -1L
            var waitedAt = -1L
            launch { handled = server.handleStreams { }.also { handledAt = pair.now() } }
            launch { waited = client.awaitEnd().also { waitedAt = pair.now() } }
            pair.runUntil(within = IDLE * 3) { handled != null && waited != null }
            assertIs<QuicConnectionEnd.TimedOut.Idle>(waited, "the client's block")
            assertIs<QuicConnectionEnd.TimedOut.Idle>(handled, "the server's handler")
            // Each end counts from the last datagram that reached it: the other's last one, a link's delay after it left.
            val oneWay = pair.oneWay.inWholeNanoseconds
            assertEquals(
                listOf(IDLE.inWholeNanoseconds, IDLE.inWholeNanoseconds),
                listOf(waitedAt - (pair.sentBy(End.Server).last().at + oneWay), handledAt - (pair.sentBy(End.Client).last().at + oneWay)),
                "the client's and the server's silence before each ended",
            )
        }

    // ---- keepalive ---------------------------------------------------------------------------------

    @Test
    fun aKeepaliveBelowTheIdleTimeoutKeepsAnOtherwiseIdleConnectionAliveOneAndAHalfWindowsAndItEchoesAfter() =
        survivesIdle(KEEPALIVE_IDLE, KEEPALIVE_INTERVAL, KEEPALIVE_WAIT, KEEPALIVE_SENT)

    @Test
    fun aKeepaliveSurvivesManyIdleTimeoutWindowsNotJustTheFirstExtension() = survivesIdle(MANY_IDLE, MANY_INTERVAL, MANY_WAIT, MANY_SENT)

    private fun survivesIdle(
        idle: Duration,
        interval: Duration,
        wait: Duration,
        sent: List<Long>,
    ) = VirtualPair.with(
        options(idle) {
            withStreamReadPolicy(
                Deadline.UntilClosed,
            ).withKeepAlive((KeepAlivePolicy.Every.of(interval) as KeepAlivePolicy.Every.Made.Ok).policy)
        },
    ) { pair ->
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        val serving = launch { server.handleStreams { echo(this as QuicStream) } }
        try {
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            assertEquals("warmup", roundTrip(pair, stream, "warmup"))
            val from = pair.now()
            pair.runFor(wait)
            assertEquals(
                EdgeEnd.Open,
                pair.client.connection.end(),
                "the client idle-closed despite its keepalive after $wait (${wait / idle}x the idle timeout)",
            )
            assertIs<QuicConnectionLife.Open>(client.life())
            assertEquals("still-alive", roundTrip(pair, stream, "still-alive"))
            val pings = pair.sentBy(End.Client, from).filter { it.at < from + wait.inWholeNanoseconds }
            assertEquals(sent, pings.map { (it.at - from) / 1_000_000 }, "the client's own timer pinged once per interval of silence")
        } finally {
            serving.cancel()
        }
    }

    // ---- stream silence ----------------------------------------------------------------------------

    @Test
    fun aSilentPeersStreamStarvesAReadAtItsDeadlineWhileTheConnectionStaysHealthy() =
        VirtualPair.with(
            options(SILENCE_IDLE) {
                withKeepAlive((KeepAlivePolicy.Every.of(500.milliseconds) as KeepAlivePolicy.Every.Made.Ok).policy)
            },
        ) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val never = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.handleStreams {
                        val stream = this as QuicStream
                        stream.receive.seam.read { it.remaining() }
                        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(text("hi"), SendEnd.More))
                        never.await()
                    }
                }
            try {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                put(pair, stream, "hello")
                assertEquals(
                    Deadline.UntilClosed,
                    resolveStreamReadPolicy(options(SILENCE_IDLE)),
                    "a stream read has no limit unless the app sets one",
                )
                assertEquals(Deadline.UntilClosed, resolveStreamWritePolicy(options(SILENCE_IDLE)), "nor does a write")
                val policy = Deadline.Within(15.seconds) // the app's own: the limit a read asks for
                assertEquals("hi", readText(pair, stream, policy.duration))
                val asked = pair.now()
                val starved = Got()
                reading(stream, policy.duration, starved)
                pair.runUntil(within = 20.seconds) { starved.value != null }
                assertEquals(
                    "deadline",
                    starved.value,
                    "the silent stream's read starves at the stream's deadline, not at the connection's end",
                )
                assertEquals(15.seconds.inWholeNanoseconds, pair.now() - asked, "at the app's deadline, exactly")
                assertIs<QuicConnectionLife.Open>(
                    client.life(),
                    "the connection under the starved stream is healthy: its pings flowed all along",
                )
            } finally {
                serving.cancel()
            }
        }

    @Test
    fun anUntilClosedReadWaitsOutASilenceBeyondTheDefaultDeadlineAndTheSecondWriteArrives() =
        VirtualPair.with(options(SILENCE_IDLE) { withStreamReadPolicy(Deadline.UntilClosed) }) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val goOn = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.handleStreams {
                        val stream = this as QuicStream
                        stream.receive.seam.read { it.remaining() }
                        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(text("hi"), SendEnd.More))
                        goOn.await()
                        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(text("bye"), SendEnd.Finish))
                    }
                }
            try {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                put(pair, stream, "hello")
                assertEquals("hi", readText(pair, stream, 5.seconds))
                assertEquals(
                    Deadline.UntilClosed,
                    resolveStreamReadPolicy(options(SILENCE_IDLE) { withStreamReadPolicy(Deadline.UntilClosed) }),
                )
                val second = Got()
                reading(stream, 1_000.seconds, second)
                pair.runFor(SILENCE_GAP)
                assertEquals(null, second.value, "the read is still waiting after $SILENCE_GAP, past the default 15 s deadline")
                assertIs<QuicConnectionLife.Open>(client.life())
                val released = pair.now()
                goOn.complete(Unit)
                pair.runUntil(within = 5.seconds) { second.value != null }
                assertEquals("bye", second.value, "the second write arrived on the held-open read")
                assertEquals(pair.oneWay.inWholeNanoseconds, pair.now() - released, "the second write arrived one way after it was sent")
            } finally {
                serving.cancel()
            }
        }

    // ---- stalled handshakes ------------------------------------------------------------------------

    /** The network carries nothing either way: a peer that never answers. */
    private val silentPeer: FakeDatagramLink.() -> Unit = {
        impair(End.Server) { drop(probability = 1.0) }
        impair(End.Client) { drop(probability = 1.0) }
    }

    @Test
    fun aHandshakeStalledPastTheBoundEndsAsAHandshakeTimeoutAtTheBoundNotAtTheIdleTimer() =
        VirtualPair.with(
            options(STALLED_IDLE) { withHandshakePolicy(HandshakePolicy.Bounded(STALL_BOUND)) },
            start = PairStart.Started,
            network = silentPeer,
        ) { pair ->
            pair.runUntil(within = STALLED_IDLE) { pair.client.connection.end() is EdgeEnd.Ended }
            assertEquals(
                STALL_BOUND.inWholeNanoseconds,
                pair.now(),
                "the bound that fired is the handshake's, exactly, not the idle timer $STALLED_IDLE away",
            )
            val end = assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end
            assertIs<ConnEnd.HandshakeTimedOut>(end, "a stalled handshake ends as a handshake timeout: $end")
        }

    @Test
    fun aResumedHandshakeStalledPastTheBoundIsNotEndedByTheTicketsIdleTimeout() {
        val ticket = ticketOfAServerWithIdle(REMEMBERED_IDLE)
        VirtualPair.with(
            options(STALLED_IDLE) {
                withHandshakePolicy(HandshakePolicy.Bounded(RESUMED_BOUND)).withResumption(QuicResumption.Resume(ticket))
            },
            start = PairStart.Started,
            network = silentPeer,
        ) { pair ->
            pair.runUntil(within = STALLED_IDLE) { pair.client.connection.end() is EdgeEnd.Ended }
            assertEquals(
                RESUMED_BOUND.inWholeNanoseconds,
                pair.now(),
                "only the establishment bound may end it: the ticket's $REMEMBERED_IDLE (quiche's 3 s floor) was for 0-RTT, which it sends none of",
            )
            assertIs<ConnEnd.HandshakeTimedOut>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
        }
    }

    /** A session ticket of a server that ran with an idle timeout of [idle] and is gone. */
    private fun ticketOfAServerWithIdle(idle: Duration): QuicSessionTicket {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(options(idle) { withSessionStore(QuicSessionStore.NotKept) }) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            issued = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
        }
        return checkNotNull(issued)
    }

    private companion object {
        val IDLE = 2.seconds
        val READ_TIMEOUT = 10.seconds
        val KEEPALIVE_IDLE = 6.seconds
        val KEEPALIVE_INTERVAL = 1.seconds
        val KEEPALIVE_WAIT = 9.seconds
        val MANY_IDLE = 2.seconds
        val MANY_INTERVAL = 500.milliseconds
        val MANY_WAIT = 9.seconds

        /** When the client's datagrams left after the warmup (ms since it): a ping every interval, and the acknowledgement of the server's reply to it. */
        val KEEPALIVE_SENT = listOf(0L, 1000, 2060, 3060, 4120, 5120, 6180, 7180, 8240)
        val MANY_SENT = listOf(0L, 500, 1060, 1560, 2120, 2620, 3180, 3680, 4240, 4740, 5300, 5800, 6360, 6860, 7420, 7920, 8480, 8980)
        val SILENCE_IDLE = 60.seconds
        val SILENCE_GAP = 18.seconds
        val STALLED_IDLE = 30.seconds
        val STALL_BOUND = 2.seconds
        val RESUMED_BOUND = 5.seconds
        val REMEMBERED_IDLE = 1.seconds
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private fun text(payload: String): ReadBuffer {
        val out = BufferPool.io.allocate(payload.length.bytes)
        out.writeText(payload)
        out.resetForRead()
        return out
    }

    /** Writes [payload] on [stream] and runs the pair until it is taken. */
    private suspend fun CoroutineScope.put(
        pair: VirtualPair,
        stream: QuicStream,
        payload: String,
    ) {
        var written: StreamWrite? = null
        launch { written = stream.send.seam.writeAndFree(text(payload), SendEnd.More) }
        pair.runUntil { written != null }
        assertIs<StreamWrite.Written>(written, "the write of $payload was not taken")
    }

    /** What a read met, once it has. */
    private class Got {
        var value: String? = null
    }

    /** Starts one read of [stream] under [within]; [into] gets its text, `deadline`, or why not. */
    private fun CoroutineScope.reading(
        stream: QuicStream,
        within: Duration,
        into: Got,
    ) = launch {
        into.value =
            stream.receive.seam
                .read(Deadline.Within(within)) { it.readText(it.remaining()) }
                .fold({ it }, { if (it === ScopedRead.DeadlinePassed) "deadline" else "no: $it" })
    }

    private suspend fun CoroutineScope.readText(
        pair: VirtualPair,
        stream: QuicStream,
        within: Duration,
    ): String {
        val got = Got()
        reading(stream, within, got)
        pair.runUntil(within = within + 1.seconds) { got.value != null }
        return checkNotNull(got.value)
    }

    private suspend fun CoroutineScope.roundTrip(
        pair: VirtualPair,
        stream: QuicStream,
        payload: String,
    ): String {
        put(pair, stream, payload)
        return readText(pair, stream, 5.seconds)
    }

    /** Echoes [stream] until it or its connection ends; the end is the echo's, not a failure. */
    private suspend fun echo(stream: QuicStream) {
        while (true) {
            val chunk =
                stream.receive.seam
                    .read(Deadline.UntilClosed) { it.readText(it.remaining()) }
                    .fold({ it }, { return })
            stream.send.seam.writeAndFree(text(chunk), SendEnd.More)
        }
    }
}
