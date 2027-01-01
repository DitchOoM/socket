@file:OptIn(InsecureTlsApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Clocks
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.parsePinnedLeafFieldsDer
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the table of server checks does not ask of Node: the path we walk ourselves, whose roots count, and the wait for a verifier. */
class NodeServerCheckTests {
    private val fixtures = NodePathFixtures
    private val required = CertificateCheck.Required.Default
    private val underRoot = required.withRoots(only(fixtures.ROOT))
    private val nobodysTrust = NodeTrust { arrayOf(UNRELATED_ROOT_PEM) }

    // The path

    /** `getPeerCertificate(true)` takes the forged issuer for the real one: its name fits, and it comes first. */
    @Test
    fun aForgedIssuerWithThePinnedKeyIsOnNoPath() =
        serving(fixtures.LEAF + "\n" + fixtures.FORGED_ISSUER_RUN_OUT + "\n" + fixtures.ISSUER, fixtures.LEAF_KEY) { server ->
            assertEquals(HandshakeSeen.Full, dial(server, underRoot), "the control: the chain is good")
            val refused =
                assertFailsWithFailure<TransportFailure.Tls.KeyNotPinned> {
                    dial(server, underRoot.withPins(KeyPins.of(pin(fixtures.FORGED_PIN))))
                }
            assertEquals(listOf(fixtures.LEAF, fixtures.ISSUER, fixtures.ROOT).map { nodeCertificateOf(it).keyPin() }, refused.onThePath)
            val issuer = KeyPins.of(nodeCertificateOf(fixtures.ISSUER).keyPin())
            assertEquals(HandshakeSeen.Full, dial(server, underRoot.withPins(issuer)))
        }

    /** OpenSSL looks at the first valid certificate with the name and gives up on it. Its word for that is a refusal of the chain like any other. */
    @Test
    fun aForgedIssuerInTheRealOnesPlaceIsARefusedChain() =
        serving(fixtures.LEAF + "\n" + fixtures.FORGED_ISSUER + "\n" + fixtures.ISSUER, fixtures.LEAF_KEY) { server ->
            assertEquals(ChainFault.Other, refusal(server, underRoot).verdict.fault)
        }

    @Test
    fun aStepOfThePathNeedsTheSignature() {
        val forged = listOf(fixtures.LEAF, fixtures.FORGED_ISSUER).map(::nodeCertificateOf)
        assertTrue(forged[0].checkIssued(forged[1]), "by the names it is the issuer")
        assertEquals(CheckedPath.None, CheckedPath.of(forged, rootsOf(fixtures.FORGED_ISSUER), whileValid, CertificateUse.Server))
        val real = listOf(fixtures.LEAF, fixtures.ISSUER).map(::nodeCertificateOf)
        assertEquals(
            CheckedPath.None,
            CheckedPath.of(real, rootsOf(fixtures.ROOT), Instant.parse("2130-01-01T00:00:00Z"), CertificateUse.Server),
            "past its time",
        )
        assertEquals(
            listOf("CN=table.test", "CN=path issuer", "CN=path root"),
            pathOf(listOf(fixtures.LEAF, fixtures.STRANGER, fixtures.FORGED_ISSUER, fixtures.ISSUER), rootsOf(fixtures.ROOT)),
        )
    }

    /** A real leaf's owner has its key and can sign with it. That makes it no authority. */
    @Test
    fun aRealLeafIsNoIssuer() {
        val sent = listOf(fixtures.MISISSUED, fixtures.REAL_LEAF).map(::nodeCertificateOf)
        assertTrue(sent[0].checkIssued(sent[1]) && sent[0].isSignedBy(sent[1]), "name and signature are right")
        assertEquals(CheckedPath.None, CheckedPath.of(sent, rootsOf(fixtures.ROOT), whileValid, CertificateUse.Server))
    }

    @Test
    fun aServerIssuedByARealLeafIsRefused() =
        serving(fixtures.MISISSUED + "\n" + fixtures.REAL_LEAF, fixtures.MISISSUED_KEY) { server ->
            val leafs = KeyPins.of(nodeCertificateOf(fixtures.REAL_LEAF).keyPin())
            assertEquals(ChainFault.Other, refusal(server, underRoot.withPins(leafs)).verdict.fault)
        }

    /** What a server sends must not keep this side busy: a chain that is longer than any real one leads nowhere. */
    @Test
    fun thePathIsBounded() {
        var looked = 0
        val endless = List(200) { i -> scripted("$i") { looked++ } }
        assertEquals(CheckedPath.None, CheckedPath.of(endless, rootsOf(fixtures.ROOT), whileValid, CertificateUse.Server))
        assertTrue(looked <= CheckedPath.MOST_SIGNATURES, "$looked signatures were looked at")
    }

    // Whose roots count

    @Test
    fun theSystemsRootsDoNotCountUnderOnly() =
        serving(fixtures.LEAF + "\n" + fixtures.ISSUER, fixtures.LEAF_KEY) { server ->
            val system = NodeTrust { arrayOf(fixtures.ROOT) }
            assertEquals(HandshakeSeen.Full, dial(server, required, system), "the control: the system trusts it")
            val refused = refusal(server, required.withRoots(only(fixtures.STRANGER)), system)
            assertEquals(ChainFault.UntrustedIssuer, refused.verdict.fault)
            assertEquals(TrustStoreUsed.SuppliedAnchors, refused.trustStore)
        }

    @Test
    fun besideTheSystemEitherCounts() =
        serving(fixtures.LEAF + "\n" + fixtures.ISSUER, fixtures.LEAF_KEY) { ofTheSystem ->
            val beside = required.withRoots(TrustedRoots.systemAnd(fixtures.STRANGER.toReadBuffer()).fold({ it }, { fail("$it") }))
            val system = NodeTrust { arrayOf(fixtures.ROOT) }
            val root = KeyPins.of(nodeCertificateOf(fixtures.ROOT).keyPin())
            assertEquals(HandshakeSeen.Full, dial(ofTheSystem, beside.withPins(root), system))
            assertEquals(TrustStoreUsed.SystemAndSupplied, refusal(ofTheSystem, beside).trustStore)
            serving(this, fixtures.STRANGE_LEAF, fixtures.STRANGE_LEAF_KEY) { ofTheApp ->
                assertEquals(HandshakeSeen.Full, dial(ofTheApp, beside, system))
                assertFailsWithFailure<TransportFailure.Tls.KeyNotPinned> { dial(ofTheApp, beside.withPins(root), system) }.let { }
            }
        }

    /** An authority that another one signed is an end of the path when the app says so, as on the other platforms. */
    @Test
    fun anOwnRootNeedNotHaveSignedItself() =
        serving(fixtures.LEAF, fixtures.LEAF_KEY) { server ->
            val issuer = required.withRoots(only(fixtures.ISSUER))
            if (nodeTakesPartialChains) {
                assertEquals(HandshakeSeen.Full, dial(server, issuer.withPins(KeyPins.of(nodeCertificateOf(fixtures.ISSUER).keyPin()))))
            } else {
                assertEquals(ChainFault.UntrustedIssuer, refusal(server, issuer).verdict.fault)
            }
        }

    /** Node takes the authorities in a client's PKCS#12 store for roots of its server. Nobody said that they are. */
    @Test
    fun theAuthoritiesInAClientsStoreAreNoRoots() =
        serving(fixtures.STRANGE_LEAF, fixtures.STRANGE_LEAF_KEY) { server ->
            val store = NodePathFixtures.CLIENT_P12_WITH_THE_STRANGER.fromBase64()
            val identity = TlsIdentity.pkcs12(store, "secret".toCharArray())
            for (check in listOf(required, underRoot)) {
                val refused = refusalOf { dial(server, TlsConfig.Default.withCertificateCheck(check).withClientIdentity(identity)) }
                assertEquals(ChainFault.UntrustedIssuer, refused.verdict.fault)
            }
            assertEquals(0, server.clientCertificatesSeen)
            val stranger = required.withRoots(only(fixtures.STRANGER))
            assertEquals(
                HandshakeSeen.Full,
                dial(server, TlsConfig.Default.withCertificateCheck(stranger).withClientIdentity(identity)),
            )
        }

    /** Without a bundle of the system's Node's own roots count, and there is one way to have it trust what it does not list. */
    @Test
    fun rootsThatNodeDoesNotListAreSaidToBeUnknown() =
        serving(fixtures.LEAF, fixtures.LEAF_KEY) { server ->
            val nodes = NodeTrust { null }
            val env: dynamic = js("process.env")
            val before = env.NODE_OPTIONS
            val pinned = required.withPins(KeyPins.of(pin(fixtures.FORGED_PIN)))
            env.NODE_OPTIONS = "--no-warnings --use-openssl-ca"
            try {
                val refused = assertFailsWithFailure<TlsFault.SystemRootsNotListed> { dial(server, pinned, nodes) }
                assertEquals("--use-openssl-ca", refused.option)
                assertEquals(
                    ChainFault.UntrustedIssuer,
                    refusal(server, required, nodes).verdict.fault,
                    "nothing has to be named for this one",
                )
            } finally {
                if (before == undefined) js("delete process.env.NODE_OPTIONS") else env.NODE_OPTIONS = before
            }
            assertEquals(ChainFault.UntrustedIssuer, refusal(server, pinned, nodes).verdict.fault)
        }

    // Sessions

    @Test
    fun aVerifierIsAskedOnEveryConnection() =
        serving { server ->
            var asked = 0
            val counted =
                ownRoots.withVerifiers(
                    listOf(
                        ServerCertVerifier {
                            asked++
                            ServerCertVerdict.Trusted
                        },
                    ),
                )
            val trust = NodeTrust { null }
            assertEquals(List(3) { HandshakeSeen.Full }, List(3) { dial(server, counted, trust) })
            assertEquals(3, asked)
            assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { dial(server, ownRoots, trust) })
        }

    /** Equal checks made apart share their sessions: own roots are compared by content. */
    @Test
    fun anEqualCheckResumes() =
        serving { server ->
            val trust = NodeTrust { null }
            val checks =
                listOf(
                    { required.withRoots(only(TABLE_AUTHORITY)).withPins(KeyPins.of(good.keyPin())) },
                    { CertificateCheck.PinnedKey.of(KeyPins.of(good.keyPin())) },
                    { CertificateCheck.ShortLivedCertificate.of(good.certificateHash()) },
                )
            for (check in checks) {
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { dial(server, check(), trust) }, "${check()}")
            }
        }

    /** A session is not offered once the certificate that made it has run out: the server shows what it has now, and that is judged. */
    @Test
    fun aShortLivedCertificateThatRanOutIsNotResumed() =
        serving { server ->
            val fields = checkNotNull(parsePinnedLeafFieldsDer(nodeCertificateOf(good.chainPem).der()))
            val calendar = At(fields.notAfter)
            val check = CertificateCheck.ShortLivedCertificate.of(good.certificateHash())
            val trust = NodeTrust { null }

            suspend fun dial(): HandshakeSeen {
                val config = anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check))
                val at = TcpConfig.client(config.transport.withClocks(Clocks(config.clocks.monotonic, calendar)), tls = config.tlsMode)
                return NodeTcpConnection(at, NetworkBinding.DefaultRoute, trust).handshakeAs(TABLE_HOST, server.port)
            }
            // The first one leaves two sessions, and one of them is still there after the second.
            assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { dial() })
            calendar.now = fields.notAfter + 1.seconds
            val refused = assertFailsWithFailure<TransportFailure.Tls.CertificateHashPinning> { dial() }
            assertIs<CertificateHashPinningFailure.NotTemporallyValid>(refused.failure)
        }

    // The app's verifiers

    @Test
    fun aVerifierSeesWhatTheServerSentInItsOrder() =
        serving(LEAF_STRANGER_ISSUER.joinToString("\n"), fixtures.LEAF_KEY) { server ->
            val sent = LEAF_STRANGER_ISSUER
            var shown = emptyList<List<Byte>>()
            var name = ""
            val looks =
                ServerCertVerifier { chain ->
                    name = chain.serverName
                    shown = chain.certificates.map { der -> List(der.remaining()) { der[der.position() + it] } }
                    ServerCertVerdict.Trusted
                }
            assertEquals(HandshakeSeen.Full, dial(server, CertificateCheck.VerifiersOnly.of(looks)))
            assertEquals(TABLE_HOST, name)
            assertContentEquals(sent.map { pem -> nodeCertificateOf(pem).der().let { der -> List(der.remaining()) { der[it] } } }, shown)
        }

    /** The server speaks first and closes: the app learns of it only once the verifier has answered, and then of all of it. */
    @Test
    fun nothingReachesTheAppBeforeTheVerdict() =
        serving(good.chainPem, good.keyPem, greeting = "early") { server ->
            for ((before, accepts) in listOf(true, false).withIndex()) {
                val asked = CompletableDeferred<Unit>()
                val answer = CompletableDeferred<ServerCertVerdict>()
                val slow = slow(asked, answer)
                val client = client(CertificateCheck.VerifiersOnly.of(slow))
                val opened = async { runCatching { client.open(loopbackDialAs(TABLE_HOST, server.port)) } }
                asked.await()
                val peer = server.awaitPeer(count = before + 1)
                val written = CompletableDeferred<Unit>()
                peer.asDynamic().end("last") { written.complete(Unit) }
                written.await()
                // Both ends are in this process: a turn of its loop later the bytes are here.
                repeat(3) { nextTurn() }
                assertTrue(!opened.isCompleted && !client.isOpen, "the connection was handed over before the verdict")
                answer.complete(if (accepts) ServerCertVerdict.Trusted else ServerCertVerdict.Rejected("no"))
                if (accepts) {
                    opened.await().getOrThrow()
                    val read = StringBuilder()
                    while (read.length < "earlylast".length) read.append(client.readString(deadline = 10.seconds))
                    assertEquals("earlylast", read.toString())
                    assertFailsWith<TransportException> { client.readString(deadline = 10.seconds) }.let { }
                } else {
                    val why = assertIs<TransportException>(opened.await().exceptionOrNull()).failure
                    assertIs<TransportFailure.Tls.ServerCertificateRejected>(why)
                    assertFails { client.readString(deadline = 10.seconds) }.let { }
                }
                client.close()
            }
        }

    /** An end that Node told while the verifier was asked is still the end of what the app reads. */
    @Test
    fun aServerThatEndsWithoutAWordWhileAVerifierIsAskedEndsTheReads() =
        serving { server ->
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<ServerCertVerdict>()
            val client = client(CertificateCheck.VerifiersOnly.of(slow(asked, answer)))
            val opened = async { client.open(loopbackDialAs(TABLE_HOST, server.port)) }
            asked.await()
            val ended = CompletableDeferred<Unit>()
            server.awaitPeer().end { ended.complete(Unit) }
            ended.await()
            repeat(3) { nextTurn() }
            answer.complete(ServerCertVerdict.Trusted)
            opened.await()
            val why = assertFailsWith<TransportException> { client.readString(deadline = 10.seconds) }.failure
            assertEquals(TransportFailure.Closed.EndOfStream, why)
            client.close()
        }

    /** A server that resets the connection meanwhile ends the wait at once. */
    @Test
    fun aLostConnectionEndsTheWaitForAVerifier() =
        serving { server ->
            val asked = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            val opened = async { runCatching { dial(server, CertificateCheck.VerifiersOnly.of(waits(asked, told))) } }
            asked.await()
            server.resetNewest()
            val why = assertIs<TransportException>(opened.await().exceptionOrNull()).failure
            assertIs<TransportFailure.Closed>(why, "$why").let { }
            told.await()
        }

    /** Linux tells a few resets in a thousand as an end, and its socket then knows no peer (ENOTCONN). Forced here: the end is told, nobody is there. */
    @Test
    fun aResetToldAsAnEndEndsTheWaitForAVerifier() =
        serving { server ->
            val asked = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            withTheClientsSocket { socket ->
                val opened = async { runCatching { dial(server, CertificateCheck.VerifiersOnly.of(waits(asked, told))) } }
                asked.await()
                socket()[TRANSPORT]._handle.getpeername = { _: dynamic -> -107 }
                socket().emit("end")
                val why = assertIs<TransportException>(opened.await().exceptionOrNull()).failure
                assertIs<TransportFailure.Closed.ConnectionReset>(why, "$why").let { }
            }
            told.await()
        }

    /** A server that has nothing more to say is still there: its end does not end the wait. */
    @Test
    fun aServerThatOnlyFinishedIsStillWaitedFor() =
        serving { server ->
            val ended = CompletableDeferred<Unit>()
            withTheClientsSocket { socket ->
                val verifier =
                    ServerCertVerifier {
                        socket().on("end") { ended.complete(Unit) }
                        server.awaitPeer().end { }
                        ended.await()
                        ServerCertVerdict.Trusted
                    }
                val client = client(CertificateCheck.VerifiersOnly.of(verifier))
                client.open(loopbackDialAs(TABLE_HOST, server.port))
                client.close()
            }
        }

    /** The TLS socket that the client makes while [block] runs. */
    private suspend fun withTheClientsSocket(block: suspend (socket: () -> dynamic) -> Unit) {
        val tls = nodeModule("tls")
        val connect = tls.connect
        var made: dynamic = null
        tls.connect = { options: dynamic ->
            made = connect(options)
            made
        }
        try {
            block { made }
        } finally {
            tls.connect = connect
        }
    }

    /** One that never answers and one that ignores its cancellation: the connect's limit ends the wait for each. */
    @Test
    fun theConnectsLimitEndsTheWaitForAVerifier() =
        serving { server ->
            val over = CompletableDeferred<Unit>()
            val unhelpful =
                listOf(
                    ServerCertVerifier { awaitCancellation() },
                    ServerCertVerifier { withContext(NonCancellable) { over.await() }.let { ServerCertVerdict.Trusted } },
                )
            for (verifier in unhelpful) {
                val bound = 300.milliseconds
                val config = anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(CertificateCheck.VerifiersOnly.of(verifier)))
                val bounded = TcpConfig.client(config.transport.withConnectTimeout(bound), tls = config.tlsMode)
                val refused =
                    assertFailsWithFailure<TransportFailure.Timeout.Connect> {
                        NodeTcpConnection(bounded, NetworkBinding.DefaultRoute, nobodysTrust).handshakeAs(TABLE_HOST, server.port)
                    }
                assertEquals(bound, refused.deadline)
            }
            over.complete(Unit).let { }
        }

    @Test
    fun aCancelEndsTheWaitForAVerifierAndTellsIt() =
        serving { server ->
            val asked = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            val connect = launch { dial(server, CertificateCheck.VerifiersOnly.of(waits(asked, told))) }
            asked.await()
            connect.cancelAndJoin()
            told.await()
        }

    /** A close of the connection that is being opened ends the wait too. */
    @Test
    fun aCloseEndsTheWaitForAVerifier() =
        serving { server ->
            val asked = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            val client = client(CertificateCheck.VerifiersOnly.of(waits(asked, told)))
            val connect = launch { assertFailsWith<TransportException> { client.open(loopbackDialAs(TABLE_HOST, server.port)) }.let { } }
            asked.await()
            client.close()
            connect.join()
            told.await()
        }

    /**
     * What the texts of `TlsConfig.withClientIdentity` say of Node: a verifier that answers without suspending is asked in time, and one that
     * suspends is not. Here the server has seen the certificate before the refusal.
     */
    @Test
    fun onlyAVerifierThatSuspendsIsTooLateForTheClientsCertificate() =
        serving { server ->
            val tls = { check: CertificateCheck -> TlsConfig.Default.withCertificateCheck(check).withClientIdentity(testServerIdentity()) }
            val atOnce = CertificateCheck.VerifiersOnly.of(ServerCertVerifier { ServerCertVerdict.Rejected("no") })
            assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> { dial(server, tls(atOnce)) }.let { }
            val later =
                ServerCertVerifier {
                    server.awaitPeer().let { }
                    ServerCertVerdict.Rejected("no")
                }
            assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> {
                dial(server, tls(CertificateCheck.VerifiersOnly.of(later)))
            }.let { }
            assertEquals(1, server.clientCertificatesSeen, "the one that suspended")
        }

    // Where there are no sockets

    @Test
    fun aPlatformWithoutSocketsSaysSo() =
        runTestNoTimeSkipping {
            withoutNodesVersion {
                val opened = connectTcp(Dial("127.0.0.1", 1), ClientTls.Plaintext) { }.fold({ fail("it opened") }, { it })
                assertEquals(IoFault.NoSockets, assertIs<NotOpened.BadSetup.CallRejected>(opened).fault)
                val bound = bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext) { }.fold({ fail("it is bound") }, { it })
                assertEquals(IoFault.NoSockets, assertIs<NotBound.BadSetup.CallRejected>(bound).fault)
            }
        }

    private suspend fun withoutNodesVersion(block: suspend () -> Unit) {
        val process: dynamic = js("process")
        val before = js("Object").getOwnPropertyDescriptor(process, "versions")
        js("Object.defineProperty(process, 'versions', { value: {}, configurable: true, enumerable: true, writable: false })")
        try {
            block()
        } finally {
            js("Object").defineProperty(process, "versions", before)
        }
    }

    private val whileValid = Instant.parse("2030-01-01T00:00:00Z")
    private val good = TableServer.Good.identity
    private val ownRoots get() = required.withRoots(only(TABLE_AUTHORITY))

    private fun slow(
        asked: CompletableDeferred<Unit>,
        answer: CompletableDeferred<ServerCertVerdict>,
    ) = ServerCertVerifier {
        asked.complete(Unit)
        answer.await()
    }

    private fun waits(
        asked: CompletableDeferred<Unit>,
        told: CompletableDeferred<Unit>,
    ) = ServerCertVerifier {
        asked.complete(Unit)
        try {
            awaitCancellation()
        } finally {
            told.complete(Unit)
        }
    }

    private suspend fun NodeChainServer.awaitPeer(count: Int = 1): Socket {
        while (peers.size < count) nextTurn()
        return peers.last()
    }

    private suspend fun nextTurn() {
        val turned = CompletableDeferred<Unit>()
        nodeModule("timers").setImmediate { turned.complete(Unit) }
        turned.await()
    }

    /** A certificate that every other one issued, by all that is said of it. */
    private fun scripted(
        name: String,
        onVerify: () -> Unit,
    ): NodeCertificate {
        val made: dynamic = js("({ ca: true, validFrom: 'Jan  1 00:00:00 2020 GMT', validTo: 'Jan  1 00:00:00 2120 GMT' })")
        made.fingerprint256 = name
        made.checkIssued = { by: dynamic -> by.scripted == true }
        made.scripted = true
        made.verify = { _: dynamic ->
            onVerify()
            true
        }
        return made.unsafeCast<NodeCertificate>()
    }

    private val nodeTakesPartialChains: Boolean
        get() {
            val (major, minor) = (js("process.versions.node") as String).split('.').map { it.toInt() }
            return major > 22 || (major == 22 && minor >= 9) || (major == 20 && minor >= 18)
        }

    private fun pin(text: String): KeyPin = KeyPin.parse(text).fold({ it }, { fail("$it") })

    private fun only(pem: String): TrustedRoots = TrustedRoots.only(pem.toReadBuffer()).fold({ it }, { fail("$it") })

    private fun rootsOf(pem: String) = NodeRoots(arrayOf(pem), setOf(pem))

    private fun pathOf(
        sent: List<String>,
        roots: NodeRoots,
    ): List<String> =
        assertIs<CheckedPath.Found>(
            CheckedPath.of(sent.map(::nodeCertificateOf), roots, whileValid, CertificateUse.Server),
        ).certificates.map {
            it.subject
        }

    private fun String.fromBase64() = BufferFactory.managed().wrap(Base64.decode(this))

    private class At(
        var now: Instant,
    ) : Clock {
        override fun now(): Instant = now
    }

    private fun client(check: CertificateCheck) =
        NodeTcpConnection(
            anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check)),
            NetworkBinding.DefaultRoute,
            nobodysTrust,
        )

    private suspend fun dial(
        server: NodeChainServer,
        check: CertificateCheck,
        trust: NodeTrust = nobodysTrust,
    ): HandshakeSeen = dial(server, TlsConfig.Default.withCertificateCheck(check), trust)

    private suspend fun dial(
        server: NodeChainServer,
        tls: TlsConfig,
        trust: NodeTrust = nobodysTrust,
    ): HandshakeSeen = NodeTcpConnection(anyNameIsLoopback(tls), NetworkBinding.DefaultRoute, trust).handshakeAs(TABLE_HOST, server.port)

    private suspend fun refusal(
        server: NodeChainServer,
        check: CertificateCheck,
        trust: NodeTrust = nobodysTrust,
    ): PeerCertificateRejection.ChainNotVerified = refusalOf { dial(server, check, trust) }

    private suspend fun refusalOf(connect: suspend () -> Unit): PeerCertificateRejection.ChainNotVerified =
        assertIs(assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> { connect() }.rejection)

    private fun serving(
        chain: String = TableServer.Good.identity.chainPem,
        key: String = TableServer.Good.identity.keyPem,
        greeting: String = "",
        block: suspend CoroutineScope.(NodeChainServer) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) { serving(this, chain, key, greeting, block) }

    private suspend fun serving(
        scope: CoroutineScope,
        chain: String,
        key: String,
        greeting: String = "",
        block: suspend CoroutineScope.(NodeChainServer) -> Unit,
    ) {
        val server = NodeChainServer.start(chain, key, greeting = greeting)
        try {
            scope.block(server)
        } finally {
            server.close()
        }
    }

    private companion object {
        val LEAF_STRANGER_ISSUER = listOf(NodePathFixtures.LEAF, NodePathFixtures.STRANGER, NodePathFixtures.ISSUER)
        val TABLE_AUTHORITY = com.ditchoom.trusttable.TableCertificates.AUTHORITY_PEM
    }
}
