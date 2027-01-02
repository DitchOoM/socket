@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.harness.NonDrainingPeer
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `close()` on Network.framework returns at once; the sends it had in flight drain in the background, and the connection is
 * cancelled when they are answered, when a bounded write policy's deadline passes, or when the connection fails. Each test
 * asks the connection's own release ([NwConnectionRelease.hold]), or counts those not yet cancelled, to see the drain from outside.
 */
@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
class AppleBackgroundCloseTests {
    private fun config(
        policy: Deadline,
        clock: HandClock? = null,
    ) = TcpConfig.client(
        (clock?.config() ?: TransportConfig.Default)
            .leaked()
            .withWritePolicy(policy)
            .withConnectTimeout(5.seconds),
        options = TcpOptions.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes),
    )

    private fun chunk(size: Int): ReadBuffer {
        val b = BufferFactory.Default.allocate(size.bytes)
        b.position(size)
        b.resetForRead()
        return b
    }

    /**
     * One send of far more than every buffer between the two ends holds, to a peer that reads nothing, so sends are in flight in
     * Network.framework and the sink owes them. Undispatched: it runs here until it suspends, so when this returns the send is
     * posted and parked on back-pressure (the peer reads nothing, so it cannot finish): no wait on a clock decides that it parked.
     * The parked write is left for the close to fail.
     */
    private fun kotlinx.coroutines.CoroutineScope.fillUntilParked(client: TcpConnection) {
        val job = startUnsendable(client)
        assertTrue(job.isActive, "the writer ended before it parked")
    }

    /**
     * One send of far more than every buffer between the two ends holds, to a peer that reads nothing. Undispatched: it runs
     * here until it suspends, so when this returns the send is posted to Network.framework and parked on back-pressure.
     */
    private fun kotlinx.coroutines.CoroutineScope.startUnsendable(client: TcpConnection): kotlinx.coroutines.Job =
        launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            // Ends by the close failing the parked write: not this test's failure.
            try {
                client.writeOrThrow(chunk(64 * 1024 * 1024), Duration.INFINITE)
            } catch (_: Throwable) {
            }
        }

    private suspend fun awaitUnreleased(
        atMost: Int,
        within: Duration,
    ): Boolean =
        withTimeoutOrNull(within) {
            while (NwConnectionRelease.unreleased.value > atMost) delay(20.milliseconds)
            true
        } == true

    /** The client's own: the count of all holds the peer's connections and those of the tests before too, which go in the background. */
    private fun releaseOf(client: TcpConnection): NwConnectionRelease {
        lateinit var own: NwConnectionRelease
        (client.engine as NWSocketWrapper).withRelease { own = it }
        return own
    }

    private suspend fun awaitLeft(
        own: NwConnectionRelease,
        within: Duration,
    ): Boolean =
        withTimeoutOrNull(within) {
            while (own.hold == NwConnectionRelease.Hold.Ours) delay(20.milliseconds)
            true
        } == true

    private suspend fun connect(
        peer: NonDrainingPeer,
        policy: Deadline,
        clock: HandClock? = null,
    ): TcpConnection {
        val client = TcpConnection.allocate(config(policy, clock))
        client.open(Dial("127.0.0.1", peer.port))
        peer.awaitAccepted()
        return client.asTestConnection()
    }

    @Test
    fun closeReturnsAtOnceWithSendsInFlightAndTheDrainHoldsTheConnection() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val base = NwConnectionRelease.unreleased.value
            val peer = NonDrainingPeer.start()
            val client = connect(peer, Deadline.UntilClosed)
            fillUntilParked(client)
            val own = releaseOf(client)
            // The peer reads nothing, so a close that waited for the drain would never return: the test's own timeout fails it.
            client.closeInBackground()
            assertTrue(!awaitLeft(own, 1.seconds), "the drain cancelled the connection while the peer had read nothing")
            assertFailsWithFailure<TransportFailure.Closed> { client.writeOrThrow(chunk(16), Duration.INFINITE) }
            peer.close()
            assertTrue(awaitUnreleased(base, 10.seconds), "the connection was not released after the peer went")
        }

    @Test
    fun boundedDrainCancelsAtTheWritePolicyDeadline() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val clock = HandClock()
            val peer = NonDrainingPeer.start()
            val client = connect(peer, Deadline.Within(1.seconds), clock)
            val own = releaseOf(client)
            fillUntilParked(client)
            client.closeInBackground()
            // The drain's deadline is the policy's one second on the connection's clock: it waits for exactly that instant.
            while (withTimeout(10.seconds) { clock.sleeps.receive() } != Nanos(1_000_000_000L)) Unit
            // The clock has not moved: the drain cannot have ended, whatever the machine's speed.
            assertEquals(NwConnectionRelease.Hold.Ours, own.hold, "cancelled before the deadline")
            clock.advance(1.seconds)
            assertTrue(awaitLeft(own, 10.seconds), "the bounded drain outlived its deadline with the peer still silent")
            peer.close()
        }

    @Test
    fun unboundedDrainEndsWhenTheConnectionFails() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val base = NwConnectionRelease.unreleased.value
            val peer = NonDrainingPeer.start()
            val client = connect(peer, Deadline.UntilClosed)
            fillUntilParked(client)
            val own = releaseOf(client)
            client.closeInBackground()
            assertTrue(!awaitLeft(own, 2.seconds), "an unbounded drain ended with the peer silent")
            peer.close()
            assertTrue(awaitUnreleased(base, 10.seconds), "the connection failing did not end the drain")
        }

    @Test
    fun anAbortEndsADrainThatIsRunning() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val peer = NonDrainingPeer.start()
            val client = connect(peer, Deadline.UntilClosed)
            fillUntilParked(client)
            val own = releaseOf(client)
            client.closeInBackground()
            assertTrue(!awaitLeft(own, 1.seconds), "the drain ended with the peer silent")
            client.abort()
            assertTrue(awaitLeft(own, 3.seconds), "the abort did not end the drain")
            peer.close()
        }

    @Test
    fun everyByteWrittenBeforeCloseReachesADrainingPeer() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val base = NwConnectionRelease.unreleased.value
            val peer = NonDrainingPeer.start()
            val client = connect(peer, Deadline.UntilClosed)
            val server = peer.awaitAccepted()
            val own = releaseOf(client)
            val total = 4 * 1024 * 1024
            var got = 0L
            val reader =
                launch(Dispatchers.Default) {
                    try {
                        while (got < total) got += server.readBuffer(5.seconds).remaining()
                    } catch (thrown: TransportException) {
                        if (thrown.failure !is TransportFailure.Timeout) throw thrown
                    }
                }
            var written = 0
            while (written < total) {
                client.writeOrThrow(chunk(64 * 1024), Duration.INFINITE)
                written += 64 * 1024
            }
            client.closeInBackground()
            reader.join()
            assertEquals(total.toLong(), got)
            assertTrue(awaitLeft(own, 10.seconds), "the drain did not end once the peer had read everything")
            peer.close()
        }

    @Test
    fun manyClosesAgainstNonDrainingPeersLeaveNothingHeldOnceTheyGo() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val base = NwConnectionRelease.unreleased.value
            val peers = List(8) { NonDrainingPeer.start() }
            for (peer in peers) {
                val client = connect(peer, Deadline.UntilClosed)
                fillUntilParked(client)
                client.closeInBackground()
            }
            assertTrue(NwConnectionRelease.unreleased.value > base, "no drain was running")
            for (peer in peers) peer.close()
            assertTrue(awaitUnreleased(base, 15.seconds), "connections still held: ${NwConnectionRelease.unreleased.value - base}")
        }

    /**
     * Network.framework fails a connection whose peer went (`failed`, ECONNRESET) and, on the iOS simulator, did not answer the
     * 64 MiB send in flight on it; the drain waiting for that answer held the connection for good. The failure itself ends it.
     */
    @Test
    fun largeSendsInFlightAreReleasedWhenTheirPeersGo() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val base = NwConnectionRelease.unreleased.value
            val peers = List(8) { NonDrainingPeer.start() }
            for (peer in peers) {
                val client = connect(peer, Deadline.UntilClosed)
                startUnsendable(client)
                client.closeInBackground()
            }
            assertTrue(NwConnectionRelease.unreleased.value > base, "no drain was running")
            for (peer in peers) peer.close()
            assertTrue(awaitUnreleased(base, 15.seconds), "connections still held: ${NwConnectionRelease.unreleased.value - base}")
        }

    /** Whichever of the connection failing and the close draining comes first, the connection is cancelled once both have. */
    @Test
    fun aFailedConnectionIsCancelledWhateverOrderTheFailureAndTheDrainComeIn() {
        val base = NwConnectionRelease.unreleased.value
        val drainFirst = NwConnectionRelease(null)
        drainFirst.closeWhileOwing()
        assertEquals(base + 1, NwConnectionRelease.unreleased.value, "cancelled before the connection failed")
        drainFirst.failed(LINK_FAILURE)
        assertEquals(base, NwConnectionRelease.unreleased.value, "a failure during the drain did not cancel")

        val failureFirst = NwConnectionRelease(null)
        failureFirst.failed(LINK_FAILURE)
        assertEquals(base + 1, NwConnectionRelease.unreleased.value, "cancelled with nothing draining")
        failureFirst.closeWhileOwing()
        assertEquals(base, NwConnectionRelease.unreleased.value, "a drain begun on a failed connection did not cancel")
    }

    /** A write that waits for its send ends when the connection fails, whichever of the first write and the failure comes first. */
    @Test
    fun aFailedConnectionEndsTheWriteThatWaitsForItsSend() =
        runTest {
            for (failsFirst in listOf(false, true)) {
                val release = NwConnectionRelease(null)
                val neverAnswers =
                    object : CopyingSend {
                        override fun send(
                            first: PendingWrite,
                            count: Int,
                            total: Long,
                        ) = true
                    }
                val sink = EarlySendSink(neverAnswers, maxEarlySends = 0)
                val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
                if (failsFirst) release.failed(LINK_FAILURE)
                release.failsWithIt(sink::linkFailed)
                val buffer =
                    BufferFactory.Default.allocate(1.bytes).also { b ->
                        b.writeByte(1)
                        b.resetForRead()
                    }
                val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(buffer) } }
                if (!failsFirst) {
                    assertFalse(write.isCompleted, "nothing answered the send yet")
                    release.failed(LINK_FAILURE)
                }
                testScheduler.runCurrent()
                assertTrue(write.isCompleted, "the write still waits (failure first: $failsFirst)")
                assertSame(LINK_FAILURE, write.await().exceptionOrNull())
                release.cancel()
            }
        }

    /** The deadline, the answered sends, the failure and an abort may all come, in any order: the connection is released once. */
    @Test
    fun aConnectionIsReleasedOnceWhateverEndsItFirst() {
        val base = NwConnectionRelease.unreleased.value
        val orders: List<List<(NwConnectionRelease) -> Unit>> =
            listOf(
                listOf({ it.closeWhileOwing() }, { it.cancel() }, { it.failed(LINK_FAILURE) }, { it.abort() }, { it.cancel() }),
                listOf({ it.failed(LINK_FAILURE) }, { it.cancel() }, { it.closeWhileOwing() }, { it.cancelGracefully() }, { it.abort() }),
                listOf({ it.abort() }, { it.failed(LINK_FAILURE) }, { it.closeWhileOwing() }, { it.cancel() }, { it.cancelGracefully() }),
                listOf({ it.cancelGracefully() }, { it.closeWhileOwing() }, { it.failed(LINK_FAILURE) }, { it.cancel() }, { it.abort() }),
            )
        for (order in orders) {
            val release = NwConnectionRelease(null)
            assertEquals(base + 1, NwConnectionRelease.unreleased.value, "a new release is held")
            for (step in order) step(release)
            assertEquals(base, NwConnectionRelease.unreleased.value, "released other than once")
        }
    }
}

/** A graceful close whose owed sends are never answered: it ends by the connection failing, an abort or a cancel only. */
@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
internal fun NwConnectionRelease.closeWhileOwing() {
    closeGracefully(
        kotlinx.coroutines.CompletableDeferred(),
        Goodbye(
            sendFinal = true,
            limit = 1.seconds,
            clock = com.ditchoom.io.Clocks.System.monotonic,
            owedBound = owedBoundOf(Deadline.UntilClosed),
        ),
    )
}

/** What a connection that fails in these tests fails with. */
internal val LINK_FAILURE = IllegalStateException("the connection failed")
