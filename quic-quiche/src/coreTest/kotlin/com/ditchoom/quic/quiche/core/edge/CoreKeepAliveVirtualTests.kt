package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.keepAliveIntervalNanos
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Keepalive on a real core client and server over a 60 ms round trip, on virtual time: an idle connection pings after
 * the interval and outlives its idle timeout, and with keepalive off it sends nothing and ends at the idle timeout.
 */
class CoreKeepAliveVirtualTests {
    private val idle = 2.seconds
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(idle) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun anIdleConnectionWithKeepaliveOutlivesItsIdleTimeoutManyTimesOver() =
        VirtualPair.with(
            options.withKeepAlive((KeepAlivePolicy.Every.of(500.milliseconds) as KeepAlivePolicy.Every.Made.Ok).policy),
        ) { pair ->
            val serverSide = pair.accept()
            val from = pair.now()
            pair.runFor(idle * 5)
            assertEquals(EdgeEnd.Open, pair.client.connection.end(), "the client is still open after five idle timeouts")
            assertEquals(EdgeEnd.Open, serverSide.end(), "so is the server")
            val pings = pair.sentBy(End.Client, from).size
            assertTrue(pings in MIN_PINGS..MAX_PINGS, "the client pinged about every 500 ms for ten seconds: $pings datagrams")
        }

    @Test
    fun aPingGoesOutOnlyAfterTheIntervalOfSilence() =
        VirtualPair.with(
            options.withKeepAlive((KeepAlivePolicy.Every.of(800.milliseconds) as KeepAlivePolicy.Every.Made.Ok).policy),
        ) { pair ->
            pair.accept()
            val from = pair.now()
            pair.runFor(700.milliseconds)
            assertEquals(0, pair.sentBy(End.Client, from).size, "nothing is sent while the connection is still within the interval")
            pair.runFor(300.milliseconds)
            assertTrue(pair.sentBy(End.Client, from).isNotEmpty(), "a ping went out once the interval of silence passed")
        }

    /** A call that only waits for a stream has no limit of its own while others run: the connection must not be kept by pings nobody answers. */
    @Test
    fun keepaliveDoesNotHoldAConnectionWhosePeerIsGone() =
        VirtualPair.with(
            options.withKeepAlive((KeepAlivePolicy.Every.of(500.milliseconds) as KeepAlivePolicy.Every.Made.Ok).policy),
        ) { pair ->
            pair.accept().let { }
            pair.runFor(1.seconds)
            pair.link.impair(End.Client) { drop(probability = 1.0) }
            val from = pair.now()
            pair.runUntil(within = idle * 3) { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.IdleTimeout>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertTrue(pair.sentBy(End.Client, from).size > 1, "it pinged on, and that did not count as life")
            assertTrue(pair.now() - from <= (idle + 500.milliseconds).inWholeNanoseconds, "one ping restarts the timer, no later one does")
        }

    @Test
    fun withoutKeepaliveAnIdleConnectionSendsNothingAndEndsAtItsIdleTimeout() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val from = pair.now()
            pair.runFor(1.seconds)
            assertEquals(0, pair.sentBy(End.Client, from).size, "an idle connection sends nothing without keepalive")
            pair.runUntil(within = idle * 3) { serverSide.end() is EdgeEnd.Ended && pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.IdleTimeout>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
        }

    /** RFC 9000 section 10.1: the idle timeout is the smaller of the two ends', and only the peer's parameters say what that is. */
    @Test
    fun aClientsKeepaliveHoldsAgainstAServerWithAShorterIdleTimeout() =
        holdsAgainstTheOtherEnd(clientIdle = 60.seconds, serverIdle = 30.seconds, End.Client)

    @Test
    fun aServersKeepaliveHoldsAgainstAClientWithAShorterIdleTimeout() =
        holdsAgainstTheOtherEnd(clientIdle = 30.seconds, serverIdle = 60.seconds, End.Server)

    /** The peer counts at least three PTOs whatever it names (RFC 9000 section 10.1): a ping each half of that keeps the connection. */
    @Test
    fun anIdleTimeoutCountsAtLeastThreeProbeTimeouts() {
        val pto = 40.milliseconds.inWholeNanoseconds
        val second = 1.seconds.inWholeNanoseconds
        assertEquals(60.milliseconds.inWholeNanoseconds, keepAliveIntervalNanos(asked = second, peerIdleMillis = 1, ptoNanos = pto))
        assertEquals(pto, keepAliveIntervalNanos(asked = pto, peerIdleMillis = 1, ptoNanos = pto), "the app asked for more")
        assertEquals(second, keepAliveIntervalNanos(asked = second, peerIdleMillis = 0, ptoNanos = pto), "it has no idle timeout")
        VirtualPair.with(
            options.withKeepAlive((KeepAlivePolicy.Every.of(1.seconds) as KeepAlivePolicy.Every.Made.Ok).policy),
            serverOptions = {
                options
                    .withIdleTimeout(
                        (IdleTimeout.After.of(1.milliseconds) as IdleTimeout.After.Made.Ok).timeout,
                    ).forServer()
            },
        ) { pair ->
            val serverSide = pair.accept()
            val from = pair.now()
            pair.runFor(2.seconds)
            assertEquals(EdgeEnd.Open, pair.client.connection.end(), "the client")
            assertEquals(EdgeEnd.Open, serverSide.end(), "the server that named 1 ms")
            val sent = pair.sentBy(End.Client, from).size
            assertTrue(sent in 1..80, "a ping each one and a half PTOs, and a PTO is 25 ms and more: $sent datagrams in 2 s")
        }
    }

    private fun holdsAgainstTheOtherEnd(
        clientIdle: Duration,
        serverIdle: Duration,
        pings: End,
    ) {
        fun QuicClientOptions.ofEnd(
            end: End,
            idle: Duration,
        ) = withIdleTimeout((IdleTimeout.After.of(idle) as IdleTimeout.After.Made.Ok).timeout).withKeepAlive(
            if (end == pings) (KeepAlivePolicy.Every.of(45.seconds) as KeepAlivePolicy.Every.Made.Ok).policy else KeepAlivePolicy.Off,
        )
        VirtualPair.with(
            options.ofEnd(End.Client, clientIdle),
            serverOptions = { options.ofEnd(End.Server, serverIdle).forServer() },
        ) { pair ->
            val serverSide = pair.accept()
            val from = pair.now()
            pair.runFor(120.seconds)
            assertEquals(EdgeEnd.Open, pair.client.connection.end(), "the client after four of the shorter idle timeouts")
            assertEquals(EdgeEnd.Open, serverSide.end(), "the server after four of the shorter idle timeouts")
            val sent = pair.sentBy(pings, from).size
            assertTrue(sent in 7..16, "a ping each 15 s, half the 30 s the connection really has: $sent datagrams")
        }
    }

    private companion object {
        const val MIN_PINGS = 10
        const val MAX_PINGS = 60
    }
}
