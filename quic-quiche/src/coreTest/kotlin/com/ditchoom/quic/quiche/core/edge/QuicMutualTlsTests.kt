@file:OptIn(ExperimentalIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class, com.ditchoom.transport.InsecureTlsApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.SHA256_DIGEST_BYTES
import com.ditchoom.buffer.crypto.Sha256Digest
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.EarlyData
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicErrorCode
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicPeerLeaf
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRejected
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.SystemTrust
import com.ditchoom.quic.quiche.core.testing.testCertBytes
import com.ditchoom.quic.quiche.systemTrust
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OptionRefused
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TlsLoss
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.publicKeysIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** An authority of the build's test certificates that is also the identity of one side: [stem]`.crt` and its key. */
internal class TestIdentity(
    stem: String,
) {
    val pem = testCertBytes("$stem.crt").decodeToString()
    private val key = BufferFactory.Default.wrap(testCertBytes("$stem.key"))
    val credentials = assertIs<TlsIdentity.Pem>(TlsIdentity.pem(pem.toReadBuffer(), key))
    val anchors = TrustedRoots.only(pem.toReadBuffer()).getOrElse { fail("$it") }
    val hash: CertificateHash by lazy { CertificateHash.sha256(sha256Of(der())).getOrElse { fail("$it") } }
    val pin: KeyPin by lazy { KeyPin.ofDigest(sha256Of(publicKeysIn(listOf(der())).single())) }

    private fun der(): ReadBuffer {
        val body = pem.substringAfter("-----BEGIN CERTIFICATE-----").substringBefore("-----END CERTIFICATE-----")
        return BufferFactory.managed().wrap(Base64.Mime.decode(body))
    }

    private fun sha256Of(bytes: ReadBuffer): ReadBuffer {
        val digest = BufferFactory.managed().allocate(SHA256_DIGEST_BYTES.bytes)
        Sha256Digest().update(bytes).digestInto(digest)
        digest.resetForRead()
        return digest
    }
}

/** Public QUIC calls, with separate client and server identities. A TLS client can finish before the server rejects its last flight. */
class QuicMutualTlsTests {
    private val protocol = Alpn("mutual-tls")
    private val at = BindTo.loopback(LocalPort.Ephemeral)

    private val host = TestIdentity("localhost")
    private val first = TestIdentity("client-a")
    private val second = TestIdentity("client-b")
    private val server = QuicTlsConfig.of(host.credentials)
    private val options = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Required.Default.withRoots(host.anchors))

    private fun secondStore(password: String): TlsIdentity {
        val store = testCertBytes("client-b.p12")
        return TlsIdentity.pkcs12(BufferFactory.Default.wrap(store), password.toCharArray())
    }

    @Test
    fun onlyVerifiedClientsEnterTheRequiredHandler() =
        recordedBlocking {
            val calls =
                serving(ClientAuth.Required(first.anchors)) { port ->
                    verifiedExchange(port, options.withClientIdentity(first.credentials))
                    assertRefusal(port, options, TlsAlert.CertificateRequired)
                    assertRefusal(port, options.withClientIdentity(second.credentials), TlsAlert.UnknownCa)
                    verifiedExchange(port, options.withClientIdentity(first.credentials))
                }
            assertEquals(listOf(first.hash, first.hash), calls.map { assertIs<QuicPeerLeaf.Presented>(it.peerLeaf).sha256 })
            calls.forEach { assertIs<QuicResumptionOutcome.FullHandshake>(it.resumption) }
        }

    @Test
    fun optionalModeIsolatesTwoIdentitiesAndAnAnonymousClientAtOneEndpoint() =
        recordedBlocking {
            val both = TrustedRoots.only((first.pem + "\n" + second.pem).toReadBuffer()).getOrElse { fail("$it") }
            val calls =
                serving(ClientAuth.Optional(both)) { port ->
                    val presenting = options.withClientIdentity(first.credentials)
                    verifiedExchange(port, presenting)
                    verifiedExchange(port, presenting.withoutClientIdentity())
                    verifiedExchange(port, options.withClientIdentity(secondStore("testpass")))
                }
            assertEquals(3, calls.size)
            assertEquals(first.hash, assertIs<QuicPeerLeaf.Presented>(calls[0].peerLeaf).sha256)
            assertIs<QuicPeerLeaf.NotPresented>(calls[1].peerLeaf)
            assertEquals(second.hash, assertIs<QuicPeerLeaf.Presented>(calls[2].peerLeaf).sha256)
            calls.forEach { assertIs<QuicResumptionOutcome.FullHandshake>(it.resumption) }
        }

    @Test
    fun badKeysAndUntrustedServersNeverReachTheHandler() =
        recordedBlocking {
            val calls =
                serving(ClientAuth.Required(first.anchors)) { port ->
                    val wrongKey = TlsIdentity.pem(first.credentials.chain, second.credentials.privateKey)
                    val refusal = rejected(exchange(port, options.withClientIdentity(wrongKey)))
                    assertEquals(TlsIdentityFault.KeyDoesNotMatch, assertIs<QuicRefusal.Identity>(refusal).fault)
                    val badPassword = rejected(exchange(port, options.withClientIdentity(secondStore("wrong"))))
                    assertEquals(TlsIdentityFault.WrongPassword, assertIs<QuicRefusal.Identity>(badPassword).fault)
                    val wrongRoots = CertificateCheck.Required.Default.withRoots(first.anchors)
                    exchange(port, options.withClientIdentity(first.credentials).withCertificateCheck(wrongRoots))
                        .fold({ fail("client trusted the wrong server") }, { assertIs<Untrusted>(it) })
                }
            assertTrue(calls.isEmpty())
        }

    /** A pin is part of the check that is made in the handshake: a server without the key never sees who the client is. */
    @Test
    fun aClientThatPinsShowsItsCertificateToThePinnedServerAlone() =
        recordedBlocking {
            val mine = options.withClientIdentity(first.credentials)
            val roots = CertificateCheck.Required.Default.withRoots(host.anchors)
            val (right, wrong) = KeyPins.of(host.pin) to KeyPins.of(second.pin)
            val calls =
                serving(ClientAuth.Required(first.anchors)) { port ->
                    for (check in listOf(roots.withPins(right), CertificateCheck.PinnedKey.of(right))) {
                        verifiedExchange(port, mine.withCertificateCheck(check))
                    }
                    for (check in listOf(roots.withPins(wrong), CertificateCheck.PinnedKey.of(wrong))) {
                        val why =
                            exchange(
                                port,
                                mine.withCertificateCheck(check),
                            ).fold({ fail("$check passed") }, { assertIs<Untrusted>(it).why })
                        assertEquals(TrustFailure.Key(listOf(host.pin), wrong.pins), why)
                    }
                }
            assertEquals(listOf(first.hash, first.hash), calls.map { assertIs<QuicPeerLeaf.Presented>(it.peerLeaf).sha256 })
        }

    /** Where the system hands out its roots, a server's own stand beside them. */
    @Test
    fun aServersOwnAuthoritiesStandBesideTheSystems() =
        recordedBlocking {
            if (systemTrust is SystemTrust.Judge) return@recordedBlocking
            val beside = TrustedRoots.systemAnd(first.pem.toReadBuffer()).getOrElse { fail("$it") }
            val calls =
                serving(ClientAuth.Required(beside)) { port ->
                    verifiedExchange(port, options.withClientIdentity(first.credentials))
                    assertRefusal(port, options.withClientIdentity(second.credentials), TlsAlert.UnknownCa)
                }
            assertEquals(listOf(first.hash), calls.map { assertIs<QuicPeerLeaf.Presented>(it.peerLeaf).sha256 })
        }

    @Test
    fun anonymousDefaultsNeverRequestAClientCertificate() =
        recordedBlocking<Unit> {
            val calls = serving(ClientAuth.None) { port -> verifiedExchange(port, options.withClientIdentity(first.credentials)) }
            assertIs<QuicPeerLeaf.NotPresented>(calls.single().peerLeaf)
        }

    @Test
    fun aTicketFromAnAnonymousSessionCannotAuthorizeAClient() =
        recordedBlocking<Unit> {
            val anchors = first.anchors
            val cache = Tickets()
            val cached = options.withSessionStore(QuicSessionStore.Supplied(cache))
            val optional = ClientAuth.Optional(anchors)
            val issued =
                serving(optional, QuicServerOptions.Default.withEarlyDataRule(EarlyDataRule.Accepted)) { port ->
                    verifiedExchange(port, cached)
                    val ticket = cache.issued.await()
                    val presenting = cached.withClientIdentity(first.credentials)
                    verifiedExchange(port, presenting)
                    assertEquals(1, cache.taken.load(), "the credentialed client must not consult the session store")
                    val early = QuicResumption.ResumeWithEarlyData(ticket) { fail("early block ran with a client identity") }
                    for (resume in listOf(QuicResumption.Resume(ticket), early)) {
                        val refusal = rejected(exchange(port, presenting.withResumption(resume)))
                        assertIs<QuicRefusal.Option.ClientAuth.FreshHandshakeRequired>(refusal)
                    }
                }
            assertEquals(2, issued.size)
            assertIs<QuicPeerLeaf.NotPresented>(issued.first().peerLeaf)
            assertEquals(first.hash, assertIs<QuicPeerLeaf.Presented>(issued.last().peerLeaf).sha256)
            assertIs<QuicResumptionOutcome.FullHandshake>(issued.last().resumption)
            val attempted = CompletableDeferred<Unit>()
            val early =
                QuicResumption.ResumeWithEarlyData(cache.issued.await()) {
                    val stream = open().getOrElse { fail("early open: $it") }
                    stream.write { writeInt(REQUEST) }.getOrElse { fail("early write: $it") }
                    attempted.complete(Unit)
                }
            val required = ClientAuth.Required(anchors)
            val admitted =
                serving(required) { port ->
                    assertRefusal(port, options.withResumption(early), TlsAlert.CertificateRequired)
                }
            assertTrue(attempted.isCompleted)
            assertTrue(admitted.isEmpty())
        }

    @Test
    fun aRequiredListenerRefusesEarlyHandlersAndSharedTicketKeys() =
        recordedBlocking<Unit> {
            val required = server.withClientAuth(ClientAuth.Required(first.anchors))
            val keys = QuicSessionTicketKeys.Shared(BufferFactory.Default.wrap(ByteArray(QuicSessionTicketKeys.Shared.KEY_BYTES)))
            val listening = bindQuic(Quiche, at, protocol, required, EarlyData.Accepted) { fail("required mode allowed early handlers") }
            val sharing = bindQuic(Quiche, at, protocol, required.withSessionTicketKeys(keys)) { fail("required mode shared tickets") }
            assertIs<QuicRefusal.Option.ClientAuth.FreshHandshakeRequired>(rejected(listening))
            assertIs<QuicRefusal.Option.ClientAuth.FreshHandshakeRequired>(rejected(sharing))
        }

    @Test
    fun aClientIdentityRequiresServerVerificationBeforeDisclosure() =
        recordedBlocking<Unit> {
            val client = options.withClientIdentity(first.credentials)
            val verifier = ServerCertVerifier { fail("the client certificate must not be sent before a verifier runs") }
            val checked = CertificateCheck.Required.Default.withRoots(host.anchors)
            val lateChecks =
                listOf(
                    CertificateCheck.Skipped,
                    CertificateCheck.ShortLivedCertificate.of(host.hash),
                    CertificateCheck.VerifiersOnly.of(verifier),
                    checked.withVerifiers(listOf(verifier)),
                )
            val late =
                lateChecks.map { client.withCertificateCheck(it) } +
                    client.withCertificateCheck(checked).withSessionHashes(listOf(host.hash))
            for (options in late) {
                val refused = rejected(exchange(9, options))
                assertIs<QuicRefusal.Option.ClientAuth.ServerVerificationRequired>(refused)
            }
        }

    private class Tickets : QuicSessionCache {
        val issued = CompletableDeferred<QuicSessionTicket>()
        val taken = AtomicInt(0)

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState {
            taken.update { it + 1 }
            return QuicSessionTicketState.NotIssued
        }

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            issued.complete(ticket)
        }

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = fail("restored a ticket that was never taken")
    }

    private fun rejected(result: Outcome<*, *>): QuicRefusal =
        result.fold({ fail("expected a refusal") }, { assertIs<QuicRejected>(assertIs<OptionRefused>(it).why).refusal })

    private suspend fun assertRefusal(
        port: Int,
        options: QuicClientOptions,
        expected: TlsAlert,
    ) {
        val result = connectQuic(Quiche, Dial("127.0.0.1", port), protocol, options) { awaitEnd() }
        val failure = result.fold({ it }, { it })
        val alert =
            when (failure) {
                is End.Lost -> assertIs<HeardAlert.Told>(TlsLoss.alertOf(failure.why)).alert
                // A close received before the server is marked as checked carries the same TLS alert on the wire.
                is End.PeerClosed -> TlsAlert(assertIs<QuicError.CryptoError>(assertIs<QuicErrorCode>(failure.code).error).tlsAlert)
                is NotOpened.TurnedAway.RefusedByPeer -> assertIs<TlsFault.RefusedByPeer>(failure.fault).alert
                else -> fail("expected $expected, got $failure")
            }
        assertEquals(expected, alert)
    }

    private suspend fun verifiedExchange(
        port: Int,
        options: QuicClientOptions,
    ) {
        assertTrue(exchange(port, options).getOrElse { fail("connect failed: $it") })
    }

    private suspend fun exchange(
        port: Int,
        options: QuicClientOptions,
    ): Outcome<Boolean, Failure> =
        connectQuic(Quiche, Dial("127.0.0.1", port), protocol, options) {
            assertEquals(host.hash, assertIs<QuicPeerLeaf.Presented>(handshake.peerLeaf).sha256)
            openStream {
                write { writeInt(REQUEST) }.getOrElse { return@openStream false }
                read(atLeast = 4) { readInt() }.getOrElse { return@openStream false } == RESPONSE
            }.getOrElse { false }
        }

    /** Count handler entries before any stream operation and inspect the count only after every handler has ended. */
    private suspend fun serving(
        auth: ClientAuth,
        serverOptions: QuicServerOptions = QuicServerOptions.Default,
        exercise: suspend (Int) -> Unit,
    ): List<QuicHandshakeFacts> =
        withTimeout(30.seconds) {
            val calls = AtomicReference(emptyList<QuicHandshakeFacts>())
            val tls = server.withClientAuth(auth)
            val serve: suspend QuicListener<QuicConnection>.() -> Unit = {
                val listener = this
                coroutineScope {
                    val job =
                        launch {
                            listener.serve {
                                calls.update { it + handshake }
                                acceptEachStream {
                                    check(this is QuicStream)
                                    check(read(atLeast = 4) { readInt() }.getOrElse { error("$it") } == REQUEST)
                                    write { writeInt(RESPONSE) }.getOrElse { error("$it") }
                                }
                            }
                        }
                    try {
                        exercise(listener.port.number)
                    } finally {
                        listener.stopAccepting()
                        job.join()
                    }
                }
            }
            when (serverOptions.earlyData) {
                EarlyDataRule.Refused -> bindQuic(Quiche, at, protocol, tls, serverOptions, block = serve)
                EarlyDataRule.Accepted -> bindQuic(Quiche, at, protocol, tls, EarlyData.Accepted, serverOptions, block = serve)
            }.getOrElse { fail("bind: $it") }
            calls.load()
        }

    private companion object {
        const val REQUEST = 0x12345678
        const val RESPONSE = 0x76543210
    }
}
