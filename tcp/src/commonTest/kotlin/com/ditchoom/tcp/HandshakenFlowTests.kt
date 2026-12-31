@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.MonotonicClock
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A connection in its TLS handshake is closed by whoever fails to hand it on: the handshake that fails, the accept that finds
 * the server full, the flow whose collector went away with the socket still buffered. Common code on a stepped scheduler, so
 * every target holds it; the descriptors of the Linux lane and the channels of the JVM one are what it protects.
 */
class HandshakenFlowTests {
    /** An accepted connection that records being closed by whoever owns it last. */
    private class Raw(
        val id: Int,
        from: ClientKey = ClientKey.v4(1),
    ) : AcceptedClient(from) {
        var closed = false
    }

    /** The handshake of a client that says nothing: it closes what it was given when it is cancelled. */
    private suspend fun silent(raw: Raw): Nothing {
        raw.waits()
        try {
            awaitCancellation()
        } finally {
            raw.closed = true
        }
    }

    @Test
    fun aCollectorCancelledBetweenTheAcceptAndTheHandshakesFirstDispatchStillClosesTheConnection() =
        runTest {
            val raw = Raw(1)
            val handshakeRan = CompletableDeferred<Unit>()
            lateinit var collecting: kotlinx.coroutines.Job
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 5.seconds,
                    clock = MonotonicClock,
                    // The accept delivers the connection, then the collection is cancelled before any other coroutine had a turn.
                    acceptEach = { deliver ->
                        deliver(raw)
                        collecting.cancel()
                        awaitCancellation()
                    },
                    closeRaw = { it.closed = true },
                    handshake = { accepted ->
                        // The handshake owns what it was given from the call: cancelled, it closes it and says so.
                        handshakeRan.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            accepted.closed = true
                        }
                    },
                    refused = { _, _ -> },
                    turnedAway = { },
                )
            collecting = launch { flow.collect { } }
            advanceUntilIdle()
            assertTrue(collecting.isCancelled, "the collection was cancelled")
            assertTrue(handshakeRan.isCompleted, "the handshake started although its coroutine was cancelled first")
            assertTrue(raw.closed, "the accepted connection was closed")
        }

    @Test
    fun aSocketBufferedWhenTheCollectorIsCancelledIsClosed() =
        runTest {
            val finished = ArrayList<FakeTcpConnection>()
            val delivered = CompletableDeferred<Unit>()
            lateinit var collecting: kotlinx.coroutines.Job
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 5.seconds,
                    clock = MonotonicClock,
                    acceptEach = { deliver ->
                        // Three connections finish their handshakes in one step, then the collector is cancelled on the first.
                        repeat(3) { deliver(Raw(it)) }
                        awaitCancellation()
                    },
                    closeRaw = { },
                    handshake = { FakeTcpConnection().also { finished += it } },
                    refused = { _, _ -> },
                    turnedAway = { },
                )
            collecting =
                launch {
                    flow.collect {
                        delivered.complete(Unit)
                        collecting.cancel()
                        awaitCancellation()
                    }
                }
            advanceUntilIdle()
            assertTrue(delivered.isCompleted)
            assertEquals(3, finished.size)
            // The first was in the collector's hand when the collection ended (closed by the hand-off); the other two never were.
            assertEquals(3, finished.count { !it.isOpen }, "every socket was closed, delivered or not")
        }

    /** The order a server stopped as a client finished its handshake takes: the socket is made, and nobody is left to be given it. */
    @Test
    fun aSocketWhoseHandshakeEndsAsTheCollectorIsCancelledIsClosed() =
        runTest {
            val finished = FakeTcpConnection()
            lateinit var collecting: kotlinx.coroutines.Job
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 5.seconds,
                    clock = MonotonicClock,
                    acceptEach = { deliver ->
                        deliver(Raw(1))
                        awaitCancellation()
                    },
                    closeRaw = { },
                    handshake = { finished.also { collecting.cancel() } },
                    refused = { _, _ -> },
                    turnedAway = { },
                )
            collecting = launch { flow.collect { } }
            advanceUntilIdle()
            assertTrue(collecting.isCancelled)
            assertTrue(!finished.isOpen, "the socket whose handshake had just ended was dropped open")
        }

    @Test
    fun aHandshakeThatFailsIsReportedAndTheNextConnectionIsStillDelivered() =
        runTest {
            val refusals = ArrayList<Pair<Int, TransportException>>()
            val good = FakeTcpConnection()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 5.seconds,
                    clock = MonotonicClock,
                    acceptEach = { deliver ->
                        deliver(Raw(1))
                        deliver(Raw(2))
                        awaitCancellation()
                    },
                    closeRaw = { },
                    handshake = { raw -> if (raw.id == 1) throw IllegalStateException("bad hello") else good },
                    refused = { raw, why -> refusals += raw.id to why },
                    turnedAway = { },
                )
            assertSame(good, flow.first())
            assertEquals(1, refusals.size)
            assertEquals(1, refusals.single().first)
            assertIs<TransportFailure.Tls>(refusals.single().second.failure)
        }

    @Test
    fun aHandshakeThatDoesNotFinishInTimeIsRefusedNotWaitedFor() =
        runTest {
            val refusals = ArrayList<Int>()
            var cleaned = false
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 2.seconds,
                    clock = MonotonicClock,
                    acceptEach = { deliver ->
                        deliver(Raw(7))
                        delay(3.seconds)
                        awaitCancellation()
                    },
                    closeRaw = { },
                    handshake = {
                        try {
                            awaitCancellation()
                        } finally {
                            cleaned = true
                        }
                    },
                    refused = { raw, _ -> refusals += raw.id },
                    turnedAway = { },
                )
            val collecting = launch { flow.collect { } }
            advanceUntilIdle()
            assertEquals(listOf(7), refusals)
            assertTrue(cleaned, "the late handshake closed what it held")
            collecting.cancel()
        }

    @Test
    fun aHandshakesTimeoutIsTheClocksNotTheDispatchers() =
        runTest {
            val refusals = ArrayList<Int>()
            val clock = HandClock()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 2.seconds,
                    clock = clock,
                    acceptEach = { deliver ->
                        deliver(Raw(7))
                        awaitCancellation()
                    },
                    closeRaw = { },
                    handshake = { awaitCancellation() },
                    refused = { raw, _ -> refusals += raw.id },
                    turnedAway = { },
                )
            val collecting = launch { flow.collect { } }
            clock.sleeps.receive()
            // An hour of the dispatcher's time passes and the budget, which is the clock's, has not.
            advanceTimeBy(1.hours)
            runCurrent()
            assertEquals(emptyList(), refusals)
            clock.advance(2.seconds)
            runCurrent()
            assertEquals(listOf(7), refusals)
            collecting.cancel()
        }

    @Test
    fun aConnectionPastTheLimitIsClosedUnread() =
        runTest {
            val over = Raw(2)
            val release = CompletableDeferred<Unit>()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 1,
                    timeout = 5.seconds,
                    clock = MonotonicClock,
                    acceptEach = { deliver ->
                        deliver(Raw(1))
                        deliver(over)
                        awaitCancellation()
                    },
                    closeRaw = { it.closed = true },
                    handshake = {
                        release.await()
                        FakeTcpConnection()
                    },
                    refused = { _, _ -> },
                    turnedAway = { },
                )
            val collecting = launch { flow.collect { } }
            advanceUntilIdle()
            assertTrue(over.closed, "the second was past the limit of one in flight")
            release.complete(Unit)
            collecting.cancel()
            advanceUntilIdle()
        }

    /**
     * Clients that have spoken keep their places for the budget: with every place held by one that never finishes, the next connection is
     * closed unread; once the clock passes the budget those are refused and their places are free, and the next one is served.
     */
    @Test
    fun aFullSetOfSlowHandshakesRefusesNewClientsOnlyUntilTheyRunOutOfTime() =
        runTest {
            val clock = HandClock()
            val turned = Raw(3)
            val served = FakeTcpConnection()
            val refusals = ArrayList<Int>()
            val turnedAway = ArrayList<Int>()
            val late = CompletableDeferred<Unit>()
            val delivered = ArrayList<TcpConnection>()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 2,
                    timeout = 5.seconds,
                    clock = clock,
                    acceptEach = { deliver ->
                        deliver(Raw(1))
                        deliver(Raw(2))
                        yield()
                        deliver(turned)
                        late.await()
                        deliver(Raw(4))
                        awaitCancellation()
                    },
                    closeRaw = { it.closed = true },
                    handshake = { raw ->
                        raw.waits()
                        raw.heard()
                        if (raw.id == 4) served else awaitCancellation()
                    },
                    refused = { raw, _ -> refusals += raw.id },
                    turnedAway = { turnedAway += it },
                )
            val collecting = launch { flow.collect { delivered += it } }
            runCurrent()
            assertTrue(turned.closed, "every place is held by a client that has spoken: the next one is closed unread")
            assertEquals(emptyList(), refusals)
            assertEquals(listOf(1), turnedAway)
            clock.advance(5.seconds)
            runCurrent()
            assertEquals(listOf(1, 2), refusals.sorted(), "both slow handshakes ran out of time")
            late.complete(Unit)
            runCurrent()
            assertEquals(listOf<TcpConnection>(served), delivered, "their places are free again: the next client is served")
            collecting.cancel()
        }

    /** The clock never moves, so no place is free by itself: the oldest that says nothing is cancelled, closed and counted, and is no refusal. */
    @Test
    fun theOldestSilentClientMakesRoomForTheNextOne() =
        runTest {
            val held = List(3) { Raw(it) }
            val served = FakeTcpConnection()
            val refusals = ArrayList<Int>()
            val turnedAway = ArrayList<Int>()
            val delivered = ArrayList<TcpConnection>()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 3,
                    timeout = 5.seconds,
                    clock = HandClock(),
                    acceptEach = { deliver ->
                        held.forEach { deliver(it) }
                        yield()
                        deliver(Raw(3))
                        awaitCancellation()
                    },
                    closeRaw = { it.closed = true },
                    handshake = { raw -> if (raw.id == 3) served else silent(raw) },
                    refused = { raw, _ -> refusals += raw.id },
                    turnedAway = { turnedAway += it },
                )
            val collecting = launch { flow.collect { delivered += it } }
            runCurrent()
            assertEquals(listOf<TcpConnection>(served), delivered)
            assertEquals(listOf(true, false, false), held.map { it.closed })
            assertEquals(listOf(1), turnedAway)
            assertEquals(emptyList(), refusals)
            collecting.cancel()
            runCurrent()
            assertTrue(held.all { it.closed })
        }

    /** The connection is turned away in the step its handshake ends: nobody is handed it, and it is closed. */
    @Test
    fun aHandshakeThatEndsAsItsPlaceIsTakenIsClosedAndNotHandedOn() =
        runTest {
            val late = FakeTcpConnection()
            val gate = CompletableDeferred<Unit>()
            val delivered = ArrayList<TcpConnection>()
            val served = FakeTcpConnection()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 1,
                    timeout = 5.seconds,
                    clock = HandClock(),
                    acceptEach = { deliver ->
                        deliver(Raw(1))
                        yield()
                        gate.complete(Unit)
                        deliver(Raw(2))
                        awaitCancellation()
                    },
                    closeRaw = { it.closed = true },
                    handshake = { raw ->
                        if (raw.id == 1) {
                            raw.waits()
                            withContext(NonCancellable) { gate.await() }
                            late
                        } else {
                            served
                        }
                    },
                    refused = { _, _ -> },
                    turnedAway = { },
                )
            val collecting = launch { flow.collect { delivered += it } }
            runCurrent()
            assertEquals(listOf<TcpConnection>(served), delivered)
            assertTrue(!late.isOpen)
            collecting.cancel()
        }

    @Test
    fun aSocketHandedToACollectorStaysOpen() =
        runTest {
            val socket = FakeTcpConnection()
            val flow =
                handshakenFlow<Raw>(
                    maxPending = 8,
                    timeout = 5.seconds,
                    clock = MonotonicClock,
                    acceptEach = { deliver ->
                        deliver(Raw(1))
                        awaitCancellation()
                    },
                    closeRaw = { },
                    handshake = { socket },
                    refused = { _, _ -> },
                    turnedAway = { },
                )
            assertSame(socket, flow.first())
            // `first` ends the collection after taking the socket: it is the collector's, closed by nobody here.
            assertTrue(socket.isOpen, "a delivered socket is the collector's")
            withContext(NonCancellable) { socket.close() }
        }
}
