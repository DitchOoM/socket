@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Two connects of one process to one peer whose configs read different clocks, as a replay beside a live client: the setup lane keeps the
 * peer's route for both, and neither connect may fail for the other's clock.
 */
class RouteAnswersAcrossClocksTests {
    /** A clock of its own that runs with the process's, [ahead] of it (or behind it, below zero). */
    private class Shifted(
        private val ahead: Long,
    ) : Clock {
        override fun now(): Nanos = Nanos(MonotonicClock.now().raw + ahead)

        override suspend fun sleepUntil(time: Nanos) = MonotonicClock.sleepUntil(Nanos(time.raw - ahead))
    }

    private val ahead = Clocks(Shifted(HOUR), kotlin.time.Clock.System)

    @Test
    fun aConnectOnAnotherClockAfterOneOnTheProcesss() = connectsInTurn(Clocks.System, ahead)

    @Test
    fun aConnectOnTheProcesssClockAfterOneOnAnother() = connectsInTurn(ahead, Clocks.System)

    private fun connectsInTurn(
        first: Clocks,
        second: Clocks,
    ) = recordedBlocking {
        withCoreEchoServer(realClock) { server ->
            for (clocks in listOf(first, second)) {
                val client = connectCore(realClock, server.port, clocks = clocks, loops = realClock.loops)
                val sent = byteArrayOf(1, 2, 3)
                assertContentEquals(sent, echoOver(client.connection.openStream(), sent))
                client.connection.close(QuicError.NoError)
            }
        }
    }

    private companion object {
        const val HOUR = 3_600_000_000_000L
    }
}
