@file:OptIn(InsecureTlsApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.CLIENT_JUDGE_THREADS
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.LeafCert
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.SystemTrust
import com.ditchoom.quic.quiche.TrustTestMaterial
import com.ditchoom.quic.quiche.clientJudgeThreads
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.sched.PoolLife
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SystemTrustFailure
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.ChainRole
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.SystemTrustVerdict
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server on a platform whose trust judges a chain after the handshake (Apple, Android) asks for a client's certificate, and the chain is judged
 * before the application has the connection, a stream, a datagram or a byte of the client's. A real client and server on virtual time; the
 * platform's trust a fake that trusts the certificates it is told of, whatever the host is.
 */
class ClientChainJudgedTests {
    private val server = TlsIdentity.Pem(TrustTestMaterial.NAMED_CERT.toReadBuffer(), TrustTestMaterial.NAMED_KEY.toReadBuffer())
    private val stranger = TlsIdentity.Pem(TrustTestMaterial.OTHER_CERT.toReadBuffer(), TrustTestMaterial.OTHER_KEY.toReadBuffer())

    /** A platform trust that trusts what its own roots and [system] say, and records whom it was asked about. */
    private class FakeSystem(
        private val system: List<String> = emptyList(),
        private val held: CompletableDeferred<Unit>? = null,
        private val throws: Boolean = false,
        /** A judge that blocks its thread, as a trust manager may, until this says so. */
        private val blocks: Blocker? = null,
    ) {
        val asked = ArrayList<ChainRole>()
        val trust =
            SystemTrust.Judge { own, _, role ->
                ChainJudge { _, chain ->
                    asked += role
                    held?.await()
                    if (throws) error("the platform's trust fell over")
                    blocks?.block()
                    val leaf = derOf(chain.first())
                    if ((own + system).any { derOfPem(it).contentEquals(leaf) }) {
                        SystemTrustVerdict.Trusted { emptyList() }
                    } else {
                        SystemTrustVerdict.Untrusted(SystemTrustFailure.RefusedWithoutError)
                    }
                }
            }
    }

    /** A thread that cannot be woken, held until [release]: the test's stand-in for a blocking platform call. */
    private class Blocker {
        @Volatile private var released = false

        fun release() {
            released = true
        }

        fun block() {
            while (!released) Unit
        }
    }

    private fun anchors(pem: String) = TrustedRoots.systemAnd(pem.toReadBuffer()).getOrElse { fail("$it") }

    private fun serving(auth: ClientAuth) = QuicTlsConfig.of(server).withClientAuth(auth)

    private fun inHandshake(pem: String) = ClientAuth.Required(TrustedRoots.only(pem.toReadBuffer()).getOrElse { fail("$it") })

    /** The client checks its server inside TLS, as a client that shows a certificate has to. */
    private val client =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(
                CertificateCheck.Required.Default.withRoots(
                    TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
                ),
            ).withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)

    /** A client's quiche whose config holds [identity]: the options have no word for one beside a check after the handshake. */
    private class Presents(
        private val inner: QuicheApi,
        private val identity: TlsIdentity,
    ) : QuicheApi by inner {
        override fun configNew(version: Int): QuicheConfig =
            inner.configNew(version).also { config -> useIdentity(inner, config, identity, BufferFactory.deterministic()).orRefuse() }
    }

    private fun run(
        auth: ClientAuth,
        system: FakeSystem,
        presents: TlsIdentity?,
        handshakeBound: kotlin.time.Duration = 10.seconds,
        judges: CoroutineDispatcher = Dispatchers.Unconfined,
        serverFactory: BufferFactory = leakedMemory(),
        body: suspend CoroutineScope.(VirtualPair) -> Unit,
    ) = VirtualPair.with(
        client,
        tls = serving(auth),
        start = PairStart.Started,
        serverOptions = { it.withHandshakePolicy(HandshakePolicy.Bounded(handshakeBound)) },
        serverConfig = { ServerConfig(clocks = it, system = system.trust, judges = judges) },
        serverFactory = serverFactory,
        clientApi = { api -> if (presents == null) api else Presents(api, presents) },
        body = body,
    )

    /** The client's own end, once it ended. */
    private fun VirtualPair.clientEnd(): QuicConnectionEnd = assertIs<ConnectionPhase.Closed>(client.connection.state.value).end

    @Test
    fun aClientOfTheServersOwnRootIsAcceptedAfterItsChainWasJudged() {
        val system = FakeSystem()
        run(ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)), system, stranger) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { accepted.isCompleted }
            assertEquals(listOf(ChainRole.Client), system.asked, "the chain was put to the platform, as a client's")
            assertEquals(1000, echoed(pair, 1000))
            assertIs<LeafCert.Copied>(
                assertIs<HandshakeRecord.Settled>(
                    accepted
                        .await()
                        .edge.handshake.value,
                ).leaf,
            )
        }
    }

    @Test
    fun aClientOfASystemRootIsAcceptedThoughTheServerNamedNoneOfThem() {
        val system = FakeSystem(system = listOf(TrustTestMaterial.OTHER_CERT))
        run(ClientAuth.Required(anchors(TrustTestMaterial.NAMED_CERT)), system, stranger) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { accepted.isCompleted }
            assertEquals(1000, echoed(pair, 1000))
        }
    }

    @Test
    fun anUnknownClientIsRefusedAndNoHandlerSeesIt() {
        val system = FakeSystem()
        run(ClientAuth.Required(anchors(TrustTestMaterial.NAMED_CERT)), system, stranger) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            pair.runFor(1.seconds)
            assertFalse(accepted.isCompleted, "a refused client is handed to nobody")
            assertEquals(TlsAlert.UnknownCa, assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(pair.clientEnd()).alert)
        }
    }

    /** What a client is told does not depend on who judged its chain: BoringSSL in the handshake, or the platform after it. */
    @Test
    fun aClientIsToldAsTheHandshakeToldItWhenTheJudgeRefusesIt() {
        var inTheHandshake: QuicConnectionEnd? = null
        run(inHandshake(TrustTestMaterial.NAMED_CERT), FakeSystem(), stranger) { pair ->
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            inTheHandshake = pair.clientEnd()
        }
        var judged: QuicConnectionEnd? = null
        run(ClientAuth.Required(anchors(TrustTestMaterial.NAMED_CERT)), FakeSystem(), stranger) { pair ->
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            judged = pair.clientEnd()
        }
        assertEquals(inTheHandshake, judged)
        assertEquals(TlsAlert.UnknownCa, assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(judged).alert)
    }

    @Test
    fun nothingOfTheClientReachesTheApplicationBeforeTheVerdict() {
        val verdict = CompletableDeferred<Unit>()
        val system = FakeSystem(held = verdict)
        run(ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)), system, stranger) { pair ->
            val accepted = serveEchoes(pair)
            // The client is established and sends what it likes: a stream with a request in it.
            pair.runUntil { pair.client.connection.state.value is ConnectionPhase.Established }
            val request = launch { pair.requestOnce(1000) }
            pair.runFor(2.seconds)
            assertEquals(listOf(ChainRole.Client), system.asked, "the judge was asked, and has not answered")
            assertFalse(accepted.isCompleted, "no connection, so no handler, before the verdict")
            verdict.complete(Unit)
            pair.runUntil { accepted.isCompleted }
            pair.runUntil { request.isCompleted }
        }
    }

    @Test
    fun aJudgeThatNeverAnswersRefusesByTheHandshakesLimit() {
        val system = FakeSystem(held = CompletableDeferred())
        run(ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)), system, stranger, handshakeBound = 3.seconds) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertFalse(accepted.isCompleted, "a client whose chain was never judged is handed to nobody")
        }
    }

    /** A judge that throws has not trusted the chain: the client is refused at once, and the throw is nobody else's. */
    @Test
    fun aJudgeThatThrowsRefusesTheClientWithBadCertificate() {
        run(
            ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)),
            FakeSystem(throws = true),
            stranger,
            handshakeBound = 60.seconds,
        ) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertFalse(accepted.isCompleted)
            assertEquals(TlsAlert.BadCertificate, assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(pair.clientEnd()).alert)
        }
    }

    /** A judge that blocks its thread is no judge that answers: the limit refuses the client whatever the thread does. */
    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    @Test
    fun aJudgeThatBlocksItsThreadIsRefusedByTheHandshakesLimit() {
        val blocker = Blocker()
        val thread = newSingleThreadContext("blocked-judge")
        try {
            run(
                ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)),
                FakeSystem(blocks = blocker),
                stranger,
                3.seconds,
                thread,
            ) { pair ->
                val accepted = serveEchoes(pair)
                pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
                assertFalse(accepted.isCompleted, "a client whose chain was never judged is handed to nobody")
            }
        } finally {
            blocker.release()
            thread.close()
        }
    }

    /** The judges of clients' chains are a few: the ones past them wait for a thread, and the handshake's limit is what ends their wait. */
    @Test
    fun onlyAFewJudgesOfClientsRunAtOnce() {
        val blocker = Blocker()
        val started = Channel<Int>(Channel.UNLIMITED)
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            recordedBlocking {
                for (n in 1..CLIENT_JUDGE_THREADS + 4) {
                    scope.launch(clientJudgeThreads) {
                        started.trySend(n)
                        blocker.block()
                    }
                }
                repeat(CLIENT_JUDGE_THREADS) { started.receive() }
                // The judge past the last thread cannot start while they are held; a wider lane would start it at once. Real time, on the red path only.
                val past = withContext(Dispatchers.Default) { withTimeoutOrNull(300.milliseconds) { started.receive() } }
                assertEquals(null, past, "the judge past the last thread has not started: every thread is held")
            }
        } finally {
            blocker.release()
            scope.cancel()
        }
    }

    @Test
    fun anOptionalServerLetsAClientWithoutACertificateIn() {
        val system = FakeSystem()
        run(ClientAuth.Optional(anchors(TrustTestMaterial.OTHER_CERT)), system, null) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { accepted.isCompleted }
            assertEquals(emptyList(), system.asked, "there was no chain to judge")
            assertEquals(1000, echoed(pair, 1000))
            assertIs<LeafCert.NotPresented>(
                assertIs<HandshakeRecord.Settled>(
                    accepted
                        .await()
                        .edge.handshake.value,
                ).leaf,
            )
        }
    }

    @Test
    fun anOptionalServerRefusesAClientWhoseCertificateIsBad() {
        val system = FakeSystem()
        run(ClientAuth.Optional(anchors(TrustTestMaterial.NAMED_CERT)), system, stranger) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertFalse(accepted.isCompleted)
            assertEquals(TlsAlert.UnknownCa, assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(pair.clientEnd()).alert)
        }
    }

    /**
     * The chain is copied out of native memory before the judge's dispatcher has the block, so a connection that ends while the block waits
     * for a thread frees a chain nothing reads any more. The dispatcher holds the block; the memory tells, in order, what it was asked.
     */
    @Test
    fun aClientsChainIsCopiedBeforeItsJudgesThreadHasTheBlock() {
        val events = ArrayList<String>()
        val judges = HeldJudges(events)
        val memory = WatchedChain(leakedMemory(), derOfPem(TrustTestMaterial.OTHER_CERT).size, events)
        val system = FakeSystem()
        run(ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)), system, stranger, judges = judges, serverFactory = memory) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { judges.waiting() > 0 }
            // One read at the handshake's completion (the leaf a peer's handle keeps), one for the judge's own copy: both before the block is handed on.
            assertEquals(
                listOf("read", "read", "dispatched"),
                events,
                "the judge's copy is made before its dispatcher is asked for a thread",
            )
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { "free" in events }
            judges.runHeld()
            assertEquals(listOf("read", "read", "dispatched", "free"), events, "nothing of the chain is read after it was let go")
            assertEquals(emptyList(), system.asked, "the block of a connection that ended is not a judge's work")
            assertFalse(accepted.isCompleted)
        }
    }

    /** A client that passed is handed to the application by the loop: the judge's own thread, answering between two passes, offers it nothing. */
    @Test
    fun aClientThatPassedIsHandedOverOnTheLoopsNextPass() {
        val judges = HeldJudges(ArrayList())
        run(ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)), FakeSystem(), stranger, judges = judges) { pair ->
            pair.runUntil { judges.waiting() > 0 }
            judges.runHeld()
            // The offer enters the handlers' pool; only the loop's own step does that, so the pool is not entered while the loop has not turned.
            assertIs<PoolLife.Unstarted>(pair.server.handlers.life(), "the judge's thread offers no connection: the loop has not turned")
            assertEquals(0, pair.server.waiting)
            pair.runUntil { pair.server.waiting == 1 }
        }
    }

    /** The connection ends while its judge is asked: nobody is offered it, and the chain it kept is let go once. */
    @Test
    fun aConnectionThatEndsWhileItsJudgeIsAskedIsOfferedToNobody() {
        val events = ArrayList<String>()
        val judges = HeldJudges(events)
        val memory = WatchedChain(leakedMemory(), derOfPem(TrustTestMaterial.OTHER_CERT).size, events)
        val system = FakeSystem(held = CompletableDeferred())
        run(ClientAuth.Required(anchors(TrustTestMaterial.OTHER_CERT)), system, stranger, judges = judges, serverFactory = memory) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { judges.waiting() > 0 }
            judges.runHeld()
            assertEquals(listOf(ChainRole.Client), system.asked, "the judge was asked and has not answered")
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { "free" in events }
            // The wait for the judge is cancelled; what it held goes back.
            judges.runHeld()
            pair.runFor(1.seconds)
            assertEquals(0, pair.server.waiting, "a connection that ended is offered to nobody")
            assertFalse(accepted.isCompleted)
            assertEquals(1, events.count { it == "free" }, "the chain is let go once")
            assertEquals(0, judges.waiting())
        }
    }

    @Test
    fun aServerThatAsksAfterTheHandshakeGivesNoTicket() {
        val system = FakeSystem()
        run(ClientAuth.Optional(anchors(TrustTestMaterial.OTHER_CERT)), system, stranger) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { accepted.isCompleted }
            pair.runFor(2.seconds)
            assertEquals(
                com.ditchoom.quic.session.QuicSessionTicketState.NotIssued,
                pair.client.connection.edge.ticket.value,
                "a session that resumed would carry an identity nothing judged",
            )
        }
    }
}

