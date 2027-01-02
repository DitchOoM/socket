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
import com.ditchoom.io.Portion
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.view
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OwnCodeThrew
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.acceptEnd
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.linkEnd
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.sansio.Frames
import com.ditchoom.transport.sansio.MachineBug
import com.ditchoom.transport.sansio.body
import com.ditchoom.transport.sansio.finish
import com.ditchoom.transport.sansio.isPattern
import com.ditchoom.transport.sansio.pattern
import com.ditchoom.transport.sansio.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Sessions run over real loopback sockets through the pump: [TcpConnection.transport] (and the same pump with small
 * bounds, through [BoundedTransport]), against a server written with this library's plain sockets. Every platform.
 */
@OptIn(ExperimentalAtomicApi::class)
class SocketTransportTests {
    /** The server refused the certificate WE presented: the typed rejection stays typed, with the words of the client's chain, whichever side ends it. */
    @Test
    fun aRefusedClientCertificateKeepsItsTypedRejectionAtTheDialAndAtTheAccept() {
        val rejection =
            PeerCertificateRejection.ChainNotVerified(
                "the client",
                ChainVerdict(ChainFault.Expired, PlatformVerifyError.X509(10, "certificate has expired")),
                TrustStoreUsed.SuppliedAnchors,
                PresentedChain.NotReported,
            )
        val thrown = TransportException(TransportFailure.Tls.ClientCertificateRejected(rejection))
        val dialed = Dialed.Target(Dial("example.com", 443))
        assertSame(rejection, assertIs<TrustFailure.Chain>(assertIs<Untrusted>(dialEnd(thrown, dialed)).why).rejection)
        assertSame(rejection, assertIs<TrustFailure.Chain>(assertIs<Untrusted>(acceptEnd(thrown)).why).rejection)
        assertFalse("verifier" in rejection.description, "no verifier of the app said this: ${rejection.description}")
        assertFalse("The server" in rejection.description, "it is not the server's chain: ${rejection.description}")
    }

