package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A phone in a pocket: the connection sits idle for ten seconds, the Wi-Fi goes away and the system names the cellular network, and the
 * app sends one request around that moment. The socket the connection had carries nothing from the change on; the new default network is
 * clean. The system's word is a hint, so the new path is asked first (RFC 9000 section 8.2) and the old one keeps its socket until it
 * answered: one round trip. What the old path still owes then goes out on the new one at once: another. Nothing waits for a timer.
 */
class IdleThenNetworkChangeVirtualTests {
    @Test
    fun aRequestSentAtTheMomentTheNetworkChangedWhileIdleIsAnsweredSoon() =
        idle { run -> assertAnswered("at the change", run.changeThenRequest(this, Duration.ZERO), TWO_ROUND_TRIPS) }

    @Test
    fun aRequestSentATenthOfASecondAfterTheNetworkChangedIsAnsweredInARoundTrip() =
        idle { run -> assertAnswered("100 ms after", run.changeThenRequest(this, 100.milliseconds), ROUND_TRIP) }

    @Test
    fun aRequestSentThreeSecondsAfterTheNetworkChangedWhileIdleIsAnsweredSoon() =
        idle { run -> assertAnswered("3 s after", run.changeThenRequest(this, 3.seconds), ROUND_TRIP) }

    /** On a phone the next network has another address: the same times. */
    @Test
    fun aRequestSentAtTheMomentOfAChangeOfAddressIsAnsweredSoon() =
        idle { run ->
            run.route = RouteSource.Resolved(CELLULAR_ADDRESS)
            run.pair.unpinnedHost = peerKeyOf(CELLULAR_ADDRESS, 0)
            assertAnswered("at a change of address", run.changeThenRequest(this, Duration.ZERO), TWO_ROUND_TRIPS)
        }

    /** The Wi-Fi was dead before the system said so: the request waits for the word, and then for no timer of the dead path. */
    @Test
    fun aRequestSentATenthOfASecondBeforeTheSystemNamesTheNextNetworkIsAnsweredSoon() =
        idle { run ->
            run.pair.deadClientPorts += run.pair.clientPort()
            val answer = run.request(this)
            run.pair.runFor(100.milliseconds)
            run.monitor.names(STANDBY_CELLULAR)
            assertAnswered("100 ms before", run.answered(answer), 100.milliseconds + TWO_ROUND_TRIPS)
        }

