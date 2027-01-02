@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.read
import com.ditchoom.io.writeAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.testkit.view
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.RedialHints
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.sansio.Frames
import com.ditchoom.transport.sansio.Send
import com.ditchoom.transport.sansio.body
import com.ditchoom.transport.sansio.pattern
import com.ditchoom.transport.sansio.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Sessions run over real loopback sockets through the pump: [TcpConnection.transport] (and the same pump with small
 * bounds, through [BoundedTransport]), against a server written with this library's plain sockets. Every platform.
 */
@OptIn(ExperimentalAtomicApi::class)
class SocketTransportOnOsTests {
    @Test
    fun withNoNetworkMonitorARefusedDialIsRetriedOnThePlainBackoff() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val frames = Frames()
            var ends = 0
            val plan =
                ReconnectDecide { _, _, now ->
                    if (++ends < 3) ReconnectDecision.retryAt(Nanos(now.raw + 150_000_000L)) else ReconnectDecision.GiveUp
                }
            val session = Session(frames, Limits.Default, Reconnect.with(plan))
            // The pump waits on the config's clock, which this test holds: what it waited for is read off the clock, not off a real
            // wait, so the plan's two waits are "slept in full" when the pump asked to sleep until each instant the plan named.
            val clock = HandClock()
            val closed =
                async(Dispatchers.Default) {
                    session.runOn(
                        TcpConnection.transport(Dial("127.0.0.1", REFUSED_PORT), ClientTls.Plaintext, config = clock.config().leaked()),
                    )
                }
            assertEquals(Nanos(150_000_000L), clock.nextWait(), "the first wait is the plan's 150 ms")
            clock.advance(150.milliseconds)
            assertEquals(
                Nanos(300_000_000L),
                clock.nextWait(),
                "the second wait is 150 ms after the first",
            )
            clock.advance(150.milliseconds)
            val last = withTimeout(10.seconds) { closed.await() }.last
            assertEquals(3, ends, "dialled again after each wait until the plan gave up")
            assertIs<NotOpened>(last, "was $last")
        }

    @Test
    fun theConfigsRedialHintsAreWhatASessionWaitsOn() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val frames = Frames()
            var ends = 0
            val plan =
                ReconnectDecide { _, _, now ->
                    if (++ends < 3) ReconnectDecision.retryAt(Nanos(now.raw + 60_000_000_000L)) else ReconnectDecision.GiveUp
                }
            var waits = 0
            // Hints that always say "dial now": the plan's minute-long waits are never slept.
            val hints =
                RedialHints { _, _, redial ->
                    waits++
                    redial.dialNow()
                }
            val session = Session(frames, Limits.Default, Reconnect.with(plan))
            // The two 60 s waits, if slept, would outlast this test's 60 s guard: nothing reads how long the run took.
            val closed =
                session.runOn(
                    TcpConnection.transport(
                        Dial("127.0.0.1", REFUSED_PORT),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withRedialHints(hints),
                    ),
                )
            assertTrue(waits >= 2, "each wait between the three dials went to the config's hints: $waits")
            assertIs<NotOpened>(closed.last, "was ${closed.last}")
        }

    @Test
    fun aPeerThatDoesNotReadLeavesTheMachineWithZeroRoomNotTheHeapGrowing() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val frameCount = 4096
            val size = 4096
            val total = frameCount.toLong() * (4 + size)
            val frames = Frames()
            val canRead = kotlinx.coroutines.CompletableDeferred<Unit>()
            val sum = kotlinx.coroutines.CompletableDeferred<Long>()
            val server =
                serve { client ->
                    canRead.await()
                    sum.complete(checksum(client, total))
                }
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) {
                    session.runOn(
                        TcpConnection.transport(
                            Dial("127.0.0.1", server.port()),
                            ClientTls.Plaintext,
                            config = TransportConfig.Default.leaked(),
                        ),
                    )
                }
            var expected = 0L
            var stalled = false
            val inFlight = ArrayDeque<Send>()
            for (i in 0 until frameCount) {
                val body = pattern(size, i)
                expected = checksumOf(expected, size, body)
                inFlight.addLast(session.send(frames, body))
                if (inFlight.size == 512) {
                    // Until the peer reads, sends stop being written: the machine sees zero room.
                    if (!canRead.isCompleted && withTimeoutOrNull(2.seconds) { inFlight.first().done.await() } == null) {
                        // Nothing more was taken while the peer did not read: the sends wait in the machine, owed.
                        stalled = true
                        assertTrue(frames.roomOuts.load() > 0, "the machine saw zero room while the peer was not reading")
                        canRead.complete(Unit)
                    }
                    withTimeout(30.seconds) { inFlight.removeFirst().done.await() }
                }
            }
            canRead.complete(Unit)
            assertEquals(expected, withTimeout(60.seconds) { sum.await() }, "every byte arrived, in order")
            assertTrue(stalled, "with the peer not reading, sends stopped being taken (nothing buffered without bound)")
            session.close(Duration.ZERO, RawCode(1))
            withTimeout(10.seconds) { closed.await() }
            server.close()
        }

    @Test
    fun aWakeTimeTheMachineAsksForRunsItsFlushNoEarlier() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = serve { client -> echo(client, Long.MAX_VALUE) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val clock = HandClock()
            val closed =
                async(
                    Dispatchers.Default,
                ) {
                    session.runOn(
                        TcpConnection.transport(Dial("127.0.0.1", server.port()), ClientTls.Plaintext, config = clock.config().leaked()),
                    )
                }
            session.send(frames, body("wake"))
            // The flush is not run before the instant it asked for: the pump sleeps on the config's clock, which only the test moves.
            assertEquals(Nanos(50_000_000L), clock.nextWait(), "the machine asked to wake in 50 ms")
            clock.advance(50.milliseconds)
            while (withTimeout(10.seconds) { frames.events.receive() } != "woke") Unit
            session.close(Duration.ZERO, RawCode(1))
            withTimeout(10.seconds) { closed.await() }
            server.close()
        }

    /** What a machine sends through the pump is in the connection's counts as an app's own write is: every byte, once. */
    @Test
    fun aConnectionAMachineWritesOnCountsItsBytesOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = serve { client -> client.awaitEnd() }
            val observed = TransportConfig.Default.leaked().observe(AllLayers.Info, Observer { })
            val client =
                TcpConnection.connect(Dial("127.0.0.1", server.port()), ClientTls.Plaintext, config = observed).orReturn {
                    error("no connection: $it")
                }
            ByteStreamLink(client).writeAll(listOf("head ".toReadBuffer(), "body".toReadBuffer()), MustBeWritten)
            val counted = assertIs<LinkStats.Counted>(client.stats())
            client.closeInBackground()
            server.close()
            assertEquals(9.bytes, counted.bytesOut)
            assertEquals(1L, counted.writes)
        }

    private object MustBeWritten : LinkWrites {
        override fun written() = Unit

        override fun ended(end: End) = error("the link ended: $end")
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────────────────────────

    private suspend fun nextEvent(
        frames: Frames,
        prefix: String,
    ): String {
        while (true) {
            val e = withTimeout(10.seconds) { frames.events.receive() }
            if (e.startsWith(prefix)) return e
        }
    }

    private suspend fun CoroutineScope.serve(handle: suspend (TcpConnection) -> Unit): PlatformTcpListener = serve { c, _ -> handle(c) }

    /** A server on loopback whose every accepted client runs [handle] (with its number from 0) and is then closed. */
    private suspend fun CoroutineScope.serve(handle: suspend (TcpConnection, Int) -> Unit): PlatformTcpListener {
        val server = PlatformTcpListener.allocate()
        val accepted = server.bindLoopback()
        launch(Dispatchers.Default) {
            var index = 0
            accepted.collect { client ->
                val number = index++
                launch {
                    try {
                        handle(client.asTestConnection(), number)
                    } catch (_: Throwable) {
                    } finally {
                        client.close()
                    }
                }
            }
        }
        return server
    }

    /** Writes back everything read until [total] bytes were, or the client finished. */
    private suspend fun echo(
        client: TcpConnection,
        total: Long,
    ) {
        var seen = 0L
        while (seen < total) {
            val chunk = client.readCopyOrNull() ?: return
            seen += chunk.remaining()
            client.writeOrThrow(chunk)
            chunk.freeIfNeeded()
        }
    }

    /** Reads until the connection ends and answers how it ended. */
    private suspend fun TcpConnection.readEnd(): Any? {
        while (true) {
            read(Deadline.Within(10.seconds)) { copy() }.fold({ }, { return it })
        }
    }

    private suspend fun TcpConnection.awaitEnd() {
        while (true) {
            (readCopyOrNull() ?: return).freeIfNeeded()
        }
    }

    /** Reads [total] bytes and answers their checksum. */
    private suspend fun checksum(
        client: TcpConnection,
        total: Long,
    ): Long {
        var h = 0L
        var seen = 0L
        while (seen < total) {
            val b = client.readCopyOrNull() ?: return h
            seen += b.remaining()
            while (b.hasRemaining()) h = h * 31 + (b.readByte().toInt() and 0xff)
            b.freeIfNeeded()
        }
        return h
    }

    private fun checksumOf(
        start: Long,
        size: Int,
        body: ReadBuffer,
    ): Long {
        var h = start
        val header = BufferFactory.Default.allocate(4.bytes)
        header.writeInt(size)
        header.resetForRead()
        while (header.hasRemaining()) h = h * 31 + (header.readByte().toInt() and 0xff)
        val view = body.slice()
        while (view.hasRemaining()) h = h * 31 + (view.readByte().toInt() and 0xff)
        return h
    }

    private fun frameOf(body: ReadBuffer): ReadBuffer {
        val b = BufferFactory.Default.allocate((4 + body.remaining()).bytes)
        b.writeInt(body.remaining())
        b.write(body)
        b.resetForRead()
        return b
    }

    /** The next instant something waited for, not counting the connect's own budget (the dial arms it on the clock too, and drops it): any instant that far away is it. */
    private suspend fun HandClock.nextWait(): Nanos {
        while (true) {
            val at = withTimeout(10.seconds) { sleeps.receive() }
            if (at.raw - now().raw < DIALS_OWN.inWholeNanoseconds) return at
        }
    }

    private companion object {
/** The shortest limit a dial sets for itself: a failed one waits this long for its loop to close its socket; the connect's own is 15 s. */
        val DIALS_OWN = 1.seconds
    }
}
