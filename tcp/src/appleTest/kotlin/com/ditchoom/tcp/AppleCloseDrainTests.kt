@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.bytesOf
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What a graceful close of a Network.framework connection does once the FIN is sent: it reads and drops what the peer still
 * sends, holds the connection until the peer's end, an abort or the goodbye's limit on the connection's own clock, and only then
 * cancels it. A connection cancelled with bytes the peer sent unread resets, and a reset lets the peer's stack throw away what it
 * has not read. The peers are raw POSIX sockets, so what is asserted is on the wire; "held" is [NwConnectionRelease.unreleased].
 */
class AppleCloseDrainTests {
    /** Moves only when a test moves it; a sleeper wakes when [advance] reaches its time, never by looking again after a real delay. */
    private class SteppedClock : Clock {
        private val time = MutableStateFlow(0L)

        override fun now(): Nanos = Nanos(time.value)

        override suspend fun sleepUntil(time: Nanos) {
            this.time.first { it >= time.raw }
        }

        fun advance(by: Duration) {
            time.update { it + by.inWholeNanoseconds }
        }
    }

    /**
     * A clock whose readings take their time, counted when each ends. A goodbye that reads it before its FIN goes has every reading
     * counted by the time the peer sees the FIN; one that reads it from a coroutine it launches has not.
     */
    private class SlowReadClock : Clock {
        private val finished = AtomicInt(0)

        fun readings(): Int = finished.value

        override fun now(): Nanos {
            val until = TimeSource.Monotonic.markNow() + READ_TAKES
            while (until.hasNotPassedNow()) Unit
            finished.incrementAndGet()
            return Nanos(0)
        }

        override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
    }

    private fun steppedConfig(clock: SteppedClock) = TransportConfig.Default.leaked().withClocks(Clocks(clock, Clocks.System.wall))

    private suspend fun awaitHeld(expected: Int) {
        withTimeout(HANG_GUARD) { while (NwConnectionRelease.unreleased.value > expected) delay(5.milliseconds) }
    }

    private suspend fun CoroutineScope.connected(
        listener: RawListener,
        config: TransportConfig = TransportConfig.Default.leaked(),
    ): Pair<TcpConnection, RawConnection> {
        val accepting = async { listener.accept() }
        val client =
            TcpConnection
                .connect(Dial("127.0.0.1", listener.port), ClientTls.Plaintext, config = config)
                .orReturn { error("no connection: $it") }
        return client to withTimeout(HANG_GUARD) { accepting.await() }
    }