    /** The system was wrong: the network it names carries nothing and the old one still does. The request is answered as if nothing was said. */
    @Test
    fun aMoveThatFindsNoPathCostsTheRequestNothing() =
        idle { run ->
            run.pair.movePorts += DEAD_PORT
            run.pair.deadClientPorts += DEAD_PORT
            run.monitor.names(STANDBY_CELLULAR)
            assertAnswered("the next network dead, the old one not", run.answered(run.request(this)), ROUND_TRIP)
            run.pair.runFor(20.seconds)
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
            )
            assertAnswered("20 s later", run.answered(run.request(this)), ROUND_TRIP)
        }

    /** A datagram is not sent again (RFC 9221 section 5.2): one sent into the dead path is lost, one sent once the new path answered arrives. */
    @Test
    fun aDatagramSentOnceTheNewPathAnsweredArrivesAndOneSentBeforeIsLost() =
        idle(STANDBY_OPTIONS.withDatagrams(DatagramSupport.Enabled())) { run ->
            val pair = run.pair
            val server = run.served.await()
            val got = ArrayList<Int>()
            val reading =
                launch {
                    while (true) {
                        val received = server.datagramChannel().receiveDatagram() as? SingleDatagramReceive.Received ?: break
                        got += received.buffer.remaining()
                        received.buffer.freeIfNeeded()
                    }
                }
            pair.deadClientPorts += pair.clientPort()
            run.monitor.names(STANDBY_CELLULAR)
            pair.sendDatagram(LOST_DATAGRAM)
            pair.runFor(100.milliseconds)
            pair.sendDatagram(ARRIVING_DATAGRAM)
            pair.runFor(30.milliseconds)
            assertEquals(listOf(ARRIVING_DATAGRAM), got)
            pair.runFor(5.seconds)
            assertEquals(listOf(ARRIVING_DATAGRAM), got)
            reading.cancel()
        }

    /**
     * An upload in full flow: it goes on two round trips after the change, and what the client sends a second time is what the dead path
     * owed and no more, under the new path's own initial window (RFC 9000 section 9.4).
     */
    @Test
    fun anUploadGoesOnAtTheChangeAndSendsOnlyWhatTheDeadPathOwedAgain() =
        idle { run ->
            val pair = run.pair
            var echoed = 0
            val stream = pair.client.connection.openStream()
            launch {
                val payload = scenarioPayload(UPLOAD)
                try {
                    stream.writeFully(payload, 1.hours)
                } finally {
                    payload.freeIfNeeded()
                }
                (stream as OwnedHalfCloseable).finishWriting()
            }
            launch {
                while (true) {
                    val read = stream.read(1.hours).bufferOrNull() as? ReadBuffer ?: break
                    echoed += read.remaining()
                    read.freeIfNeeded()
                }
            }
            pair.runUntil { echoed > UPLOAD / 4 }
            val dead = pair.clientPort()
            pair.deadClientPorts += dead
            val at = pair.now()
            val before = echoed
            run.monitor.names(STANDBY_CELLULAR)
            pair.runUntil { pair.promotedAt >= at }
            val landed = pair.promotedAt
            pair.runFor(1.milliseconds)
            val first = pair.sentBy(End.Client, landed).sumOf { it.bytes.size }
            pair.runUntil(within = 30.seconds) { echoed == UPLOAD }
            val sent = pair.receivedAtServer.sumOf { it.size }
            // What reached the server and could no longer be acknowledged: an acknowledgement may wait 25 ms.
            val owed =
                pair.receivedAtServer
                    .filter { it.address.port == dead && it.at >= at - 25.milliseconds.inWholeNanoseconds }
                    .sumOf { it.size }
            println(
                "[idle-change] upload: landed after ${millis(landed - at)} ms, $first bytes at once, $owed arrived unacknowledged, " +
                    "$sent reached the server for $UPLOAD, $before echoed before",
            )
            assertTrue(millis(landed - at) <= ROUND_TRIP.inWholeMilliseconds, "landed after ${millis(landed - at)} ms")
            assertTrue(first <= INITIAL_WINDOW, "$first bytes at once on a path of which nothing is known")
            assertTrue(sent <= UPLOAD * 11 / 10 + owed, "$sent bytes reached the server for $UPLOAD, $owed of them unacknowledged")
        }

    private fun idle(
        options: QuicClientOptions = STANDBY_OPTIONS,
        body: suspend CoroutineScope.(StandbyRun) -> Unit,
    ) = standbyRun(options) { run ->
        run.stopEcho()
        run.pair.runFor(IDLE)
        assertEquals(0, run.pinned, "the idle connection asked for another network before anything changed")
        body(run)
    }

    private fun VirtualPair.sendDatagram(size: Int) {
        val payload = scenarioPayload(size)
        client.connection.datagramChannel().sendRaising(payload)
        payload.freeIfNeeded()
    }

    private class Answer(
        val sentAt: Long,
        val bytes: CompletableDeferred<Int>,
    )

    private fun StandbyRun.request(scope: CoroutineScope): Answer {
        val answer = Answer(pair.now(), CompletableDeferred())
        scope.launch { answer.bytes.complete(pair.requestOnce(REQUEST, readWithin = 30.seconds)) }
        return answer
    }

    /** The Wi-Fi socket carries nothing from now on and the system names cellular; the request goes out [wait] later. */
    private suspend fun StandbyRun.changeThenRequest(
        scope: CoroutineScope,
        wait: Duration,
    ): Duration {
        pair.deadClientPorts += pair.clientPort()
        monitor.names(STANDBY_CELLULAR)
        if (wait > Duration.ZERO) pair.runFor(wait)
        return answered(request(scope))
    }

    private suspend fun StandbyRun.answered(answer: Answer): Duration {
        pair.runUntil(within = 20.seconds) { answer.bytes.isCompleted }
        assertEquals(REQUEST, answer.bytes.await())
        return millis(pair.now() - answer.sentAt).milliseconds
    }

    private fun assertAnswered(
        what: String,
        after: Duration,
        bound: Duration,
    ) {
        println("[idle-change] first request $what: answered after $after")
        assertTrue(after <= bound, "the first request, $what, took $after, over $bound")
    }

    private companion object {
        val IDLE = 10.seconds
        val ROUND_TRIP = 60.milliseconds
        val TWO_ROUND_TRIPS = ROUND_TRIP * 2
        const val REQUEST = 200
        const val UPLOAD = 200_000
        const val DEAD_PORT = 61_000
        const val LOST_DATAGRAM = 300
        const val ARRIVING_DATAGRAM = 400
        const val CELLULAR_ADDRESS = "127.0.0.9"

        /** Ten datagrams of 1200 bytes and what belongs to them (RFC 9002 section 7.2), and the challenge's own. */
        const val INITIAL_WINDOW = 12_000 + 2 * 1_200
    }
}
