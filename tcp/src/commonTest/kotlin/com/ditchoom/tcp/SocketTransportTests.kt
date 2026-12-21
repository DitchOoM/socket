@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.view
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.RedialHints
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.linkEnd
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.sansio.Frames
import com.ditchoom.transport.sansio.MachineBug
import com.ditchoom.transport.sansio.Send
import com.ditchoom.transport.sansio.body
import com.ditchoom.transport.sansio.finish
import com.ditchoom.transport.sansio.isPattern
import com.ditchoom.transport.sansio.pattern
import com.ditchoom.transport.sansio.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Sessions run over real loopback sockets through the pump: [TcpConnection.transport] (and the same pump with small
 * bounds, through [BoundedTransport]), against a server written with this library's plain sockets. Every platform.
 */
@OptIn(ExperimentalAtomicApi::class)
class SocketTransportTests {
    @Test
    fun aRefusedCertificateEndsTheDialAsUntrustedAndAnotherHandshakeFailureAsUnreachable() {
        val untrusted =
            dialEnd(
                TransportException(
                    TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                ),
            )
        assertSame(PeerCertificateRejection.NoPeerCertificate, assertIs<TrustFailure.Chain>(assertIs<Untrusted>(untrusted).why).rejection)
        assertIs<Rejected>(untrusted, "never retried")
        val pinned =
            TransportException(TlsFault.CertificateInvalid(PlatformDetail.Text("bad certificate")))
        assertIs<Untrusted>(dialEnd(pinned))
        val handshake =
            assertIs<Unreachable>(dialEnd(TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text("handshake_failure")))))
        assertIs<TlsFault.HandshakeFailed>(handshake.why)
        assertIs<Unavailable>(handshake, "retried as any dial that failed")
        assertIs<Unreachable>(
            dialEnd(
                TransportException(
                    IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("an I/O failure while dialing")),
                ),
            ),
            "a socket's failure is retried",
        )
        val bug = IllegalStateException("not a socket's")
        assertSame(bug, assertIs<End.Threw>(dialEnd(bug), "our own code throwing is never an unreachable peer").cause)
    }

    @Test
    fun aLinkThatThrowsASocketFailureIsLostAndOneThatThrowsAnythingElseIsThrew() {
        assertIs<End.PeerReset>(linkEnd(TransportException(TransportFailure.Closed.ConnectionReset())))
        assertEquals(
            LossKind.Other,
            assertIs<End.Lost>(
                linkEnd(
                    TransportException(
                        IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("an I/O failure")),
                    ),
                ),
            ).why,
        )
        val bug = IllegalStateException("a bug below the pump")
        assertSame(bug, assertIs<End.Threw>(linkEnd(bug), "a bug is never a lost link").cause)
    }

    @Test
    fun framesEchoBackInOrderAndThePeersFinishEndsTheLink() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val sizes = List(300) { i -> if (i % 50 == 0) 20_000 + i else 1 + (i * 37) % 3000 }
            val total = sizes.sumOf { 4 + it }.toLong()
            val server = serve { client -> echo(client, total) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            sizes.forEachIndexed { i, size -> session.send(frames, pattern(size, i)) }
            sizes.forEachIndexed { i, size ->
                val got = withTimeout(20.seconds) { frames.received.receive() }
                assertTrue(isPattern(got, size, i), "frame $i of $size bytes came back intact")
            }
            val last = withTimeout(10.seconds) { closed.await() }.last
            assertIs<End.PeerFinished>(last, "the server closed after echoing everything, and we had finished")
            server.close()
        }

    @Test
    fun aRefusedDialEndsTypedWithNothingThrown() =
        runTestNoTimeSkipping {
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed = session.runOn(TcpConnection.transport(Dial("127.0.0.1", REFUSED_PORT), TransportConfig.Default.leaked()))
            assertIs<TransportFailure.Connect.Refused>(assertIs<Unreachable>(closed.last, "was ${closed.last}").why)
            assertEquals(0, frames.built.load(), "the machine is never built for a link that never opened")
        }

    @Test
    fun withNoNetworkMonitorARefusedDialIsRetriedOnThePlainBackoff() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val frames = Frames()
            var ends = 0
            val plan =
                ReconnectDecide { _, _, now ->
                    if (++ends < 3) ReconnectDecision.retryAt(Nanos(now.raw + 150_000_000L)) else ReconnectDecision.GiveUp
                }
            val session = Session(frames, Limits.Default, Reconnect.with(plan))
            val started = TimeSource.Monotonic.markNow()
            val closed = session.runOn(TcpConnection.transport(Dial("127.0.0.1", REFUSED_PORT), TransportConfig.Default.leaked()))
            val took = started.elapsedNow()
            assertEquals(3, ends, "dialled again after each wait until the plan gave up")
            assertIs<Unreachable>(closed.last, "was ${closed.last}")
            assertTrue(took >= 290.milliseconds, "two waits of the plan's 150 ms were slept in full, not cut short: $took")
        }

    @Test
    fun theConfigsRedialHintsAreWhatASessionWaitsOn() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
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
                    TcpConnection.transport(Dial("127.0.0.1", REFUSED_PORT), TransportConfig.Default.leaked().withRedialHints(hints)),
                )
            assertTrue(waits >= 2, "each wait between the three dials went to the config's hints: $waits")
            assertIs<Unreachable>(closed.last, "was ${closed.last}")
        }

    @Test
    fun keptSlicesHoldTheChunksAndReadingStopsUntilTheyAreReleased() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val count = 40
            val server =
                serve { client ->
                    for (i in 0 until count) client.writeFully(frameOf(pattern(1000, i)))
                    client.awaitEnd()
                }
            val frames = Frames(keepAll = true)
            val session = Session(frames, Limits.Default, Reconnect.Never)
            // 4 chunks of 1 KiB: at most 4 KiB can be held at once.
            val transport = BoundedTransport(server.port().number, Limits.Default.withMaxHeldBytes(4096.bytes), chunkBytes = 1024)
            val closed = async(Dispatchers.Default) { session.runOn(transport) }
            val held = ArrayList<com.ditchoom.buffer.pool.ByteSegments>()
            // Hold everything: the pump runs out of chunks and stops reading.
            while (withTimeoutOrNull(500.milliseconds) { frames.kept.receive() }?.also { held += it } != null) Unit
            assertTrue(held.size in 1..4, "with 4 KiB of chunks held, at most 4 frames of 1000 bytes are read; got ${held.size}")
            // Release them: reading resumes, and every frame arrives whole and in order.
            var next = 0

            fun check(k: com.ditchoom.buffer.pool.ByteSegments) {
                assertTrue(isPattern(k.view(), 1000, next), "kept frame $next intact")
                next++
                k.close()
            }
            held.forEach(::check)
            while (next < count) check(withTimeout(10.seconds) { frames.kept.receive() })
            session.close(1.seconds, RawCode(1))
            val last = withTimeout(10.seconds) { closed.await() }.last
            assertIs<End.WeReset>(last, "a session closed with the peer silent aborts at the deadline")
            server.close()
        }

    @Test
    fun aUnitLargerThanAChunkIsJoinedAndOnePastTheMessageBoundIsAnOverrun() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server =
                serve { client ->
                    client.writeFully(frameOf(pattern(10_000, 3)))
                    client.awaitEnd()
                }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val bounds = Limits.Default.withMaxMessageBytes(12_000.bytes)
            val closed = async(Dispatchers.Default) { session.runOn(BoundedTransport(server.port().number, bounds, chunkBytes = 1024)) }
            val got = withTimeout(10.seconds) { frames.received.receive() }
            assertTrue(isPattern(got, 10_000, 3), "a 10 000-byte frame read in 1 KiB chunks arrives in one piece")
            session.close(Duration.ZERO, RawCode(1))
            withTimeout(10.seconds) { closed.await() }
            server.close()

            val server2 =
                serve { client ->
                    client.writeFully(frameOf(pattern(20_000, 4)))
                    client.awaitEnd()
                }
            val frames2 = Frames()
            val session2 = Session(frames2, Limits.Default, Reconnect.Never)
            val last = session2.runOn(BoundedTransport(server2.port().number, bounds, chunkBytes = 1024)).last
            assertIs<End.Overrun>(last, "a frame past maxMessageBytes ends the link, was $last")
            assertEquals(Limit.MessageBytes, last.which)
            assertEquals(12_000L, last.bound)
            server2.close()
        }

    @Test
    fun aPeerThatDoesNotReadLeavesTheMachineWithZeroRoomNotTheHeapGrowing() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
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
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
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
    fun aMachineAbortEndsTheLinkByUsWithItsCode() =
        runTestNoTimeSkipping {
            val server = serve { client -> echo(client, Long.MAX_VALUE) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            session.send(frames, body("abort"))
            val linkEnd = withTimeout(10.seconds) { frames.ends.await() }
            assertIs<End.WeReset>(linkEnd)
            assertEquals(RawCode(7), linkEnd.code, "the link ends with the code the machine aborted with")
            assertIs<End.WeReset>(withTimeout(10.seconds) { closed.await() }.last)
            server.close()
        }

    @Test
    fun aMachineAbortIsSeenByThePeerAsAResetNotAnEndOfStream() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val peerSaw = CompletableDeferred<Any?>()
            // The machine aborts on receiving the "abort" frame: the peer echoes it back, then watches how the connection ends.
            val server =
                serve { client ->
                    val frame = client.readCopyOrNull() ?: return@serve
                    client.writeFully(frame)
                    frame.freeIfNeeded()
                    peerSaw.complete(client.readEnd())
                }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            session.send(frames, body("abort"))
            val last = withTimeoutOrNull(10.seconds) { closed.await() }?.last
            assertIs<End.WeReset>(last, "the session ended with $last")
            val saw = withTimeoutOrNull(10.seconds) { peerSaw.await() }
            assertIs<End.PeerReset>(saw, "the peer saw $saw after our abort, not a reset")
            server.close()
        }

    @Test
    fun aGracefulFinishIsSeenByThePeerAsAnEndOfStream() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val peerSaw = CompletableDeferred<Any?>()
            val server = serve { client -> peerSaw.complete(client.readEnd()) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            session.send(frames, body("hello"))
            session.finish(frames)
            val saw = withTimeout(10.seconds) { peerSaw.await() }
            assertSame(End.PeerFinished, saw, "the peer saw $saw after our graceful finish")
            withTimeout(10.seconds) { closed.cancelAndJoin() }
            server.close()
        }

    @Test
    fun aMachineThatThrowsEndsWithThrewHoldingItAndTheRunnerGetsItThrown() =
        runTestNoTimeSkipping {
            val server = serve { client -> echo(client, Long.MAX_VALUE) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(Dispatchers.Default) {
                    runCatching {
                        session.runOn(
                            TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked()),
                        )
                    }
                }
            session.send(frames, body("throw"))
            val linkEnd = assertIs<End.Threw>(withTimeout(10.seconds) { frames.ends.await() }, "a bug is never a clean end")
            assertIs<MachineBug>(linkEnd.cause)
            // The same bug (coroutines may hand the runner a stack-trace-recovered copy of it).
            assertIs<MachineBug>(withTimeout(10.seconds) { closed.await() }.exceptionOrNull())
            assertEquals("ended $linkEnd", assertFailsWith<IllegalStateException> { session.send(frames, body("late")) }.message)
            server.close()
        }

    @Test
    fun aLinkReaderThatThrowsEndsTheMachineWithThrewHoldingItAndTheRunnerGetsItThrown() =
        runTestNoTimeSkipping {
            val bug = IllegalStateException("a bug in the link's reader")
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed = async(Dispatchers.Default) { runCatching { session.runOn(ThrowingReaderTransport(bug)) } }
            val linkEnd = assertIs<End.Threw>(withTimeout(10.seconds) { frames.ends.await() }, "a reader's bug is never a clean end")
            assertSame(bug, linkEnd.cause)
            assertIs<IllegalStateException>(withTimeout(10.seconds) { closed.await() }.exceptionOrNull())
        }

    @Test
    fun aLinkTheServerDropsIsDialledAgainAndTheNextOneCarriesTheSession() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server =
                serve { client, index ->
                    if (index == 0) return@serve // drop the first at once
                    echo(client, 4L + 5)
                }
            val frames = Frames()
            val again =
                ReconnectDecide { _, _, now ->
                    if (frames.built.load() <
                        2
                    ) {
                        ReconnectDecision.retryAt(now)
                    } else {
                        ReconnectDecision.GiveUp
                    }
                }
            val session = Session(frames, Limits.Default, Reconnect.with(again))
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            while (true) {
                val e = withTimeout(10.seconds) { frames.events.receive() }
                if (e.startsWith("built LinkAttempt.After(2")) break
            }
            session.send(frames, body("again"))
            while (withTimeout(10.seconds) { frames.events.receive() } != "got again") Unit
            assertIs<End.PeerFinished>(withTimeout(10.seconds) { closed.await() }.last)
            assertEquals(2, frames.built.load())
            server.close()
        }

    @Test
    fun aWakeTimeTheMachineAsksForRunsItsFlushNoEarlier() =
        runTestNoTimeSkipping {
            val server = serve { client -> echo(client, Long.MAX_VALUE) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            val start = TimeSource.Monotonic.markNow()
            session.send(frames, body("wake"))
            while (withTimeout(10.seconds) { frames.events.receive() } != "woke") Unit
            assertTrue(start.elapsedNow() >= 50.milliseconds, "woke after ${start.elapsedNow()}, asked for 50 ms")
            session.close(Duration.ZERO, RawCode(1))
            withTimeout(10.seconds) { closed.await() }
            server.close()
        }

    @Test
    fun wantStopDropsWhatFollowsAndOurFinishThenEndsTheLink() =
        runTestNoTimeSkipping {
            val server =
                serve { client ->
                    for (t in listOf("a1", "stop", "a2", "a3")) client.writeFully(frameOf(body(t)))
                    client.close()
                }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            assertEquals("got a1", nextEvent(frames, "got"))
            assertEquals("stop", nextEvent(frames, "stop"))
            session.finish(frames)
            val last = withTimeout(10.seconds) { closed.await() }.last
            assertIs<End.PeerFinished>(last, "we stopped reading, the peer finished, and so did we")
            var e = frames.events.tryReceive().getOrNull()
            while (e != null) {
                assertTrue(!e.startsWith("got a"), "nothing after stop is delivered, saw $e")
                e = frames.events.tryReceive().getOrNull()
            }
            server.close()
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
                        handle(client, number)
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
            client.writeFully(chunk)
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

    private suspend fun TcpConnection.writeFully(buffer: ReadBuffer) {
        while (buffer.hasRemaining()) {
            writeAvailable(buffer, Duration.INFINITE)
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
}

/** The socket transport's pump with chosen bounds, for tests of those bounds. */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
internal class BoundedTransport(
    private val port: Int,
    private val limits: Limits,
    private val chunkBytes: Int,
) : Transport {
    override val memory: BufferFactory = BufferFactory.managed()

    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): Failure {
        val socket = TcpConnection.allocate(TransportConfig.Default.leaked())
        try {
            socket.open(Dial("127.0.0.1", port))
        } catch (e: CancellationException) {
            socket.close()
            throw e
        } catch (e: Throwable) {
            socket.close()
            return dialEnd(e)
        }
        return drive(ByteStreamLink(socket), session, clock, limits, chunkBytes.bytes)
    }
}

/** A pump over a link whose reader throws [bug]: a bug below the machine, not the network. */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
private class ThrowingReaderTransport(
    private val bug: Throwable,
) : Transport {
    override val memory: BufferFactory = BufferFactory.managed()

    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): Failure =
        drive(
            object : ByteLink {
                override val info: LinkInfo get() = LinkInfo.ByteStream

                override suspend fun read(
                    into: WriteBuffer,
                    to: LinkReads,
                ): Unit = throw bug

                override suspend fun write(
                    segments: List<ReadBuffer>,
                    to: LinkWrites,
                ) = to.written()

                override suspend fun finish(to: LinkWrites) = to.written()

                override fun stop(code: EndCode) = Unit

                override suspend fun abort(code: EndCode) = Unit

                override suspend fun close() = Unit
            },
            session,
            clock,
            Limits.Default,
            4096.bytes,
        )
}

private val DIALED = Dialed.Target(Dial("127.0.0.1", 7000))

/** The dial end of [e] for a dial of [DIALED]. */
private fun dialEnd(e: Throwable): Failure = dialEnd(e, DIALED)
