@file:OptIn(InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.testsuite.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.link.QuicClaim
import com.ditchoom.quic.read
import com.ditchoom.quic.write
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.Rfc9443Claims
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.Unclaimed
import com.ditchoom.udp.share
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Shared QUIC server test suite, on the public `QuicListener.bind` / `QuicConnection.connect` entry points. Each platform extends this
 * with its certificates; everything else is inherited, so the same tests run on JVM, Android, Linux and Apple.
 *
 * Every listener is opened by [withListener], which closes it when its block ends; every client connection by the
 * block form of `QuicConnection.connect`, which closes it when its block ends. A listener queues every connection from its bind,
 * so a client cannot arrive before the handler is running; nothing here waits for one to start.
 *
 * [wrapTestBody] is the platform extension point for skipping tests when the native quiche binding isn't present.
 */
@OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class)
abstract class QuicServerTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /**
     * TLS config whose server cert is a self-signed `localhost` certificate (SAN `DNS:localhost,IP:127.0.0.1`), used by
     * the CA-trust tests: pinned-trust verification needs a cert that both chains to a known anchor and matches the
     * connect hostname.
     */
    abstract fun localhostTlsConfig(): QuicTlsConfig

    /** PEM of the self-signed `localhost` cert above — pinned by the client as its trust anchor. */
    abstract fun localhostCertPem(): String

    /** PEM of an unrelated cert that does NOT sign [localhostTlsConfig]'s server cert. */
    abstract fun unrelatedCaPem(): String

    /** Platform hook for skip-on-missing-native-lib semantics. */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    val testQuicOptions =
        QuicClientOptions.Default
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withTraceRing("server-suite")

    @Test
    fun serverBindsAndReportsPort() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    assertTrue(listener.port.number > 0, "Server should bind to a real port")
                }
            }
        }

    @Test
    fun serverAcceptsConnection() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val handlerRan = CompletableDeferred<Unit>()
                    val serving = launch { listener.serve { handlerRan.complete(Unit) } }
                    try {
                        // The client holds its connection until the handler ran: a connection that ends in the serve that
                        // completes its handshake is never offered to a handler.
                        withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) {
                            withTimeout(10.seconds) { handlerRan.await() }
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun echoSingleStream() =
        runQuicTest {
            wrapTestBody {
                withEchoListener(testTlsConfig()) { port ->
                    val echoed =
                        withConnection("localhost", port, testQuicOptions, timeout = 10.seconds) { connection ->
                            connection
                                .openStream {
                                    assertIs<StreamWrite.Written>(send.writeText("hello quic!"))
                                    receive.readExactly("hello quic!".length, BOUNDED_READ)
                                }.orFail()
                        }
                    assertEquals("hello quic!", echoed)
                }
            }
        }

    /**
     * A write takes a buffer of any memory: the stream's send queue holds a copy. A buffer from
     * `BufferFactory.managed()` — heap on every platform, asserted, so the test cannot pass without one — and from
     * `BufferFactory.Default` — heap on Linux Kotlin/Native, native elsewhere — each round-trips intact, as does one from
     * the connection's own factory.
     */
    @Test
    fun writeTakesABufferOfAnyMemory() =
        runQuicTest {
            wrapTestBody {
                withEchoListener(testTlsConfig()) { port ->
                    withConnection("localhost", port, testQuicOptions, timeout = 10.seconds) { connection ->
                        connection
                            .openStream {
                                val candidates =
                                    listOf(
                                        "BufferFactory.Default" to BufferFactory.Default,
                                        "BufferFactory.managed()" to BufferFactory.managed(),
                                        "QuicConnection.bufferFactory" to connection.bufferFactory,
                                    )
                                var heapBuffersSeen = 0
                                for ((name, factory) in candidates) {
                                    val payload = "any-memory:$name"
                                    val buf = factory.allocate(payload.length.bytes)
                                    try {
                                        buf.writeText(payload, Utf8.Strict)
                                        buf.resetForRead()
                                        if (buf.nativeMemoryAccess == null) heapBuffersSeen++
                                        assertIs<StreamWrite.Written>(send.seam.write(buf), "$name is written")
                                        assertEquals(payload, receive.readExactly(payload.length, BOUNDED_READ), "$name should round-trip")
                                    } finally {
                                        buf.freeIfNeeded()
                                    }
                                }
                                assertTrue(
                                    heapBuffersSeen > 0,
                                    "precondition: BufferFactory.managed() must allocate a buffer without native memory on " +
                                        "this platform, or this test proved nothing",
                                )
                            }.orFail()
                    }
                }
            }
        }

    /**
     * ALPN demultiplexing: ONE listener on ONE UDP port offers two application protocols, and each accepted connection
     * is routed to the handler for the protocol its client negotiated ([QuicHandshakeFacts.applicationProtocol]). Two
     * clients — each offering a single, different ALPN — must land in different handlers, prove it by receiving a
     * handler-specific reply, and observe their own negotiated protocol client-side.
     */
    @Test
    fun alpnDemux_twoProtocolsShareOneListener() =
        runQuicTest {
            wrapTestBody {
                val serverOptions =
                    QuicClientOptions.Default
                        .withCertificateCheck(
                            CertificateCheck.Skipped,
                        ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
                withListener(testTlsConfig(), serverOptions, alpn = Alpn(PROTO_A, listOf(PROTO_B))) { listener ->
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                when (val alpn = connection.handshake.applicationProtocol) {
                                    PROTO_A -> connection.acceptEachStream { replyTagged(this, "a") }
                                    PROTO_B -> connection.acceptEachStream { replyTagged(this, "b") }
                                    else -> throw AssertionError("a protocol the listener does not offer was negotiated: $alpn")
                                }
                            }
                        }
                    try {
                        assertEquals("a:ping" to PROTO_A, roundTrip(listener.port.number, alpn = PROTO_A))
                        assertEquals("b:ping" to PROTO_B, roundTrip(listener.port.number, alpn = PROTO_B))
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** Replies to the stream's first chunk with it prefixed by `"$tag:"` — the handler-identity marker — and finishes. */
    private suspend fun replyTagged(
        incoming: QuicIncomingStream,
        tag: String,
    ) {
        val stream = assertIs<QuicStream>(incoming)
        val text = stream.receive.readText(BOUNDED_READ).getOrElse { throw AssertionError("no request: $it") }
        stream.send.writeText("$tag:$text", Finish.Yes)
    }

    /** Connects offering only [alpn], sends "ping", and returns (reply, client-observed negotiated ALPN). */
    private suspend fun roundTrip(
        port: Int,
        alpn: ApplicationProtocol,
        host: String = "localhost",
    ): Pair<String, ApplicationProtocol> {
        val clientOptions =
            QuicClientOptions.Default
                .withCertificateCheck(
                    CertificateCheck.Skipped,
                ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
        return withConnection(host, port, clientOptions, timeout = 10.seconds, alpn = Alpn(alpn)) { connection ->
            pingOn(connection) to connection.handshake.applicationProtocol
        }
    }

    /** Sends "ping" on a new stream of [connection] and answers the reply the peer finished the stream with. */
    private suspend fun pingOn(connection: QuicConnection): String =
        connection
            .openStream {
                assertIs<StreamWrite.Written>(send.writeText("ping"))
                receive.readToEnd(BOUNDED_READ).first
            }.orFail()

    /**
     * QUIC and a non-QUIC protocol on the SAME UDP port, demultiplexed per RFC 9443.
     *
     * The port is bound by `:udp` and owned by the shared port, not by QUIC: the QUIC listener is served over the handle
     * `claim(QuicClaim)` returns, and the STUN claim's handle receives everything that is not QUIC. A
     * STUN-shaped probe (first byte 0x00) and a real QUIC handshake are driven at that one port, and each must reach its
     * own stack: the QUIC client completes a stream round trip while the probe is answered from the same port.
     */
    @Test
    fun sharedPort_quicAndANonQuicProtocolCoexist() =
        runQuicTest {
            wrapTestBody {
                val shared =
                    UdpSocket
                        .bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                        .share(this) {
                            val quic = claim(QuicClaim)
                            val stun = claim(Rfc9443Claims.Stun)
                            unclaimed(Unclaimed.Drop)
                            quic to stun
                        }.getOrElse { throw AssertionError("the port was not shared: $it") }
                val (quicHandle, stunHandle) = shared.handles
                val port = shared.localAddress.port.number

                // The media half: one receiver, echoing each probe back from the shared port.
                val seen = Channel<Int>(Channel.UNLIMITED)
                val media =
                    launch {
                        stunHandle.receiveEach { received ->
                            seen.trySend(received.payload.remaining)
                            val reply = nativeText("pong")
                            stunHandle.send(received.peer, reply)
                        }
                    }

                val serverOptions =
                    QuicClientOptions.Default
                        .withCertificateCheck(
                            CertificateCheck.Skipped,
                        ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
                val ownerEnd = CompletableDeferred<Unit>()
                val listenerHeld = CompletableDeferred<Unit>()
                // The listener's owner lives in its own task: it ends (listener, connections) before the shared port closes.
                val owner =
                    launch {
                        connectionScope {
                            val listener =
                                bindQuic(Quiche, quicHandle, Alpn("shared-port"), testTlsConfig(), serverOptions.forServer()).getOrElse {
                                    throw AssertionError("not served: $it")
                                }
                            val serving = launch { listener.serve { acceptEachStream { replyTagged(this, "quic") } } }
                            listenerHeld.complete(Unit)
                            ownerEnd.await()
                            serving.cancel()
                        }
                    }
                listenerHeld.await()
                try {
                    // A STUN-shaped probe from an unrelated socket to the shared port.
                    val prober = UdpSocket.connect(Dial("127.0.0.1", port), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                    try {
                        prober.send(stunProbe())
                        assertEquals(
                            stunProbeBytes,
                            withTimeout(5.seconds.scaled) { seen.receive() },
                            "the probe reached the STUN handle, not the QUIC stack",
                        )
                        val answered = assertIs<CopiedReceive.Received>(withTimeout(5.seconds.scaled) { prober.receiveCopied() })
                        assertEquals(
                            "pong",
                            answered.datagram.payload.readText(answered.datagram.payload.remaining()),
                            "the reply came back from the shared port",
                        )
                        answered.datagram.payload.freeIfNeeded()
                    } finally {
                        prober.close()
                    }

                    // …and QUIC still works on that same port, handshake and all.
                    assertEquals(
                        "quic:ping" to ApplicationProtocol("shared-port"),
                        roundTrip(port, alpn = ApplicationProtocol("shared-port"), host = "127.0.0.1"),
                    )
                } finally {
                    ownerEnd.complete(Unit)
                    owner.join()
                    media.cancel()
                    shared.close()
                }
            }
        }

    /**
     * The **client** half of RFC 9443 port sharing: a QUIC client whose local endpoint is a UDP port it does not own,
     * the QUIC claim's handle of a shared port handed to `QuicConnection.connect` as its channel — one socket carrying QUIC and
     * the WebRTC family at once.
     *
     * Asserted: the handshake and a stream round trip complete over the shared branch; and a non-QUIC datagram sent to
     * the client's own port still reaches the media branch, so the sharing is real in both directions rather than QUIC
     * quietly consuming the port.
     */
    @Test
    fun sharedPort_aClientCanRideAPortItDoesNotOwn() =
        runQuicTest {
            wrapTestBody {
                val options =
                    QuicClientOptions.Default
                        .withCertificateCheck(
                            CertificateCheck.Skipped,
                        ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
                withListener(testTlsConfig(), options, host = "127.0.0.1", alpn = Alpn("client-shared")) { listener ->
                    val serving = launch { listener.serve { acceptEachStream { replyTagged(this, "quic") } } }

                    // The client's own port, bound and demultiplexed by something that is not QUIC.
                    val shared =
                        UdpSocket
                            .bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                            .share(this) {
                                val quic = claim(QuicClaim)
                                val stun = claim(Rfc9443Claims.Stun)
                                unclaimed(Unclaimed.Drop)
                                quic to stun
                            }.getOrElse { throw AssertionError("the port was not shared: $it") }
                    val (quicHandle, stunHandle) = shared.handles
                    val seen = Channel<Int>(Channel.UNLIMITED)
                    val media = launch { stunHandle.receiveEach { received -> seen.trySend(received.payload.remaining) } }
                    try {
                        // 127.0.0.1 rather than "localhost": the shared adapter matches each datagram's source against
                        // the peer, and a name that resolved to ::1 while the server bound 127.0.0.1 would look like a
                        // hang rather than a mismatch.
                        val peer = SocketAddress(IpAddress("127.0.0.1"), Port(listener.port.number))
                        val reply =
                            connectionScope {
                                val connection =
                                    connectQuic(Quiche, quicHandle, peer, Host("localhost"), Alpn("client-shared"), options, 10.seconds)
                                        .getOrElse { throw AssertionError("not connected over the shared branch: $it") }
                                try {
                                    pingOn(connection)
                                } finally {
                                    connection.abort(QuicAppErrorCode(0))
                                }
                            }
                        assertEquals("quic:ping", reply, "the handshake and round trip completed over the shared branch")

                        // The port is still shared: a non-QUIC datagram addressed to it reaches the media branch rather
                        // than being swallowed by the QUIC connection that was on the same port.
                        val prober =
                            UdpSocket.connect(
                                Dial("127.0.0.1", shared.localAddress.port.number),
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                            )
                        try {
                            prober.send(stunProbe())
                            assertEquals(
                                stunProbeBytes,
                                withTimeout(5.seconds.scaled) { seen.receive() },
                                "the client's port still serves its owner while QUIC is on it",
                            )
                        } finally {
                            prober.close()
                        }
                    } finally {
                        serving.cancel()
                        media.cancel()
                        shared.close()
                    }
                }
            }
        }

    private val stunProbeBytes = 8

    /** A STUN-shaped datagram: first two bits zero (RFC 8489 / RFC 9443), the rest padding. */
    private fun stunProbe() =
        BufferFactory.deterministic().allocate(8.bytes).apply {
            repeat(8) { writeByte(0) }
            resetForRead()
        }

    /**
     * This host's addresses on an interface other than loopback, at most one per family: each is dialled by a client
     * on that family's loopback address. Empty skips those pairings.
     */
    protected open fun hostInterfaceAddresses(): List<String> = emptyList()

    /**
     * A wildcard-bound server answers each client from the address that client dialled.
     *
     * Each client is a socket bound to a loopback address, and the connection over it accepts only datagrams whose
     * source (as `recvfrom` reports it) is the address it dialled. Dialing one of this host's interface addresses from
     * loopback is the pairing a server that leaves the reply's source to the kernel gets wrong on Darwin, which answers
     * a local destination from that destination.
     */
    @Test
    fun aWildcardServerAnswersFromTheAddressEachClientDialled() =
        runQuicTest(timeout = 45.seconds) {
            wrapTestBody {
                val interfaces = hostInterfaceAddresses()
                if (interfaces.isEmpty()) {
                    recordSkip(
                        QuicServerTestSuite::class,
                        SkipReason.HostBehaviourDiffers("interface pairings: this platform's suite names no interface address"),
                        SkipGate.HostCannotProvideIt("an interface address beside loopback"),
                    )
                }
                val dials =
                    listOf("127.0.0.1" to "127.0.0.1") +
                        interfaces.mapNotNull { dialled ->
                            val client = if (':' in dialled) "::1" else "127.0.0.1"
                            when (val carried = hostCarries(client, dialled)) {
                                PairProbe.Carried -> client to dialled
                                is PairProbe.NotCarried -> {
                                    recordSkip(
                                        QuicServerTestSuite::class,
                                        SkipReason.HostBehaviourDiffers("$client -> $dialled: ${carried.detail}"),
                                        SkipGate.HostCannotProvideIt("UDP between $client and this host's $dialled"),
                                    )
                                    null
                                }
                            }
                        }
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving = launch { listener.serve { acceptEachStream { replyTagged(this, "reply") } } }
                    try {
                        for ((client, dialled) in dials) {
                            val socket = SourceRecordingChannel(UdpSocket.bind(BindTo.at(IpAddress(client), LocalPort.Ephemeral)))
                            try {
                                val peer = SocketAddress(IpAddress(dialled), Port(listener.port.number))
                                val reply =
                                    connectionScope {
                                        val connection =
                                            connectQuic(
                                                Quiche,
                                                socket,
                                                peer,
                                                Host("localhost"),
                                                TEST_ALPN,
                                                testQuicOptions,
                                                5.seconds.scaled,
                                            ).getOrElse {
                                                throw AssertionError(
                                                    "$client dialled $dialled and got no connection; the server's datagrams arrived " +
                                                        "from ${socket.sources()} ($it)",
                                                )
                                            }
                                        try {
                                            pingOn(connection)
                                        } finally {
                                            connection.abort(QuicAppErrorCode(0))
                                        }
                                    }
                                assertEquals("reply:ping", reply, "$client -> $dialled")
                            } finally {
                                socket.close()
                            }
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** Whether this host carries a plain UDP round trip between a pairing's two addresses. */
    private sealed interface PairProbe {
        data object Carried : PairProbe

        data class NotCarried(
            val detail: String,
        ) : PairProbe
    }

    /**
     * A plain datagram from a socket on [client] to a socket bound to [dialled], and one back, with no QUIC and no
     * wildcard. A host whose own stack drops either leg cannot say anything about the server; one that carries both
     * must also carry the QUIC pairing.
     */
    private suspend fun hostCarries(
        client: String,
        dialled: String,
    ): PairProbe {
        val server = UdpSocket.bind(BindTo.at(IpAddress(dialled), LocalPort.Ephemeral))
        try {
            val sender = UdpSocket.bind(BindTo.at(IpAddress(client), LocalPort.Ephemeral))
            try {
                try {
                    sender.send(
                        SocketAddress(IpAddress(dialled), server.localAddress.port),
                        probePayload(),
                    )
                } catch (e: Exception) {
                    return PairProbe.NotCarried("the send to $dialled failed: $e")
                }
                val request =
                    server.receiveWithin() ?: return PairProbe.NotCarried("a datagram sent to $dialled never arrived there")
                request.payload.freeIfNeeded()
                try {
                    server.send(request.peer, probePayload())
                } catch (e: Exception) {
                    return PairProbe.NotCarried("the reply to ${request.peer.ip} failed: $e")
                }
                val reply =
                    sender.receiveWithin() ?: return PairProbe.NotCarried("the reply from $dialled never arrived at $client")
                reply.payload.freeIfNeeded()
                println("[QuicServerTestSuite] $client -> $dialled: a plain round trip arrives, the reply from ${reply.peer.ip}")
                return PairProbe.Carried
            } finally {
                sender.close()
            }
        } finally {
            server.close()
        }
    }

    private fun probePayload() =
        BufferFactory.deterministic().allocate(4.bytes).also {
            it.writeInt(PROBE_WORD)
            it.resetForRead()
        }

    /** The next datagram, or `null` after two seconds — closing the socket to end the wait. */
    private suspend fun AnyPeerDatagramChannel.receiveWithin(): CopiedDatagram? =
        coroutineScope {
            val pending = async { receiveCopied() }
            val result = withTimeoutOrNull(2.seconds.scaled) { pending.await() }
            if (result == null) {
                close()
                (pending.await() as? CopiedReceive.Received)?.datagram?.payload?.freeIfNeeded()
                null
            } else {
                (result as? CopiedReceive.Received)?.datagram
            }
        }

    /** Passes everything through, remembering the source of each datagram received. */
    private class SourceRecordingChannel(
        private val delegate: AnyPeerDatagramChannel,
    ) : AnyPeerDatagramChannel by delegate {
        private val hosts = AtomicReference<Set<String>>(emptySet())

        fun sources(): Set<String> = hosts.load()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep =
            delegate.receiveStep { datagram ->
                val host = datagram.peer.ip.toString()
                while (true) {
                    val now = hosts.load()
                    if (hosts.compareAndSet(now, now + host)) break
                }
                handler.handle(datagram)
            }
    }

    /**
     * What a peer reads when the remote resets a stream: [ScopedRead.End.PeerReset] with the remote's code, on every
     * backend. [ScopedRead.End.PeerFinished] would mean the peer finished *politely* (a FIN), and reporting that for a
     * RESET_STREAM launders a code-carrying abort into a clean end — the application could not tell a cancelled request
     * from a completed one.
     */
    protected open fun assertResetObservedByPeer(observed: ScopedRead<Int>) {
        val reset = observed.fold({ throw AssertionError("a read after the peer's RESET_STREAM delivered $it bytes") }, { it })
        assertEquals(
            STREAM_RESET_CODE,
            assertIs<ScopedRead.End.PeerReset>(reset, "a peer RESET_STREAM must end the read as PeerReset").code,
            "the peer's RESET_STREAM code must reach the reader",
        )
    }

    /**
     * A client that opens a stream, sends a chunk, then resets it with an application error code must (a) still deliver
     * the pre-reset data to the server and (b) end the server's next read rather than hang: a reset sends a
     * RESET_STREAM, not a graceful FIN. [assertResetObservedByPeer] pins what the peer reads.
     */
    @Test
    fun clientResetStreamIsObservedByServer() =
        runQuicTest {
            wrapTestBody {
                val serverGotData = CompletableDeferred<String>()
                val clientMayReset = CompletableDeferred<Unit>()
                val serverSecondRead = CompletableDeferred<ScopedRead<Int>>()
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                connection.acceptEachStream {
                                    val receive = receiveOf(this)
                                    serverGotData.complete(receive.readText(BOUNDED_READ).fold({ it }, { "no_data:$it" }))
                                    clientMayReset.complete(Unit)
                                    // After the peer's RESET_STREAM the next read must end, not deliver data.
                                    serverSecondRead.complete(receive.seam.read(BOUNDED_READ) { it.remaining() })
                                }
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) { connection ->
                            val (send, _) = connection.open().orFail()
                            assertIs<StreamWrite.Written>(send.writeText("hello"))
                            clientMayReset.await()
                            send.reset(QuicAppErrorCode(STREAM_RESET_CODE.value))
                            // Keep the connection open until the reset is observed, so the RESET_STREAM leaves first.
                            withTimeout(10.seconds) { serverSecondRead.await() }
                        }
                        assertEquals("hello", withTimeout(10.seconds) { serverGotData.await() })
                        assertResetObservedByPeer(withTimeout(10.seconds) { serverSecondRead.await() })
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * A peer stopping ONE stream reaches a write on that stream as [Gone.PeerStopped] with the peer's
     * code — never as the connection's end — and the connection stays usable: a fresh stream still round-trips. A peer
     * cancelling one stream must not tear down a healthy connection.
     */
    @Test
    fun peerStreamResetSurfacesAsStreamErrorAndConnectionStaysUsable() =
        runQuicTest {
            wrapTestBody {
                val serverReadFirst = CompletableDeferred<Unit>()
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val firstStream = AtomicInt(0)
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                connection.acceptEachStream {
                                    val stream = assertIs<QuicStream>(this)
                                    if (firstStream.incrementAndFetch() == 1) {
                                        // First stream: read the priming bytes, then abort both directions.
                                        stream.receive.seam.read(BOUNDED_READ) { it.remaining() }
                                        serverReadFirst.complete(Unit)
                                        stream.receive.stop(QuicAppErrorCode(STREAM_RESET_CODE.value))
                                        stream.send.reset(QuicAppErrorCode(STREAM_RESET_CODE.value))
                                    } else {
                                        // Second stream: prove the connection survived by echoing it.
                                        echoStream(stream)
                                    }
                                }
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) { connection ->
                            val (s1, _) = connection.open().orFail()
                            assertIs<StreamWrite.Written>(s1.writeText("hello"))
                            serverReadFirst.await()

                            // The peer's STOP_SENDING must reach a write here as a STREAM outcome. The delay is the poll
                            // interval of this bounded loop: the write that observes the STOP_SENDING is the awaited
                            // event, and there is nothing else to await.
                            var outcome: StreamWrite = StreamWrite.Written
                            for (attempt in 0 until 50) {
                                outcome = s1.writeText("ping")
                                if (outcome !is StreamWrite.Written) break
                                delay(100)
                            }
                            val stopped =
                                assertIs<Gone.PeerStopped>(
                                    outcome,
                                    "a peer stream stop must be the stream's PeerStopped, not the connection's end",
                                )
                            assertEquals(STREAM_RESET_CODE, stopped.code, "the peer's STOP_SENDING application error code must be surfaced")
                            assertIs<QuicConnectionLife.Open>(connection.life(), "one stream's abort leaves the connection open")

                            // Connection survived: a fresh stream still round-trips.
                            val echoed =
                                connection
                                    .openStream {
                                        assertIs<StreamWrite.Written>(send.writeText("world"))
                                        receive.readExactly("world".length, BOUNDED_READ)
                                    }.orFail()
                            assertEquals("world", echoed)
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * How a peer's connection ended when the remote closed the whole CONNECTION with an application error code (RFC
     * 9000 §19.19, CONNECTION_CLOSE frame type 0x1d): [QuicConnectionEnd.Closed.ByPeer.App] with that code. Which side closed is
     * half the contract: a connection the remote ended must not read as one this side ended.
     */
    protected open fun assertConnectionCloseErrorObservedByPeer(observed: QuicConnectionEnd) {
        assertEquals<QuicConnectionEnd>(
            QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(CONNECTION_CLOSE_APP_CODE)),
            observed,
            "the peer's CONNECTION_CLOSE must round-trip as a typed QuicError attributed to the peer",
        )
    }

    /**
     * When one peer closes the whole connection with an application error, the other peer's connection ends with the
     * typed reason ([assertConnectionCloseErrorObservedByPeer]), and a write on its stream answers that same end — the
     * whole connection is gone, not one stream.
     */
    @Test
    open fun connectionCloseWithErrorIsObservedByPeer() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                // Read the client's priming bytes so the connection is fully live, then close the WHOLE
                                // connection with an application close code.
                                coroutineScope {
                                    val primed = CompletableDeferred<Unit>()
                                    launch {
                                        connection.acceptEachStream {
                                            receiveOf(this).seam.read(BOUNDED_READ) { it.remaining() }
                                            primed.complete(Unit)
                                            // Returning now would stop the stream (STOP_SENDING), an end of its own that comes first.
                                            awaitCancellation()
                                        }
                                    }
                                    primed.await()
                                    connection.abort(QuicAppErrorCode(CONNECTION_CLOSE_APP_CODE))
                                }
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) { connection ->
                            val (send, _) = connection.open().orFail()
                            assertIs<StreamWrite.Written>(send.writeText("hello"))
                            val end = withTimeout(10.seconds) { connection.awaitQuicEnd() }
                            assertConnectionCloseErrorObservedByPeer(end)
                            val write = assertIs<Gone.ConnectionEnded>(send.writeText("ping"))
                            assertEquals(end, write.end, "a write after the peer's close answers the connection's end")
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    // --- Pinned CA trust ---
    // QuicClientOptions.trust's anchors must drive real chain validation on every quiche target. The positive test
    // pins the server's own anchor (with verifyPeer left at its default of true), which only succeeds if the anchor is
    // actually loaded — otherwise verification against an empty trust store rejects the self-signed peer.

    @Test
    fun pinnedCorrectCaAnchorHandshakeAndEchoSucceed() =
        runQuicTest {
            wrapTestBody {
                withEchoListener(localhostTlsConfig()) { port ->
                    // verifyPeer omitted → default true; the pinned anchor must be loaded and the self-signed
                    // localhost chain validated against it.
                    val clientOptions =
                        QuicClientOptions.Default
                            .withIdleTimeout(
                                (IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout,
                            ).withCertificateCheck(
                                CertificateCheck.Required.Default.withRoots(
                                    TrustedRoots.only(localhostCertPem().toReadBuffer()).getOrElse { fail("$it") },
                                ),
                            )
                    val echoed =
                        withConnection("localhost", port, clientOptions, timeout = 10.seconds) { connection ->
                            connection
                                .openStream {
                                    assertIs<StreamWrite.Written>(send.writeText("hello quic!"))
                                    receive.readExactly("hello quic!".length, BOUNDED_READ)
                                }.orFail()
                        }
                    assertEquals("hello quic!", echoed)
                }
            }
        }

    @Test
    fun pinnedWrongCaAnchorRejectsPeer() =
        runQuicTest {
            wrapTestBody {
                withListener(localhostTlsConfig(), testQuicOptions) { listener ->
                    val serving = launch { listener.serve { } }
                    // Pin an unrelated CA that did NOT sign the server cert. Supplying anchors forces verifyPeer on, so
                    // chain validation must reject the peer: the connect answers no connection, and its block never runs.
                    val clientOptions =
                        QuicClientOptions.Default
                            .withIdleTimeout(
                                (IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout,
                            ).withCertificateCheck(
                                CertificateCheck.Required.Default.withRoots(
                                    TrustedRoots.only(unrelatedCaPem().toReadBuffer()).getOrElse { fail("$it") },
                                ),
                            )
                    try {
                        var blockRan = false
                        val connect =
                            connectQuic(Quiche, Dial("localhost", listener.port), TEST_ALPN, clientOptions, within(8.seconds)) {
                                blockRan =
                                    true
                            }
                        assertIs<Untrusted>(
                            connect.failure(),
                            "a server whose chain the pinned anchor does not sign must not connect",
                        )
                        assertTrue(!blockRan, "a refused server is never handed to the caller")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * The HTTP/3 request/response shape: the client finishes its send side (FIN) and then reads the response on the
     * same stream.
     */
    @Test
    fun halfCloseAllowsReadAfterSendFin() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving = launch { listener.serve { acceptEachStream(::replyWithRequest) } }
                    try {
                        val reply =
                            withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) { connection ->
                                connection
                                    .openStream {
                                        assertIs<StreamWrite.Written>(send.writeText("ping", Finish.Yes))
                                        receive.readToEnd(BOUNDED_READ).first
                                    }.orFail()
                            }
                        assertEquals("ping", reply)
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** Reads the request to its end, then replies with it and finishes. */
    private suspend fun replyWithRequest(incoming: QuicIncomingStream) {
        val stream = assertIs<QuicStream>(incoming)
        val (request, end) = stream.receive.readToEnd(BOUNDED_READ)
        assertEquals<ScopedRead.NoData>(ScopedRead.End.PeerFinished, end, "the request ends with the client's FIN")
        stream.send.writeText(request, Finish.Yes)
    }

    /**
     * A reply the transport received before the peer's CONNECTION_CLOSE is still readable after the close: RFC 9000
     * §10.2 ends the connection, not the data the application has not read yet.
     *
     * Same half-close shape as [halfCloseAllowsReadAfterSendFin], with the read deliberately issued only once the
     * client's connection has ended: the server replies, FINs the stream and closes the connection, and the client
     * waits for that end before it reads.
     */
    @Test
    fun halfCloseReplyIsDeliveredAfterPeerConnectionClose() =
        runQuicTest(timeout = 25.seconds) {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                coroutineScope {
                                    val replied = CompletableDeferred<Unit>()
                                    launch {
                                        connection.acceptEachStream {
                                            replyWithRequest(this)
                                            replied.complete(Unit)
                                        }
                                    }
                                    replied.await()
                                    // The CONNECTION_CLOSE reaches the client while its reply is still sitting unread.
                                    connection.close()
                                }
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) { connection ->
                            connection
                                .openStream {
                                    assertIs<StreamWrite.Written>(send.writeText("ping", Finish.Yes))
                                    val end = withTimeout(15.seconds) { connection.awaitQuicEnd() }
                                    assertEquals<QuicConnectionEnd>(
                                        QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(0)),
                                        end,
                                        "the server closed the connection",
                                    )
                                    val (reply, why) = receive.readToEnd(BOUNDED_READ)
                                    assertEquals("ping", reply, "the reply read after the peer's close (it ended: $why)")
                                }.orFail()
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun multipleConnections() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val count = 3
                    val handlersRan = CompletableDeferred<Unit>()
                    val connected = AtomicInt(0)
                    val serving =
                        launch {
                            listener.serve {
                                if (connected.incrementAndFetch() >= count) handlersRan.complete(Unit)
                            }
                        }
                    // Each client holds its connection until every handler ran: a connection that ends in the serve that
                    // completes its handshake is never offered to a handler.
                    val clients =
                        (1..count).map {
                            launch {
                                withConnection("localhost", listener.port.number, testQuicOptions, timeout = 10.seconds) {
                                    withTimeout(10.seconds) { handlersRan.await() }
                                }
                            }
                        }
                    try {
                        withTimeout(10.seconds) { handlersRan.await() }
                    } finally {
                        clients.forEach { it.cancel() }
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun serverCloseIsClean() =
        runQuicTest {
            wrapTestBody {
                // Block exit closes the listener — must not throw or hang.
                withListener(testTlsConfig(), testQuicOptions) { listener -> assertTrue(listener.port.number > 0) }
            }
        }

    /**
     * Ten bind → connect → close cycles back to back. Closing a listener must stop its receive loop before it frees the
     * connections and receive buffers the loop routes into: on Linux/io_uring getting that order wrong routes a packet
     * to a freed connection or lets the kernel finish a receive into a freed buffer, which one cycle catches rarely and
     * ten catch reliably.
     */
    @Test
    fun rapidBindConnectCloseCyclesAreClean() =
        runQuicTest {
            wrapTestBody {
                repeat(10) {
                    withListener(testTlsConfig(), testQuicOptions) { listener ->
                        val handlerRan = CompletableDeferred<Unit>()
                        val serving = launch { listener.serve { handlerRan.complete(Unit) } }
                        try {
                            withConnection("localhost", listener.port.number, testQuicOptions, timeout = 5.seconds) {
                                withTimeout(5.seconds) { handlerRan.await() }
                            }
                        } finally {
                            serving.cancel()
                        }
                    }
                }
            }
        }

    /** A listener with [tls] echoing every stream of every connection, for the length of [block], which gets its port. */
    private suspend fun withEchoListener(
        tls: QuicTlsConfig,
        block: suspend (port: Int) -> Unit,
    ) = withListener(tls, testQuicOptions) { listener ->
        val serving = launch { listener.serve { acceptEachStream(::echoStream) } }
        try {
            block(listener.port.number)
        } finally {
            serving.cancel()
        }
    }

    private companion object {
        /** HTTP/3 REQUEST_CANCELLED, the code the reset tests abort a stream with. */
        val STREAM_RESET_CODE = QuicAppErrorCode(0x10cL)

        /** Application close code the peer-observation test closes the whole connection with. */
        const val CONNECTION_CLOSE_APP_CODE = 0xBEEFL
    }
}

/** Any four bytes: the probe checks only that a datagram arrives, and from where. */
private val PROTO_A = ApplicationProtocol("proto-a")
private val PROTO_B = ApplicationProtocol("proto-b")

private const val PROBE_WORD = 0x50524f42