/** One request answered, the pair driven meanwhile. */
private suspend fun CoroutineScope.echoed(
    pair: VirtualPair,
    size: Int,
): Int {
    val got = async { pair.requestOnce(size) }
    pair.runUntil { got.isCompleted }
    return got.await()
}

private fun derOfPem(pem: String): ByteArray =
    Base64.Mime.decode(pem.substringAfter("-----BEGIN CERTIFICATE-----").substringBefore("-----END CERTIFICATE-----"))

private fun derOf(certificate: ReadBuffer): ByteArray = certificate.slice().readByteArray(certificate.remaining())

/** A dispatcher that keeps what it is given until [runHeld], where the test is, so a judge's thread is a moment the test chooses. */
private class HeldJudges(
    private val events: MutableList<String>,
) : CoroutineDispatcher() {
    private val held = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        events += "dispatched"
        held.addLast(block)
    }

    fun waiting(): Int = held.size

    fun runHeld() {
        while (held.isNotEmpty()) held.removeFirst().run()
    }
}

/** Memory whose buffers of [certificateBytes] (the chain's certificates) tell [events] when they are read and when they are freed. */
private class WatchedChain(
    private val inner: BufferFactory,
    private val certificateBytes: Int,
    private val events: MutableList<String>,
) : BufferFactory by inner {
    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val buffer = inner.allocate(size, byteOrder)
        return if (size.toIntClamped() == certificateBytes) WatchedBuffer(buffer, events) else buffer
    }
}

@OptIn(InternalBufferApi::class)
private class WatchedBuffer(
    private val inner: PlatformBuffer,
    private val events: MutableList<String>,
) : PlatformBuffer by inner,
    NativeMemoryAccess,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    private var freed = false

    override val nativeAddress: Long get() = inner.nativeMemoryAccess!!.nativeAddress
    override val nativeSize: Long get() = inner.nativeMemoryAccess!!.nativeSize

    // A copy of the bytes takes a view of them first: this is where the memory is read.
    override fun slice(byteOrder: ByteOrder): PlatformBuffer {
        events += "read"
        return inner.slice(byteOrder)
    }

    override fun freeNativeMemory() {
        if (!freed) {
            freed = true
            events += "free"
            inner.freeNativeMemory()
        }
    }
}
