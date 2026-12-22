@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.core.observe.ServerReceivePaused
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose socket fails read after read with an error that has no name: it is read less and less often, on the loop's clock, never
 * given up, and read as before once a datagram came.
 */
class ServerReceivePauseTests {
    private val failure = ReceiveBatchResult.Failed(UdpError.Unnamed(Thrown(IllegalStateException())))

    private fun ServerRig.readsUntil(end: Duration): List<Duration> {
        val reads = ArrayList<Duration>()
        io.onRead = { reads += clock.at.value.nanoseconds }
        var at = clock.at.value
        while (at <= end.inWholeNanoseconds) {
            // A pass every millisecond, as other work on the loop makes them: a resting socket is not read by one.
            pass(at)
            at = clock.at.value + STEP.inWholeNanoseconds
        }
        io.onRead = { }
        return reads
    }

    @Test
    fun aSocketThatFailsEveryReadIsReadLessAndLessOftenAndNeverGivenUp() {
        val rig = ServerRig()
        rig.io.failsWith = failure
        val reads = rig.readsUntil(4.seconds)
        val expected = listOf(0, 10, 30, 70, 150, 310, 630, 1270, 2270, 3270).map { it.milliseconds }
        assertEquals(expected, reads)
        assertTrue(rig.poller.watched.isEmpty(), "a resting socket is off the poller, which would report it at once again")
        assertEquals(emptyList(), rig.io.events.toList(), "the socket stays open")
    }

    @Test
    fun aDatagramBringsTheShortestPauseBackAndTheSocketIsWatchedAgain() {
        val rig = ServerRig()
        rig.io.failsWith = failure
        rig.readsUntil(100.milliseconds)
        rig.io.failsWith = null
        rig.io.arrive(ServerRig.initial(Random(1).nextBytes(8)), ServerRig.peer(1))
        rig.pass(150.milliseconds.inWholeNanoseconds)
        assertEquals(0, rig.io.unread, "read once the pause was over")
        assertEquals(1, rig.poller.watched.size)
        rig.io.failsWith = failure
        rig.pass(200.milliseconds.inWholeNanoseconds)
        assertEquals(listOf(210.milliseconds), rig.readsUntil(229.milliseconds), "the next failure pauses for the shortest time")
    }

    @Test
    fun anObserverIsToldOnceForEachLengthThePauseGrowsTo() {
        val seen = Channel<Observed>(Channel.UNLIMITED)
        val watch = TransportConfig.Default.observe(AllLayers.Warning, Observer { seen.trySend(it) }).watch
        val rig = ServerRig(observe = watch)
        rig.io.failsWith = failure
        rig.readsUntil(4.seconds)
        rig.io.failsWith = null
        rig.io.arrive(ServerRig.initial(Random(1).nextBytes(8)), ServerRig.peer(1))
        rig.readsUntil(5.seconds)
        rig.io.failsWith = failure
        rig.pass(5.seconds.inWholeNanoseconds)
        recordedBlocking {
            val told = List(9) { withTimeout(10.seconds) { assertIs<ServerReceivePaused>(seen.receive()) } }
            val pauses = listOf(10, 20, 40, 80, 160, 320, 640, 1000, 10).map { it.milliseconds }
            assertEquals(pauses, told.map { it.pause })
            assertEquals((1..8).toList() + 1, told.map { it.failures })
        }
    }

    private companion object {
        val STEP = 1.milliseconds
    }
}
