package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCandidateLoss
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicPeerLeaf
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The public entry points on the core: a raced connect, a listener's accept and its handlers, refusals as values, the
 * stream limits [IncomingStreams] advertises, the application's abort codes on the wire, the block's end cutting its
 * plain-form streams, and the peer's leaf certificate in the handshake facts.
 */
class CoreEntryTests {
    @Test
    fun aConnectToTheListenerIsEchoedByItsHandler() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val serving = launch { listener.serve { acceptEachStream(::echo) } }
                val connected = assertIs<QuicConnect.Connected<QuicConnection>>(connect(listener.port.number, clientOptions))
                assertEquals(QuicCandidateRace.Unopposed(local(listener.port.number)), connected.race)
                val client = connected.value
                assertEquals(ApplicationProtocol("test"), client.handshake.applicationProtocol)
                val reply =
                    client
                        .openStream {
                            assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(payload()), SendEnd.Finish))
                            collect(receive)
                        }.orFail()
                assertContentEquals(payload(), reply)
                client.abort(QuicAppErrorCode(0))
                serving.cancel()
            }
        }

    @Test
    fun aDeadFirstCandidateCostsOneAttemptAndTheLiveOneWins() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                // A bound socket nothing reads: it takes every datagram and answers none, on every host whatever its routes.
                val silent = UdpSocket.bind(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral))
                try {
                    val dead = local(silent.localAddress.port.number)
                    val live = local(listener.port.number)
                    val connected =
                        connectQuicOnCore(
                            candidatesDial(listOf(dead, live), "localhost"),
                            clientOptions,
                            TransportConfig.Default.leaked(),
                            30.seconds,
                        )
                    val race = assertIs<QuicCandidateRace.Raced>(assertIs<QuicConnect.Connected<QuicConnection>>(connected).race)
                    assertEquals(live, race.winner, "the silent candidate never answers; lost: ${race.lost}")
                    assertEquals(listOf(dead), race.lost.map { it.endpoint })
                    // Still handshaking when the live one won: it cost one attempt, not the budget (which would end it as HandshakeFailed).
                    assertIs<QuicCandidateLoss.Abandoned>(race.lost.single(), "lost: ${race.lost}")
                    connected.value.abort(QuicAppErrorCode(0))
                } finally {
                    silent.close()
                }
            }
        }

    @Test
    fun theListenerAcceptsEachConnectionInItsPublicShape() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val client = connect(listener.port.number, clientOptions).getOrElse { throw AssertionError("refused: $it") }
                val accepted = assertIs<QuicAccept.Accepted<*>>(withTimeout(WAIT) { listener.accept(Deadline.UntilClosed) })
                val server = accepted.connection
                assertEquals(ApplicationProtocol("test"), server.handshake.applicationProtocol)
                assertIs<QuicPeerLeaf.NotPresented>(server.handshake.peerLeaf, "a client presents no certificate")
                val got = CompletableDeferred<ByteArray>()
                launch { server.acceptEachStream { got.complete(collect(receiveOf(this))) } }
                client.openSendStream { seam.write(bytes(payload()), SendEnd.Finish) }.orFail()
                assertContentEquals(payload(), withTimeout(WAIT) { got.await() })
                client.abort(QuicAppErrorCode(0))
                server.abort(QuicAppErrorCode(0))
            }
            assertIs<QuicAccept.StoppedAccepting>(acceptAfterClose(), "a closed listener accepts nothing")
            Unit
        }

    @Test
    fun anOptionTheCoreCannotHonourIsRefusedAsAValueBeforeAnythingOpens() =
        recordedBlocking {
            // Refused on every runtime: a standby link is held only by a connection that moves on its own.
            val held = clientOptions.withStandbyLink(StandbyLink.KeepReady).withMigration(ClientMigration.Never)
            var ran = 0
            val connect =
                connectQuicOnCore(
                    candidatesDial(listOf(local(1)), "localhost"),
                    held,
                    TransportConfig.Default.leaked(),
                    WAIT,
                ) { ran++ }
            assertEquals<QuicRefusal>(QuicRefusal.Platform.StandbyLinkNotHeld, assertIs<QuicConnect.Refused>(connect).refusal)
            assertEquals(0, ran, "the block of a refused connect does not run")
            // A server must name the authorities it trusts for client certificates.
            val insisting = platformTlsConfig().withClientAuth(ClientAuth.Required(ClientTrust.System))
            val serve =
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    insisting,
                    serverOptions.forServer(),
                    memory = leakedMemory(),
                ) { ran++ }
            assertEquals<QuicRefusal>(QuicRefusal.Option.ClientAuth.SystemTrustNotUsed, assertIs<QuicServe.Refused>(serve).refusal)
            assertEquals(0, ran)
        }

    @Test
    fun aClientThatRefusesStreamsAdvertisesZeroAndOneThatAcceptsTakesThem() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val opens = CompletableDeferred<List<StreamNotOpened>>()
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            val both = server.open(Deadline.Within(300.milliseconds)).fold({ null }, { it })
                            val send = server.openUni(Deadline.Within(300.milliseconds)).fold({ null }, { it })
                            opens.complete(listOfNotNull(both, send))
                        }
                    }
                val refusing = connect(listener.port.number, clientOptions).getOrElse { throw AssertionError("refused: $it") }
                assertEquals<List<StreamNotOpened>>(
                    listOf(StreamNotOpened.DeadlinePassed, StreamNotOpened.DeadlinePassed),
                    withTimeout(WAIT) { opens.await() },
                    "a client's default refuses both kinds: the server can open none",
                )
                refusing.abort(QuicAppErrorCode(0))
                serving.cancel()
            }
            serving(serverOptions.forServer()) { listener ->
                val opened = CompletableDeferred<StreamWrite>()
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            opened.complete(
                                server
                                    .openSendStream {
                                        seam.write(
                                            bytes(payload()),
                                            SendEnd.Finish,
                                        )
                                    }.getOrElse { throw AssertionError("$it") },
                            )
                        }
                    }
                val accepting = clientOptions.withIncomingStreams(IncomingStreams.Accept())
                val client = connect(listener.port.number, accepting).getOrElse { throw AssertionError("refused: $it") }
                val got = CompletableDeferred<ByteArray>()
                launch { client.acceptEachStream { got.complete(collect(receiveOf(this))) } }
                assertIs<StreamWrite.Written>(withTimeout(WAIT) { opened.await() })
                assertContentEquals(payload(), withTimeout(WAIT) { got.await() })
                client.abort(QuicAppErrorCode(0))
                serving.cancel()
            }
        }

    @Test
    fun theApplicationsWriteCutCodeReachesThePeerWhenAWriteStopsPartWay() =
        recordedBlocking {
            val narrow = serverOptions.withFlowControl(FlowControl.Default.withInitialMaxStreamDataBidiRemote(WINDOW.toLong().bytes))
            serving(narrow.forServer()) { listener ->
                val release = CompletableDeferred<Unit>()
                val why = CompletableDeferred<ScopedRead.NoData>()
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            server.acceptEachStream {
                                release.await()
                                why.complete(receiveOf(this).seam.readEach { })
                            }
                        }
                    }
                val codes = QuicAbortCodes.Default.withWriteCut(QuicAppErrorCode(CUT_CODE))
                val client = connect(listener.port.number, clientOptions.withAbortCodes(codes)).getOrElse { throw AssertionError("$it") }
                val (send, _) = client.open().orFail()
                val cut = send.seam.writeAndFree(bytes(ByteArray(WINDOW * 4)), SendEnd.Finish, Deadline.Within(300.milliseconds))
                assertIs<Gone.DeadlinePassed>(cut, "the peer's window holds a quarter of the bytes")
                release.complete(Unit)
                val reset = assertIs<ScopedRead.End.PeerReset>(withTimeout(WAIT) { why.await() })
                assertEquals(QuicAppErrorCode(CUT_CODE), reset.code)
                client.abort(QuicAppErrorCode(0))
                serving.cancel()
            }
        }

    /**
     * What holds over a real socket whichever datagram the network hands the server first, the block's reset or the close
     * behind it (UDP orders neither; once a loopback pair of them arrived swapped): the finished stream ends as it was
     * finished, and the open one never reports a clean finish. That the reset is sent, and what each order gives the open
     * stream's reader, is [CloseOvertakesResetVirtualTests], where the link's order is the test's.
     */
    @Test
    fun theBlocksEndLeavesFinishedStreamsAloneWhicheverOfItsResetAndCloseTheServerMeetsFirst() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val ends = Channel<ScopedRead.NoData>(Channel.UNLIMITED)
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            server.acceptEachStream { ends.trySend(receiveOf(this).seam.readEach { }) }
                        }
                    }
                val codes = QuicAbortCodes.Default.withWriteCut(QuicAppErrorCode(CUT_CODE))
                val ran =
                    connectQuicOnCore(
                        candidatesDial(listOf(local(listener.port.number)), "localhost"),
                        clientOptions.withAbortCodes(codes),
                        TransportConfig.Default.leaked(),
                        WAIT,
                    ) { client ->
                        val (open, _) = client.open().orFail()
                        assertIs<StreamWrite.Written>(open.seam.writeAndFree(bytes(payload())))
                        val (finished, _) = client.open().orFail()
                        assertIs<StreamWrite.Written>(finished.seam.writeAndFree(bytes(payload()), SendEnd.Finish))
                        "returned"
                    }
                assertEquals("returned", assertIs<QuicConnect.Connected<String>>(ran).value)
                val seen = withTimeout(WAIT) { List(2) { ends.receive() } }
                assertEquals(1, seen.count { it == ScopedRead.End.PeerFinished }, "the finished stream ends as it was finished: $seen")
                assertEquals(1, seen.count { it != ScopedRead.End.PeerFinished }, "the open stream ends some other way: $seen")
                serving.cancel()
            }
        }

    @Test
    fun aStreamFinishedBeforeAGracefulCloseIsReadToItsFinAfterTheClose() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val ends = Channel<String>(Channel.UNLIMITED)
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            server.acceptEachStream {
                                // The reader starts only once the client's close ended the connection.
                                server.awaitEnd()
                                var bytes = 0
                                val end = receiveOf(this).seam.readEach { bytes += it.remaining() }
                                ends.send("$bytes $end")
                            }
                        }
                    }
                repeat(ROUNDS) {
                    val ran =
                        connectQuicOnCore(
                            candidatesDial(listOf(local(listener.port.number)), "localhost"),
                            clientOptions,
                            TransportConfig.Default.leaked(),
                            WAIT,
                        ) { client ->
                            val (open, _) = client.open().orFail()
                            assertIs<StreamWrite.Written>(open.seam.writeAndFree(bytes(payload())))
                            val (finished, _) = client.open().orFail()
                            assertIs<StreamWrite.Written>(finished.seam.writeAndFree(bytes(payload()), SendEnd.Finish))
                        }
                    assertIs<QuicConnect.Connected<Unit>>(ran)
                    val seen = withTimeout(WAIT) { List(2) { ends.receive() } }
                    assertTrue("${payload().size} ${ScopedRead.End.PeerFinished}" in seen, "round $it: $seen")
                }
                serving.cancel()
            }
        }

    @Test
    fun theHandshakeFactsCarryTheSha256OfTheServersLeaf() =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(realClock, served, onConnection = { }) { port ->
                    val client =
                        connectCore(
                            realClock,
                            port,
                            options =
                                coreTestOptions.withCertificateCheck(
                                    QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(served.hash)),
                                ),
                            loops = realClock.loops,
                        )
                    val leaf =
                        assertIs<QuicPeerLeaf.Presented>(
                            client.connection
                                .public()
                                .handshake.peerLeaf,
                        )
                    assertEquals(served.hash, leaf.sha256)
                    client.connection.close(com.ditchoom.quic.QuicError.NoError)
                }
            }
            mint().use { served ->
                withMintedCoreServer(realClock, served, onConnection = { }) { port ->
                    // Read from quiche when nothing checks the chain after the handshake.
                    val client = connectCore(realClock, port, loops = realClock.loops)
                    val leaf =
                        assertIs<QuicPeerLeaf.Presented>(
                            client.connection
                                .public()
                                .handshake.peerLeaf,
                        )
                    assertEquals(served.hash, leaf.sha256)
                    client.connection.close(com.ditchoom.quic.QuicError.NoError)
                }
            }
        }

    @Test
    fun theDatagramDoorSendsOnlyWhenDatagramsWereNegotiated() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val client = connect(listener.port.number, clientOptions).getOrElse { throw AssertionError("$it") }
                assertSame(DatagramNegotiation.NotNegotiated, client.datagrams)
                client.abort(QuicAppErrorCode(0))
            }
            val withDatagrams = serverOptions.withDatagrams(DatagramSupport.Enabled())
            serving(withDatagrams.forServer()) { listener ->
                val client =
                    connect(
                        listener.port.number,
                        clientOptions.withDatagrams(DatagramSupport.Enabled()),
                    ).getOrElse { throw AssertionError("$it") }
                // Accepted before the client leaves: a connection that ended with nothing to read is handed to nobody, and a datagram
                // `Sent` is only queued, so the client's immediate close right after it may go out without the datagram.
                val accepted = assertIs<QuicAccept.Accepted<*>>(withTimeout(WAIT) { listener.accept(Deadline.UntilClosed) })
                assertSame(DatagramSend.Sent, client.datagrams.negotiated().send(bytes(payload(16))))
                client.abort(QuicAppErrorCode(0))
                accepted.connection.abort(QuicAppErrorCode(0))
            }
        }

    @Test
    fun aHandshakeThePeerRefusesIsAFailedValueWithTheEnd() =
        recordedBlocking {
            serving(serverOptions.withApplicationProtocols(listOf(ApplicationProtocol("other"))).forServer()) { listener ->
                val failed = assertIs<QuicConnect.Failed>(connect(listener.port.number, clientOptions))
                val end = assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(failed.end, "the server refused the protocol: ${failed.end}")
                assertEquals<QuicError>(QuicError.CryptoError(ALERT_NO_APPLICATION_PROTOCOL), end.error)
            }
            mint().use { pinned ->
                mint().use { served ->
                    withMintedCoreServer(realClock, served, onConnection = { }) { port ->
                        val failed =
                            assertIs<QuicConnect.Failed>(
                                connect(
                                    port,
                                    clientOptions.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(pinned.hash))),
                                ),
                            )
                        val refused = assertIs<QuicConnectionEnd.Refused.Certificate.Theirs>(failed.end, "the check refused the server")
                        assertIs<CertificateHashPinningFailure.HashMismatch>(
                            assertIs<TrustFailure.Pin>(refused.refusal).failure,
                        )
                        assertEquals<QuicError>(
                            QuicError.CryptoError(ALERT_BAD_CERTIFICATE),
                            refused.quicError,
                        )
                    }
                }
            }
        }

    @Test
    fun aListenerWhosePortIsTakenIsAFailedValue() =
        recordedBlocking {
            serving(serverOptions.forServer()) { listener ->
                val taken =
                    serveQuicOnCore(
                        BindTo.at(IpAddress(LOOPBACK), LocalPort.At(Port(listener.port.number))),
                        platformTlsConfig(),
                        serverOptions.forServer(),
                        memory = leakedMemory(),
                    )
                val failed = assertIs<QuicServe.Failed>(taken)
                assertIs<QuicSocketFault.OpenRefused>(failed.fault)
            }
        }

    @Test
    fun aListenerOnTheDualStackWildcardIsReachedOverBothFamilies() =
        recordedBlocking {
            val served =
                serveQuicOnCore(
                    BindTo.at(IpAddress("::"), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    serverOptions.forServer(),
                    memory = leakedMemory(),
                ) { listener ->
                    val serving = launch { listener.serve { acceptEachStream(::echo) } }
                    for (address in listOf(IpAddress(LOOPBACK), IpAddress("::1"))) {
                        val endpoint = SocketAddress(address, Port(listener.port.number))
                        val client =
                            connectQuicOnCore(
                                candidatesDial(listOf(endpoint), "localhost"),
                                clientOptions,
                                TransportConfig.Default.leaked(),
                                WAIT,
                            ).getOrElse { throw AssertionError("$address did not reach the dual-stack listener: $it") }
                        val reply =
                            client
                                .openStream {
                                    send.seam.writeAndFree(bytes(payload()), SendEnd.Finish)
                                    collect(receive)
                                }.orFail()
                        assertContentEquals(payload(), reply, "echoed over $address")
                        client.abort(QuicAppErrorCode(0))
                    }
                    serving.cancel()
                }
            assertIs<QuicServe.Serving<Unit>>(served)
            Unit
        }

    private var lastListener: QuicListener<QuicConnection>? = null

    private suspend fun acceptAfterClose(): QuicAccept<QuicConnection> = checkNotNull(lastListener).accept(Deadline.UntilClosed)

    private suspend fun serving(
        options: QuicServerOptions,
        block: suspend (QuicListener<QuicConnection>) -> Unit,
    ) {
        val served =
            serveQuicOnCore(
                BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                platformTlsConfig(),
                options,
                memory = leakedMemory(),
            ) { listener ->
                lastListener = listener
                block(listener)
            }
        assertIs<QuicServe.Serving<Unit>>(served)
    }

    private suspend fun connect(
        port: Int,
        options: QuicClientOptions,
    ): QuicConnect<QuicConnection> =
        connectQuicOnCore(candidatesDial(listOf(local(port)), "localhost"), options, TransportConfig.Default.leaked(), WAIT)

    private fun local(port: Int) = SocketAddress(IpAddress(LOOPBACK), Port(port))

    private fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    private fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
        when (incoming) {
            is QuicStream -> incoming.receive
            is QuicReceiveStream -> incoming
        }

    private suspend fun echo(incoming: QuicIncomingStream) {
        when (incoming) {
            is QuicStream -> incoming.receive.seam.readEach { incoming.send.seam.write(it) }
            is QuicReceiveStream -> incoming.seam.readEach { }
        }
    }

    private suspend fun collect(receive: QuicReceiveStream): ByteArray {
        val got = ReceivedBytes(PAYLOAD)
        assertEquals<ScopedRead.NoData>(ScopedRead.End.PeerFinished, withTimeout(WAIT) { receive.seam.readEach { got.add(it) } })
        return got.toByteArray()
    }

    private fun bytes(content: ByteArray): ReadBuffer =
        BufferFactory.deterministic().allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    private fun payload(size: Int = PAYLOAD) = ByteArray(size) { it.toByte() }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PAYLOAD = 5_000
        const val WINDOW = 4_096
        const val CUT_CODE = 0x99L
        const val BROKEN_CODE = 0x5BL
        const val ROUNDS = 20
        const val ALERT_NO_APPLICATION_PROTOCOL = 120
        const val ALERT_BAD_CERTIFICATE = 42
        val WAIT = 10.seconds
        val clientOptions =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
        val serverOptions = clientOptions
    }
}
