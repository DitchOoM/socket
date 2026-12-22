@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.ServerReceivePaused
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.StubQuicheApi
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
    /** quiche that writes the versions it speaks. */
    private class NegotiatingApi(
        real: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by real {
        override fun negotiateVersion(
            scidAddr: Long,
            scidLen: Int,
            dcidAddr: Long,
            dcidLen: Int,
            outAddr: Long,
            outLen: Int,
        ): Int = VN_LENGTH
    }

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
        assertEquals(PAUSED_READS, reads)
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

    /**
     * The first pause ends while an answer still waits for room. The socket is not read then, as the answers to one more read might not fit, so no
     * pause follows and the loop has no deadline: it is the poller, which watches the socket again, that has to be asked to tell of the room.
     */
    @Test
    fun aSendThatStillWaitsWhenThePauseIsOverLeavesWhenThePollerTellsOfRoomAndTheReadsGoOn() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.failsWith = failure
        rig.io.sendBufferFull = true
        // Owed an answer (the versions the server speaks), which finds no room.
        rig.io.arrive(ServerRig.initial(Random(1).nextBytes(8), version = 0x1a2a3a4a), ServerRig.peer(1))
        val reads = ArrayList<Duration>()
        rig.io.onRead = { reads += rig.clock.at.value.nanoseconds }
        val sent = ArrayList<Duration>()
        rig.io.onSend = { if (!rig.io.sendBufferFull) sent += rig.clock.at.value.nanoseconds }
        rig.wakesUntil(2.seconds, roomAt = ROOM_AT) { at -> if (at >= ROOM_AT) rig.io.sendBufferFull = false }
        assertEquals(listOf(ROOM_AT), sent)
        assertEquals(listOf(0, 700, 720, 760, 840, 1000, 1320, 1960).map { it.milliseconds }, reads)
    }

    /** The ordinary case of a busy server: a connection has something to send in the middle of a pause, and finds the socket full. */
    @Test
    fun aSendThatFindsNoRoomInTheMiddleOfAPauseLeavesSoonAfterThereIsRoom() {
        val api = StubQuicheApi()
        val rig = ServerRig(api)
        // The connection's own timer goes off at 700 ms; the pause it falls into lasts from 630 to 1,270.
        api.connTimeout = ROOM_AT
        rig.io.failsWith = failure
        rig.io.arrive(ServerRig.initial(Random(1).nextBytes(8)), ServerRig.peer(1))
        val reads = ArrayList<Duration>()
        rig.io.onRead = { reads += rig.clock.at.value.nanoseconds }
        val asked = ArrayList<Duration>()
        val sent = ArrayList<Duration>()
        rig.io.onSend = { (if (rig.io.sendBufferFull) asked else sent) += rig.clock.at.value.nanoseconds }
        val roomAgain = ROOM_AT + 100.milliseconds
        rig.wakesUntil(4.seconds, roomAgain) { at ->
            if (at == ROOM_AT) {
                api.connSendOnce = 1_200
                rig.io.sendBufferFull = true
            }
            if (at >= roomAgain) rig.io.sendBufferFull = false
        }
        assertEquals(1, rig.conns.size)
        assertEquals(ROOM_AT, asked.first(), "the send started in the middle of the pause")
        assertTrue(sent.single() - roomAgain <= 10.milliseconds, "room at $roomAgain, sent at ${sent.single()}")
        assertEquals(PAUSED_READS, reads)
    }

    @Test
    fun withNothingToSendARestingSocketCostsNoPassButItsReads() {
        val rig = ServerRig()
        rig.io.failsWith = failure
        val wakes = ArrayList<Duration>()
        rig.wakesUntil(4.seconds) { wakes += it }
        assertEquals(PAUSED_READS, wakes)
    }

    /**
     * Passes as a loop with no other work makes them: one now, then one at each time the loop said it is due next, or at [roomAt] when it asked the
     * poller to tell it of room; [woke] runs before each.
     */
    private fun ServerRig.wakesUntil(
        end: Duration,
        roomAt: Duration = Duration.INFINITE,
        woke: (Duration) -> Unit,
    ) {
        var at = Duration.ZERO
        while (at <= end) {
            woke(at)
            val due = pass(at.inWholeNanoseconds).fold({ Duration.INFINITE }, { it.nanoseconds })
            val told = if (at < roomAt && poller.awaitingRoom.isNotEmpty()) roomAt else Duration.INFINITE
            at = minOf(due, told)
            assertTrue(at.isFinite(), "the loop sleeps for good")
        }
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
        const val VN_LENGTH = 40

        val STEP = 1.milliseconds

        /** When a socket that fails every read is read. */
        val PAUSED_READS = listOf(0, 10, 30, 70, 150, 310, 630, 1270, 2270, 3270).map { it.milliseconds }

        /** In the middle of the pause that starts at 630 ms and lasts 640. */
        val ROOM_AT = 700.milliseconds
    }
}
