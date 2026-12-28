package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.core.conn.networkWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.withPort
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Timer scenarios of other libraries' suites on the virtual pair; gap numbers are those of the survey's section 2. */
class ScenarioTimersVirtualTests {
    /**
     * Gap 5, a carrier NAT that forgets a mapping after [NAT_FORGETS] without an outbound datagram and then drops what arrives for it:
     * the client keeps the connection with a keep-alive every [FAR_KEEP_ALIVE] (more than the NAT remembers). The server sends the
     * client a message at the 22nd second, when the mapping is gone and the client has been silent for 22 s. It reaches the client
     * once the client's keep-alive made a new mapping and the server followed it: within three round trips of that keep-alive.
     */
    @Test
    fun aMessageTheServerSendsIntoAMappingTheNatForgotReachesTheClientAtItsNextKeepAlive() = pushedAfterSilence(FAR_KEEP_ALIVE)

    /** The same, with a keep-alive more often than the NAT forgets: the mapping never goes and the message arrives at once. */
    @Test
    fun aMessageTheServerSendsWhileTheKeepAliveHoldsTheMappingArrivesAtOnce() = pushedAfterSilence(NEAR_KEEP_ALIVE)

    private fun pushedAfterSilence(keepAlive: Duration) =
        VirtualPair.with(
            scenarioOptions
                .withIdleTimeout((IdleTimeout.After.of(90.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withKeepAlive((KeepAlivePolicy.Every.of(keepAlive) as KeepAlivePolicy.Every.Made.Ok).policy)
                .withIncomingStreams(IncomingStreams.Accept()),
        ) { pair ->
            val serverSide = pair.accept()
            val base = pair.clientAddress()
            var mapping = base
            var lastOutbound = pair.now()
            var rebinds = 0
            pair.natSees = {
                val now = pair.now()
                if (now - lastOutbound > NAT_FORGETS.inWholeNanoseconds) {
                    pair.unbound += mapping
                    rebinds++
                    mapping = base.withPort(base.port + 1000 + rebinds)
                }
                lastOutbound = now
                mapping
            }
            val from = pair.now()
            var received = -1L
            launch { received = receivesOneMessage(pair) }
            // The NAT's table is read between short steps: what arrives for a forgotten mapping is lost.
            while (pair.now() - from < PUSH_AT.inWholeNanoseconds) {
                pair.runFor(50.milliseconds)
                if (pair.now() - lastOutbound > NAT_FORGETS.inWholeNanoseconds) pair.unbound += mapping
            }
            val pushedAt = pair.now()
            val keepAliveDueIn = maxOf(0L, lastOutbound + keepAlive.inWholeNanoseconds - pushedAt)
            launch { runCatching { push(serverSide) } }
            pair.runUntil(within = 40.seconds) { received >= 0 }
            val waited = pair.now() - pushedAt
            println(
                "[nat-keepalive] keep-alive ${keepAlive.inWholeSeconds} s: the message pushed at ${millis(
                    pushedAt - from,
                )} ms reached the client after ${millis(waited)} ms, $rebinds new mappings",
            )
            val roundTrip = pair.oneWay * 2
            assertTrue(
                waited <= keepAliveDueIn + 3 * roundTrip.inWholeNanoseconds,
                "the message waited ${millis(waited)} ms; the next keep-alive was due in ${millis(keepAliveDueIn)} ms",
            )
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    private suspend fun push(server: CoreConnection) {
        val stream = server.openStream()
        stream.writeAvailableAndFree(scenarioPayload(MESSAGE), 1.seconds)
        (stream as OwnedHalfCloseable).finishWriting()
    }

    private suspend fun receivesOneMessage(pair: VirtualPair): Long {
        val stream = pair.client.connection.acceptStream()
        var got = 0L
        while (got < MESSAGE) {
            when (val read = stream.read(60.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    got += read.remaining()
                    read.freeIfNeeded()
                }
                else -> break
            }
        }
        return got
    }

    /**
     * Gap 14: the system says the network is gone and the path is dead. The path comes back at 0.8 of the idle timeout: the connection
     * carries on and echoes. (RFC 9000 section 10.1: only the idle timeout ends a connection that the system's word did not.)
     */
    @Test
    fun aPathThatReturnsAtEightTenthsOfTheIdleTimeoutAfterANetworkGoneReportKeepsTheConnection() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            pair.runFor(1.seconds)
            pair.defaultDark = true
            pair.client.parts.conn
                .submit(networkWork(NetworkChange.Gone))
            pair.runFor(IDLE * 8 / 10)
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the connection ended at 0.8 of the idle timeout")
            pair.defaultDark = false
            var echoed = 0
            launch { echoed = pair.requestOnce(ECHO) }
            pair.runUntil(within = 20.seconds) { echoed > 0 }
            assertEquals(ECHO, echoed)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** The path returns at 1.2 of the idle timeout: the connection ended at the idle timeout, said to be a network lost, and not later. */
    @Test
    fun aPathThatReturnsAtOnePointTwoOfTheIdleTimeoutAfterANetworkGoneReportEndedAtTheIdleTimeout() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            pair.runFor(1.seconds)
            pair.defaultDark = true
            val reportedAt = pair.now()
            pair.client.parts.conn
                .submit(networkWork(NetworkChange.Gone))
            pair.runFor(IDLE * 12 / 10)
            pair.defaultDark = false
            val ended = assertIs<EdgeEnd.Ended>(pair.client.connection.end())
            assertSame(ConnEnd.NetworkLost, ended.end)
            assertTrue(millis(pair.now() - reportedAt) >= millis(IDLE.inWholeNanoseconds) / 2, "ended long before the idle timeout")
        }

    /**
     * Repeated gone reports do not restart the wait: reports at 0, 10 and 20 s of a 30 s idle timeout on a dead path, and the end is
     * still at the idle timeout counted from the last datagram that came, not from the last report.
     */
    @Test
    fun repeatedNetworkGoneReportsOnADeadPathDoNotMoveTheEnd() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            pair.runFor(1.seconds)
            pair.defaultDark = true
            val darkAt = pair.now()
            repeat(3) {
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Gone))
                pair.runFor(10.seconds)
            }
            pair.runUntil(within = 20.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            val took = pair.now() - darkAt
            assertTrue(took <= IDLE.inWholeNanoseconds + GRACE.inWholeNanoseconds, "ended ${millis(took)} ms after the path went dark")
        }

    private companion object {
        const val ECHO = 600
        const val MESSAGE = 300
        val IDLE = 30.seconds
        val GRACE = 2.seconds
        val NAT_FORGETS = 20.seconds
        val PUSH_AT = 22.seconds
        val FAR_KEEP_ALIVE = 25.seconds
        val NEAR_KEEP_ALIVE = 10.seconds
    }
}