    @Test
    fun aClientClosedWithUnreadBytesHoldsItsConnectionUntilThePeersEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val listener = RawListener.open()
            try {
                val (client, peer) = connected(listener)
                try {
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    client.closeInBackground()
                    assertEquals(RawSeen(14, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    // The peer holds its end open: the drain is running, the connection still ours and not reset.
                    assertEquals(before + 1, NwConnectionRelease.unreleased.value, "the connection was cancelled before the peer's end")
                    assertFalse(peer.resetSeen(), "the connection was reset before any abort")
                    // The peer's end (its close) is what the drain waits for.
                    peer.close()
                    awaitHeld(before)
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun anAbortDuringTheDrainResetsAtOnce() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val listener = RawListener.open()
            try {
                val (client, peer) = connected(listener)
                try {
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    client.closeInBackground()
                    assertEquals(RawSeen(14, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    assertEquals(before + 1, NwConnectionRelease.unreleased.value, "the connection was cancelled before the peer's end")
                    assertFalse(peer.resetSeen(), "the connection was reset before any abort")
                    client.abort()
                    // At once: no peer end and no clock step is needed for the connection to go. Our FIN went already, so the abort may
                    // show the peer nothing yet (a send of its own then meets the reset) or its reset may be here already (a send then
                    // fails): either way the connection is gone.
                    awaitHeld(before)
                    assertTrue(peer.isGone(HANG_GUARD), "an abort during the drain left the connection up")
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun anAbortAfterTheCloseAndOneAfterTheDrainEndedAreBothSafe() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val listener = RawListener.open()
            try {
                val (client, peer) = connected(listener)
                try {
                    client.closeInBackground()
                    peer.close()
                    awaitHeld(before)
                    // The drain ended on the peer's end: nothing is left to reset, and the second abort is nothing too.
                    client.abort()
                    client.abort()
                    assertEquals(before, NwConnectionRelease.unreleased.value)
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun aPeerThatNeverEndsLosesItsConnectionAtTheLimitOnTheConfigsClock() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val clock = SteppedClock()
            val listener = RawListener.open()
            try {
                val (client, peer) = connected(listener, steppedConfig(clock))
                try {
                    client.closeInBackground()
                    assertEquals(RawSeen(0, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    // A second later by the wall is nothing: the limit is on the config's clock, which has not moved.
                    delay(1.seconds)
                    assertEquals(before + 1, NwConnectionRelease.unreleased.value, "the connection was cancelled before the limit")
                    // What the peer still sends is read and dropped.
                    peer.send(100)
                    peer.awaitArrived()
                    clock.advance(GOODBYE_LIMIT)
                    awaitHeld(before)
                    // Cancelled for good: the reset is here already, or a byte sent to it meets one.
                    assertTrue(peer.isGone(HANG_GUARD), "the connection stayed up past the limit")
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun manyClosesAtOnceReturnAtOnceAndEveryConnectionGoesAtTheLimit() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val socketsBefore = openSocketCount()
            val clock = SteppedClock()
            val listener = RawListener.open(backlog = CONNECTIONS)
            try {
                // The backlog holds the connections, so every client is connected before any peer accepts.
                val clients =
                    List(CONNECTIONS) {
                        TcpConnection
                            .connect(Dial("127.0.0.1", listener.port), ClientTls.Plaintext, config = steppedConfig(clock))
                            .orReturn { error("no connection: $it") }
                    }
                val peers = List(CONNECTIONS) { listener.accept() }
                try {
                    clients.forEach { it.closeInBackground() }
                    // Each peer sees the FIN and then holds its end open: every connection is draining.
                    peers.map { async { it.readUntilEnd() } }.awaitAll().forEach { assertEquals(RawSeen(0, RawEnd.Fin), it) }
                    assertEquals(before + CONNECTIONS, NwConnectionRelease.unreleased.value, "a connection was cancelled before the limit")
                    clock.advance(GOODBYE_LIMIT)
                    awaitHeld(before)
                    // Nothing of a closed connection is held: its sockets went with the cancel, leaving the listener and the peers' ends.
                    withTimeout(HANG_GUARD) { while (openSocketCount() > socketsBefore + peers.size + 1) delay(5.milliseconds) }
                } finally {
                    peers.forEach { it.close() }
                }
                assertTrue(openSocketCount() <= socketsBefore + peers.size + 1)
            } finally {
                listener.close()
            }
        }

    @Test
    fun theGoodbyeLimitIsReadBeforeTheFinGoes() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val clock = SlowReadClock()
            val listener = RawListener.open(backlog = SLOW_CONNECTIONS)
            try {
                val config = TransportConfig.Default.leaked().withClocks(Clocks(clock, Clocks.System.wall))
                val clients =
                    List(SLOW_CONNECTIONS) {
                        TcpConnection
                            .connect(Dial("127.0.0.1", listener.port), ClientTls.Plaintext, config = config)
                            .orReturn { error("no connection: $it") }
                    }
                val peers = List(SLOW_CONNECTIONS) { listener.accept() }
                // The connect's own budget is read on the clock too: only what the closes read counts.
                val readBeforeClose = clock.readings()
                try {
                    clients.forEach { it.closeInBackground() }
                    peers.map { async { it.readUntilEnd() } }.awaitAll().forEach { assertEquals(RawSeen(0, RawEnd.Fin), it) }
                    // Every FIN is here, so every limit is fixed: the clock a limit is counted on may move from now on without moving it.
                    assertEquals(
                        SLOW_CONNECTIONS,
                        clock.readings() - readBeforeClose,
                        "a goodbye's limit was still to be read after its FIN went",
                    )
                    clients.forEach { it.abort() }
                    awaitHeld(before)
                } finally {
                    peers.forEach { it.close() }
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun writesStillOwedAtTheCloseAllArriveBeforeTheFin() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val listener = RawListener.open()
            try {
                val (client, peer) = connected(listener)
                try {
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    // Four writes within the early bound: each returns once Network.framework has taken its bytes, which may still be in flight.
                    repeat(4) { client.write(bytesOf("x".repeat(60 * 1024))).fold({ }, { error("not sent: $it") }) }
                    client.closeInBackground()
                    assertEquals(RawSeen(4 * 60 * 1024, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    peer.close()
                    awaitHeld(before)
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun anAcceptedSocketClosedWithUnreadBytesHoldsItsConnectionUntilThePeersEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val server = PlatformTcpListener.allocate()
            val accepted = CompletableDeferred<TcpConnection>()
            val connections = server.bindLoopback()
            val accepting = launch { connections.collect { accepted.complete(it.asTestConnection()) } }
            try {
                val peer = connectRawPeer(server.port().number)
                try {
                    val serverSide = withTimeout(HANG_GUARD) { accepted.await() }
                    peer.send(UNREAD)
                    peer.awaitArrived()
                    serverSide.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    serverSide.closeInBackground()
                    assertEquals(RawSeen(14, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    assertEquals(before + 1, NwConnectionRelease.unreleased.value, "the connection was cancelled before the peer's end")
                    assertFalse(peer.resetSeen(), "the connection was reset before any abort")
                    peer.close()
                    awaitHeld(before)
                } finally {
                    peer.close()
                }
            } finally {
                server.close()
                accepting.cancel()
            }
        }

    @Test
    fun anAcceptedSocketAbortedDuringTheDrainResetsAtOnce() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val server = PlatformTcpListener.allocate()
            val accepted = CompletableDeferred<TcpConnection>()
            val connections = server.bindLoopback()
            val accepting = launch { connections.collect { accepted.complete(it.asTestConnection()) } }
            try {
                val peer = connectRawPeer(server.port().number)
                try {
                    val serverSide = withTimeout(HANG_GUARD) { accepted.await() }
                    serverSide.closeInBackground()
                    assertEquals(RawSeen(0, RawEnd.Fin), withTimeout(HANG_GUARD) { peer.readUntilEnd() })
                    assertFalse(peer.resetSeen(), "the connection was reset before any abort")
                    serverSide.abort()
                    awaitHeld(before)
                    assertTrue(peer.isGone(HANG_GUARD), "an abort during the drain left the connection up")
                } finally {
                    peer.close()
                }
            } finally {
                server.close()
                accepting.cancel()
            }
        }

    @Test
    fun aCloseWhileTheTlsHandshakeIsRunningCancelsItsConnection() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val listener = RawListener.open()
            try {
                val accepting = async { listener.accept() }
                val socket =
                    TcpConnection.allocate(
                        TcpConfig.client(
                            TransportConfig.Default
                                .leaked()
                                .withConnectTimeout(60.seconds),
                            tls = TlsConfig.Default,
                        ),
                    )
                val opening = async { runCatching { socket.open(Dial("127.0.0.1", listener.port)) } }
                // The server accepted the TCP connection and never answers the ClientHello: the handshake is running.
                val peer = withTimeout(HANG_GUARD) { accepting.await() }
                try {
                    awaitHeld(before + 1)
                    socket.close()
                    assertIs<TransportFailure.Closed>(
                        assertIs<TransportException>(withTimeout(HANG_GUARD) { opening.await() }.exceptionOrNull()).failure,
                    )
                    awaitHeld(before)
                    assertFalse(socket.isOpen)
                } finally {
                    peer.close()
                }
            } finally {
                listener.close()
            }
        }

    @Test
    fun aCloseWhileTheConnectIsRunningCancelsItsConnection() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val before = NwConnectionRelease.unreleased.value
            val listener = RawListener.open()
            try {
                // Closed at once: the close can come before, during or after the connect, and each leaves nothing held.
                val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(60.seconds))
                val opening = async { runCatching { socket.open(Dial("127.0.0.1", listener.port)) } }
                socket.close()
                val outcome = withTimeout(HANG_GUARD) { opening.await() }
                assertTrue(
                    outcome.isSuccess ||
                        ((outcome.exceptionOrNull() as? TransportException)?.failure is TransportFailure.Closed),
                    "open ended with ${outcome.exceptionOrNull()}",
                )
                socket.close()
                awaitHeld(before)
            } finally {
                listener.close()
            }
        }

    /**
     * Bytes Network.framework already holds, that the app never read, do not turn the TLS close into a reset. The server sends one
     * message of [RECORD] bytes in one TLS record; the client reads at most [SMALL_READ] of it, once. A TLS record is decrypted whole,
     * so when that read returns, all of the record has left the kernel and the rest waits inside Network.framework, unread by the
     * app. The server sends nothing else, so nothing is in the kernel at the cancel. Bytes still in the kernel when the connection is
     * cancelled are another case: nothing ends our direction under TLS short of the cancel, so they can end as a reset (see
     * [NwConnectionRelease]) and no test of it can be made independent of timing.
     */
    @Test
    fun bytesHeldByNetworkFrameworkButUnreadDoNotTurnTheTlsCloseIntoAReset() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val ended = CompletableDeferred<Failure?>()
            withTlsServer(AppleCloseDrainTests::class, handler = {
                writeAll(bytesOf("u".repeat(RECORD)))
                // Reads until the client's end: a close_notify and FIN end it as the peer finishing, a reset as the peer resetting.
                while (true) {
                    val failure =
                        read(Deadline.Within(20.seconds)) { copy() }.fold({
                            it.freeNativeMemory()
                            null
                        }, { it })
                    if (failure != null) {
                        ended.complete(failure)
                        break
                    }
                }
            }) { port ->
                val config =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withIo(IoTuning.Default.withReadBufferSize(SMALL_READ.bytes)),
                        tls = TlsConfig.Insecure,
                    )
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", port), config)
                        .orReturn { error("no connection: $it") }
                var got = 0
                client
                    .read(Deadline.Within(HANG_GUARD)) {
                        got = remaining
                        got
                    }.fold({ }, { error("no read: $it") })
                // Part of the record reached the app and the rest is held unread: the case this test is about.
                assertTrue(got in 1 until RECORD, "the read took $got of $RECORD bytes")
                client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                client.closeInBackground()
                assertEquals(End.PeerFinished, withTimeout(HANG_GUARD) { ended.await() }, "the TLS close did not end as the peer finishing")
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds
        const val UNREAD = 2_000
        const val RECORD = 12 * 1024
        const val SMALL_READ = 4 * 1024
        const val CONNECTIONS = 64
        const val SLOW_CONNECTIONS = 16
        val READ_TAKES = 25.milliseconds
    }
}