    @Test
    fun aRefusedCertificateEndsTheDialAsUntrustedAndAnotherHandshakeFailureAsUnreachable() {
        val untrusted =
            dialEnd(
                TransportException(
                    TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                ),
            )
        assertSame(PeerCertificateRejection.NoPeerCertificate, assertIs<TrustFailure.Chain>(assertIs<Untrusted>(untrusted).why).rejection)
        assertEquals<Retry>(Retry.WhenNetworkChanges, untrusted.kind.retry, "a single dial ends with it")
        val pinned =
            TransportException(TlsFault.CertificateInvalid(PlatformDetail.Text("bad certificate")))
        assertIs<Untrusted>(dialEnd(pinned))
        val handshake =
            assertIs<NotOpened.NotSecure.HandshakeFailed>(
                dialEnd(TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text("handshake_failure")))),
            )
        assertIs<TlsFault.HandshakeFailed>(handshake.fault)
        assertEquals<Retry>(Retry.Soon, handshake.kind.retry, "retried as any dial that failed")
        assertIs<NotOpened>(
            dialEnd(
                TransportException(
                    IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("an I/O failure while dialing")),
                ),
            ),
            "a socket's failure is retried",
        )
        val bug = IllegalStateException("not a socket's")
        assertSame(bug, assertIs<OwnCodeThrew>(dialEnd(bug), "our own code throwing is never an unreachable peer").cause)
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
    fun aLostLinkKeepsItsLossKindInTheEnd() {
        for (kind in listOf(LossKind.PeerUnanswered, LossKind.DestroyedByOs, LossKind.NetworkGone)) {
            assertEquals(kind, assertIs<End.Lost>(linkEnd(TransportException(TransportFailure.Closed.LinkLost(kind)))).why)
        }
    }

    @Test
    fun framesEchoBackInOrderAndThePeersFinishEndsTheLink() =
        runTest {
            val net = FakeNetwork(this)
            val sizes = List(300) { i -> if (i % 50 == 0) 20_000 + i else 1 + (i * 37) % 3000 }
            val total = sizes.sumOf { 4 + it }.toLong()
            val server = serve(net) { client -> echo(client, total) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async {
                    session.runOn(
                        net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                    )
                }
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
        runTest {
            val net = FakeNetwork(this)
            // The machine the refused dial reaches: it is up and nothing listens there.
            net.host(FAKE_SERVER) { }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                session.runOn(
                    net.transport(Dial(FAKE_SERVER, REFUSED_PORT), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                )
            assertIs<NotOpened.TurnedAway.PortClosed>(closed.last, "was ${closed.last}")
            assertEquals(0, frames.built.load(), "the machine is never built for a link that never opened")
        }

    @Test
    fun keptSlicesHoldTheChunksAndReadingStopsUntilTheyAreReleased() =
        runTest {
            val net = FakeNetwork(this)
            val count = 40
            val server =
                serve(net) { client ->
                    for (i in 0 until count) client.writeOrThrow(frameOf(pattern(1000, i)))
                    client.awaitEnd()
                }
            val frames = Frames(keepAll = true)
            val session = Session(frames, Limits.Default, Reconnect.Never)
            // 4 chunks of 1 KiB: at most 4 KiB can be held at once.
            val transport = BoundedTransport(net, server.port().number, Limits.Default.withMaxHeldBytes(4096.bytes), chunkBytes = 1024)
            val closed = async { session.runOn(transport) }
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
        runTest {
            val net = FakeNetwork(this)
            val server =
                serve(net) { client ->
                    client.writeOrThrow(frameOf(pattern(10_000, 3)))
                    client.awaitEnd()
                }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val bounds = Limits.Default.withMaxMessageBytes(12_000.bytes)
            val closed = async { session.runOn(BoundedTransport(net, server.port().number, bounds, chunkBytes = 1024)) }
            val got = withTimeout(10.seconds) { frames.received.receive() }
            assertTrue(isPattern(got, 10_000, 3), "a 10 000-byte frame read in 1 KiB chunks arrives in one piece")
            session.close(Duration.ZERO, RawCode(1))
            withTimeout(10.seconds) { closed.await() }
            server.close()

            val server2 =
                serve(net) { client ->
                    client.writeOrThrow(frameOf(pattern(20_000, 4)))
                    client.awaitEnd()
                }
            val frames2 = Frames()
            val session2 = Session(frames2, Limits.Default, Reconnect.Never)
            val last = session2.runOn(BoundedTransport(net, server2.port().number, bounds, chunkBytes = 1024)).last
            assertIs<End.Overrun>(last, "a frame past maxMessageBytes ends the link, was $last")
            assertEquals(Limit.MessageBytes, last.which)
            assertEquals(12_000L, last.bound)
            server2.close()
        }

    @Test
    fun aMachineAbortEndsTheLinkByUsWithItsCode() =
        runTest {
            val net = FakeNetwork(this)
            val server = serve(net) { client -> echo(client, Long.MAX_VALUE) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async {
                    session.runOn(
                        net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                    )
                }
            session.send(frames, body("abort"))
            val linkEnd = withTimeout(10.seconds) { frames.ends.await() }
            assertIs<End.WeReset>(linkEnd)
            assertEquals(RawCode(7), linkEnd.code, "the link ends with the code the machine aborted with")
            assertIs<End.WeReset>(withTimeout(10.seconds) { closed.await() }.last)
            server.close()
        }

    @Test
    fun aMachineAbortIsSeenByThePeerAsAResetNotAnEndOfStream() =
        runTest {
            val net = FakeNetwork(this)
            val peerSaw = CompletableDeferred<Any?>()
            // The machine aborts on receiving the "abort" frame: the peer echoes it back, then watches how the connection ends.
            val server =
                serve(net) { client ->
                    val frame = client.readCopyOrNull() ?: return@serve
                    client.writeOrThrow(frame)
                    frame.freeIfNeeded()
                    peerSaw.complete(client.readEnd())
                }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async {
                    session.runOn(
                        net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                    )
                }
            session.send(frames, body("abort"))
            val last = withTimeoutOrNull(10.seconds) { closed.await() }?.last
            assertIs<End.WeReset>(last, "the session ended with $last")
            val saw = withTimeoutOrNull(10.seconds) { peerSaw.await() }
            assertIs<End.PeerReset>(saw, "the peer saw $saw after our abort, not a reset")
            server.close()
        }

    @Test
    fun aGracefulFinishIsSeenByThePeerAsAnEndOfStream() =
        runTest {
            val net = FakeNetwork(this)
            val peerSaw = CompletableDeferred<Any?>()
            val server = serve(net) { client -> peerSaw.complete(client.readEnd()) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async {
                    session.runOn(
                        net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                    )
                }
            session.send(frames, body("hello"))
            session.finish(frames)
            val saw = withTimeout(10.seconds) { peerSaw.await() }
            assertSame(End.PeerFinished, saw, "the peer saw $saw after our graceful finish")
            withTimeout(10.seconds) { closed.cancelAndJoin() }
            server.close()
        }

    @Test
    fun aMachineThatThrowsEndsWithThrewHoldingItAndTheRunnerGetsItThrown() =
        runTest {
            val net = FakeNetwork(this)
            val server = serve(net) { client -> echo(client, Long.MAX_VALUE) }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async {
                    runCatching {
                        session.runOn(
                            net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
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
        runTest {
            val net = FakeNetwork(this)
            val bug = IllegalStateException("a bug in the link's reader")
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed = async { runCatching { session.runOn(ThrowingReaderTransport(bug)) } }
            val linkEnd = assertIs<End.Threw>(withTimeout(10.seconds) { frames.ends.await() }, "a reader's bug is never a clean end")
            assertSame(bug, linkEnd.cause)
            assertIs<IllegalStateException>(withTimeout(10.seconds) { closed.await() }.exceptionOrNull())
        }

    @Test
    fun aLinkTheServerDropsIsDialledAgainAndTheNextOneCarriesTheSession() =
        runTest {
            val net = FakeNetwork(this)
            val server =
                serve(net) { client, index ->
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
                async {
                    session.runOn(
                        net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                    )
                }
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
    fun wantStopDropsWhatFollowsAndOurFinishThenEndsTheLink() =
        runTest {
            val net = FakeNetwork(this)
            val server =
                serve(net) { client ->
                    for (t in listOf("a1", "stop", "a2", "a3")) client.writeOrThrow(frameOf(body(t)))
                    client.closeInBackground()
                }
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val closed =
                async {
                    session.runOn(
                        net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                    )
                }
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

    private suspend fun CoroutineScope.serve(
        net: FakeNetwork,
        handle: suspend (TcpConnection) -> Unit,
    ): PlatformTcpListener = serve(net) { c, _ -> handle(c) }

    /** A server on loopback whose every accepted client runs [handle] (with its number from 0) and is then closed. */
    private suspend fun CoroutineScope.serve(
        net: FakeNetwork,
        handle: suspend (TcpConnection, Int) -> Unit,
    ): PlatformTcpListener {
        val server = net.server()
        val accepted = net.bindLoopback(server)
        launch {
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
}

/** The socket transport's pump with chosen bounds, for tests of those bounds. */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
internal class BoundedTransport(
    private val net: FakeNetwork,
    private val port: Int,
    private val limits: Limits,
    private val chunkBytes: Int,
) : Transport {
    override val memory: BufferFactory = BufferFactory.managed()

    override val clock: Clock get() = net.config().clock

    override suspend fun run(session: Driven): Failure {
        val socket = net.client(TransportConfig.Default.leaked())
        try {
            socket.open(Dial(FAKE_SERVER, port))
        } catch (e: CancellationException) {
            socket.close()
            throw e
        } catch (e: Throwable) {
            socket.close()
            return dialEnd(e)
        }
        return drive(ByteStreamLink(socket.asTestConnection()), session, clock, limits, chunkBytes.bytes, memory)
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
                    portion: Portion,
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
            memory,
        )
}

private val DIALED = Dialed.Target(Dial(FAKE_SERVER, 7000))

/** The dial end of [e] for a dial of [DIALED]. */
private fun dialEnd(e: Throwable): Failure = dialEnd(e, DIALED)
