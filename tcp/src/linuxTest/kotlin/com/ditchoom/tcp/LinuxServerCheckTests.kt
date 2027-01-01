@file:OptIn(ExperimentalSansIoApi::class, InsecureTlsApi::class, InternalSocketApi::class, ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.linux.ditchoom_sha256
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.parsePinnedLeafFieldsDer
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableCertificates
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TableServer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the table of server checks does not ask: whose roots count, how the app's verifiers are waited for, and what is kept for the next connect. */
class LinuxServerCheckTests {
    private val required = CertificateCheck.Required.Default
    private val table = TableCertificates.AUTHORITY_PEM

    /** The system trusts the table's authority here: a check that names other roots, and only those, does not. */
    @Test
    fun theSystemsRootsDoNotCountWhereOnlyTheAppsAreAskedFor() =
        against(TableServer.Good.identity) { server ->
            withSystemRoots(table) { contexts ->
                assertEquals(HandshakeSeen.Full, dial(server, required, contexts))
                assertEquals(HandshakeSeen.Full, dial(server, required.withRoots(beside(UNRELATED_ROOT_PEM)), contexts))
                val refused = refusal(server, required.withRoots(only(UNRELATED_ROOT_PEM)), contexts)
                assertEquals(TrustStoreUsed.SuppliedAnchors, refused.trustStore)
                assertEquals(ChainFault.UntrustedIssuer, refused.verdict.fault)
            }
        }

    /** The refusal of the roots that knew the chain is told, and not that of those that did not. */
    @Test
    fun theRefusalThatKnewTheRootIsTold() =
        against(TableServer.Expired.identity) { server ->
            for ((system, own) in listOf(table to UNRELATED_ROOT_PEM, UNRELATED_ROOT_PEM to table)) {
                withSystemRoots(system) { contexts ->
                    val refused = refusal(server, required.withRoots(beside(own)), contexts)
                    assertEquals(TrustStoreUsed.SystemAndSupplied, refused.trustStore)
                    assertEquals(ChainFault.Expired, refused.verdict.fault)
                    assertEquals(TABLE_HOST, refused.serverName)
                }
            }
        }

    /** As on the JVM, whose trust anchors are any certificate the app names: who signed the company's authority does not matter. */
    @Test
    fun anAuthorityThatAnotherOneSignedIsARootWhenTheAppNamesIt() =
        against(COMPANY_LEAF, COMPANY_KEY) { server ->
            for (roots in listOf(only(COMPANY_AUTHORITY), beside(COMPANY_AUTHORITY))) {
                assertEquals(HandshakeSeen.Full, dial(server, required.withRoots(roots), host = NAME))
            }
        }

    /** The same certificate names the host in its subject alone: no platform takes that for its name (RFC 9525 section 2). */
    @Test
    fun aCommonNameIsNoServerName() =
        against(TlsNamesFixtures.COMMON_NAME_ONLY.certificate, TlsNamesFixtures.COMMON_NAME_ONLY.key) { server ->
            val own = required.withRoots(only(TlsNamesFixtures.COMMON_NAME_ONLY.certificate))
            val refused = refusal(server, own, host = NAME)
            assertEquals(ChainFault.NameMismatch, refused.verdict.fault)
            val anyName = own.withHostnameCheck(HostnameCheck.Skipped)
            assertEquals(HandshakeSeen.Full, dial(server, anyName, host = NAME))
        }

    @Test
    fun aVerifierSeesTheChainAsItWasSentAndTheNameAndTheTime() =
        against(TableServer.PinnedAddedToTheList.identity) { server ->
            val now = Instant.fromEpochSeconds(2_000_000_000)
            val contexts = LinuxTlsContexts(calendar = At(now))
            val seen = ArrayList<PeerCertificateChain>()
            val looks =
                ServerCertVerifier {
                    seen += it
                    ServerCertVerdict.Trusted
                }
            assertEquals(HandshakeSeen.Full, dial(server, CertificateCheck.VerifiersOnly.of(looks), contexts))
            val chain = seen.single()
            assertEquals(TABLE_HOST, chain.serverName)
            assertEquals(now, chain.now)
            val sent = listOf(TableServer.AnotherKey, TableServer.Good).map { it.identity.certificateHash() }
            assertEquals(sent, chain.certificates.map { sha256(it) })
        }

    /** A session shows a verifier no certificate, so there is none for what it is asked about; the same check without it resumes. */
    @Test
    fun aVerifierIsAskedOnEveryConnection() =
        against(TableServer.Good.identity) { server ->
            var asked = 0
            val own = required.withRoots(only(table))
            val counted =
                own.withVerifiers(
                    listOf(
                        ServerCertVerifier {
                            asked++
                            ServerCertVerdict.Trusted
                        },
                    ),
                )
            val contexts = LinuxTlsContexts()
            assertEquals(List(3) { HandshakeSeen.Full }, List(3) { dial(server, counted, contexts) })
            assertEquals(3, asked)
            assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { dial(server, own, contexts) })
        }

    /** Equal checks made apart share their sessions: own roots are compared by content. */
    @Test
    fun anEqualCheckResumes() =
        against(TableServer.Good.identity) { server ->
            val contexts = LinuxTlsContexts()
            val good = TableServer.Good.identity
            val checks =
                listOf(
                    { required.withRoots(only(table)).withPins(KeyPins.of(good.keyPin())) },
                    { CertificateCheck.PinnedKey.of(KeyPins.of(good.keyPin())) },
                    { CertificateCheck.ShortLivedCertificate.of(good.certificateHash()) },
                )
            for (check in checks) {
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { dial(server, check(), contexts) }, "${check()}")
            }
        }

    /** A session is not offered once the certificate that made it has run out: the server shows what it has now, and that is judged. */
    @Test
    fun aShortLivedCertificateThatRanOutIsNotResumed() =
        against(TableServer.Good.identity) { server ->
            var valid = listOf<Instant>()
            val looks =
                ServerCertVerifier {
                    val fields = checkNotNull(parsePinnedLeafFieldsDer(it.leaf))
                    valid = listOf(fields.notBefore, fields.notAfter)
                    ServerCertVerdict.Trusted
                }
            dial(server, CertificateCheck.VerifiersOnly.of(looks)).let { }
            val calendar = At(valid.first())
            val contexts = LinuxTlsContexts(calendar = calendar)
            val check = CertificateCheck.ShortLivedCertificate.of(TableServer.Good.identity.certificateHash())
            assertEquals(HandshakeSeen.Full, dial(server, check, contexts))
            assertEquals(HandshakeSeen.Resumed, dial(server, check, contexts))
            calendar.now = valid.last() + 1.seconds
            val refused = assertFailsWithFailure<TransportFailure.Tls.CertificateHashPinning> { dial(server, check, contexts) }
            assertIs<CertificateHashPinningFailure.NotTemporallyValid>(refused.failure)
        }

    /** The caller's thread and the loop go on while a verifier takes its time. */
    @Test
    fun aVerifierThatSuspendsHoldsNobody() =
        onEachEngine { engine, server ->
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<ServerCertVerdict>()
            val slow =
                ServerCertVerifier {
                    asked.complete(Unit)
                    answer.await()
                }
            val check = CertificateCheck.VerifiersOnly.of(slow)
            val connect = launch { assertEquals(HandshakeSeen.Full, dial(server, check, engine = engine)) }
            asked.await()
            // Another connection opens meanwhile, on the same loops and from the one thread this test has.
            serving(TableServer.Good.identity.chainPem, TableServer.Good.identity.keyPem) { other ->
                assertEquals(HandshakeSeen.Full, dial(other, CertificateCheck.Skipped, engine = engine))
            }
            answer.complete(ServerCertVerdict.Trusted)
            connect.join()
        }

    /** One that never answers, one that ignores its cancellation, and one that blocks its thread: the connect's limit ends the wait for each. */
    @Test
    fun theConnectsLimitEndsTheWaitForAVerifier() =
        onEachEngine { engine, server ->
            val over = CompletableDeferred<Unit>()
            val unhelpful =
                listOf(
                    ServerCertVerifier { awaitCancellation() },
                    ServerCertVerifier { withContext(NonCancellable) { over.await() }.let { ServerCertVerdict.Trusted } },
                    ServerCertVerifier { runBlocking { over.await() }.let { ServerCertVerdict.Trusted } },
                )
            for (verifier in unhelpful) {
                val bound = 300.milliseconds
                val config = clientFor(CertificateCheck.VerifiersOnly.of(verifier))
                val bounded = TcpConfig.client(config.transport.withConnectTimeout(bound), tls = config.tlsMode)
                val connect = async { runCatching { engine.client(bounded, LinuxTlsContexts()).exchange(TABLE_HOST, server.port) } }
                // A connect that waits for the verifier would wait for ever: it is let go, so that the test says so and ends.
                val ended = withTimeoutOrNull(10.seconds) { connect.await() }
                if (ended == null) over.complete(Unit).let { }
                assertNotNull(ended, "over $engine the connect still waited for verifier ${unhelpful.indexOf(verifier)} after its limit")
                val why = assertIs<TransportException>(ended.exceptionOrNull(), "$ended").failure
                assertEquals(bound, assertIs<TransportFailure.Timeout.Connect>(why, "was $why").deadline)
            }
            over.complete(Unit).let { }
        }

    @Test
    fun aCancelEndsTheWaitForAVerifierAndTellsIt() =
        onEachEngine { engine, server ->
            val asked = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            val waits =
                ServerCertVerifier {
                    asked.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        told.complete(Unit)
                    }
                }
            val connect = launch { dial(server, CertificateCheck.VerifiersOnly.of(waits), engine = engine) }
            asked.await()
            connect.cancelAndJoin()
            told.await()
        }

    /** A close of the connection that is being opened ends the wait too. */
    @Test
    fun aCloseEndsTheWaitForAVerifier() =
        onEachEngine { engine, server ->
            val asked = CompletableDeferred<Unit>()
            val waits =
                ServerCertVerifier {
                    asked.complete(Unit)
                    awaitCancellation()
                }
            val client = engine.client(clientFor(CertificateCheck.VerifiersOnly.of(waits)), LinuxTlsContexts())
            val connect = launch { assertFailsWith<TransportException> { client.open(loopbackDialAs(TABLE_HOST, server.port)) }.let { } }
            asked.await()
            client.close()
            connect.join()
        }

    /** A verifier that cancels itself, or runs out of a time of its own, has not said that it trusts the server. */
    @Test
    fun aVerifierThatThrowsItsOwnCancellationRefuses() =
        onEachEngine { engine, server ->
            val own = ServerCertVerifier { throw CancellationException("the verifier's own") }
            val refused =
                assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> {
                    dial(server, CertificateCheck.VerifiersOnly.of(own), engine = engine)
                }
            assertIs<PeerCertificateRejection.RejectedByVerifier>(refused.rejection)
        }

    /** An app that makes a new check for every connect fills no memory, and a context whose turn is over is freed. */
    @Test
    fun theContextsOfTheChecksUsedLastAreKept() {
        val contexts = LinuxTlsContexts()
        val first = checkNumber(0)
        val dropped = contexts.of(first)
        for (i in 1..LinuxTlsContexts.MOST) contexts.of(checkNumber(i)).release()
        dropped.release()
        assertFalse(dropped.hold(), "nobody holds it")
        val kept = contexts.of(checkNumber(LinuxTlsContexts.MOST))
        kept.release()
        assertTrue(kept.hold(), "it is kept for the next connection")
        kept.release()
    }

    /** The CA file is read once, whatever else a check asks and whether or not its context is kept. */
    @Test
    fun theSystemsRootsAreReadOnceForAllChecks() {
        val contexts = LinuxTlsContexts()
        val trusts = ServerCertVerifier { ServerCertVerdict.Trusted }
        val asks =
            listOf(required, required.withRoots(beside(table)), required.withVerifiers(listOf(trusts)))
                .map { contexts.of(TlsConfig.Default.withCertificateCheck(it)) }
        val stores =
            asks.map {
                it.roots.stores
                    .first()
                    .pointer
            }
        assertEquals(1, stores.toSet().size)
        val own = contexts.of(TlsConfig.Default.withCertificateCheck(required.withRoots(only(table))))
        assertNotEquals(
            stores.first(),
            own.roots.stores
                .single()
                .pointer,
        )
        (asks + own).forEach { it.release() }
    }

    private fun checkNumber(i: Int): TlsConfig {
        val hash = BufferFactory.managed().allocate(32.bytes)
        repeat(32) { hash.writeByte(i.toByte()).let { } }
        hash.resetForRead()
        val number = CertificateHash.sha256(hash).fold({ it }, { error("$it") })
        return TlsConfig.Default.withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(number))
    }

    private fun only(pem: String): TrustedRoots = TrustedRoots.only(pem.toReadBuffer()).fold({ it }, { error("$it") })

    private fun beside(pem: String): TrustedRoots = TrustedRoots.systemAnd(pem.toReadBuffer()).fold({ it }, { error("$it") })

    private fun sha256(der: ReadBuffer): CertificateHash {
        val bytes = ByteArray(der.remaining()) { der.readByte() }
        val digest = BufferFactory.managed().allocate(32.bytes)
        memScoped {
            val out = allocArray<UByteVar>(32)
            bytes.usePinned { ditchoom_sha256(it.addressOf(0).reinterpret(), bytes.size, out) }
            for (i in 0 until 32) digest.writeByte(out[i].toByte()).let { }
        }
        digest.resetForRead()
        return CertificateHash.sha256(digest).fold({ it }, { error("$it") })
    }

    private class At(
        var now: Instant,
    ) : Clock {
        override fun now(): Instant = now
    }

    private fun clientFor(check: CertificateCheck) = anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check))

    private suspend fun dial(
        server: ChainServer,
        check: CertificateCheck,
        contexts: LinuxTlsContexts = LinuxTlsContexts(),
        host: String = TABLE_HOST,
        engine: LinuxEngine = LinuxEngine.Epoll,
    ): HandshakeSeen = engine.client(clientFor(check), contexts).exchange(host, server.port)

    private suspend fun refusal(
        server: ChainServer,
        check: CertificateCheck,
        contexts: LinuxTlsContexts = LinuxTlsContexts(),
        host: String = TABLE_HOST,
    ): PeerCertificateRejection.ChainNotVerified =
        assertIs(assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> { dial(server, check, contexts, host) }.rejection)

    private suspend fun withSystemRoots(
        pem: String,
        block: suspend (LinuxTlsContexts) -> Unit,
    ) {
        val trust = TestTrust()
        try {
            trust.replaceCaFile(pem)
            block(trust.contexts)
        } finally {
            trust.close()
        }
    }

    private fun against(
        identity: TableIdentity,
        block: suspend CoroutineScope.(ChainServer) -> Unit,
    ) = against(identity.chainPem, identity.keyPem, block)

    private fun against(
        chain: String,
        key: String,
        block: suspend CoroutineScope.(ChainServer) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) { serving(chain, key, block) }

    private fun onEachEngine(block: suspend CoroutineScope.(LinuxEngine, ChainServer) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            for (engine in LinuxEngine.entries) {
                val good = TableServer.Good.identity
                serving(good.chainPem, good.keyPem) { block(engine, it) }
            }
        }

    private suspend fun CoroutineScope.serving(
        chain: String,
        key: String,
        block: suspend CoroutineScope.(ChainServer) -> Unit,
    ) {
        val server = ChainServer(pemIdentity(chain, key), TlsVersion.Tls13)
        try {
            block(server)
        } finally {
            server.close()
        }
    }

    private companion object {
        const val NAME = "names.test"

        /** An authority that another one signed, whose own certificate nobody here has. Until 2126, as those below. */
        val COMPANY_AUTHORITY =
            """
            -----BEGIN CERTIFICATE-----
            MIIBbzCCARSgAwIBAgIUCClPYSHky3G2tn4E26qPKoMeoMkwCgYIKoZIzj0EAwIw
            EzERMA8GA1UEAwwIRmFyIFJvb3QwIBcNMjYxMjMxMTQ1MTA5WhgPMjEyNjEyMDcx
            NDUxMDlaMBUxEzARBgNVBAMMCkNvbXBhbnkgQ0EwWTATBgcqhkjOPQIBBggqhkjO
            PQMBBwNCAAQ9Pz9pOIYqHgVM9P9+Q1Vzv/SlEj0GbJSXV83ypcZ3mGsd1oqynSzX
            7QgTMabiiZEwWuXFKM8rg4JYpiVx9mSho0IwQDAPBgNVHRMBAf8EBTADAQH/MA4G
            A1UdDwEB/wQEAwICBDAdBgNVHQ4EFgQUQd9ib8slTVOMdFZFEgwCrrmVZHEwCgYI
            KoZIzj0EAwIDSQAwRgIhAJ4pR4SDihSB+6PJM6QDXmQ0/VP/bLXu+l/H0xiHQeZJ
            AiEA2GrKvQWL4nagBC/kEG6QVNeKKsWOj1+gt8nv9ITHDoI=
            -----END CERTIFICATE-----
            """.trimIndent()

        /** `names.test`, signed by [COMPANY_AUTHORITY]. */
        val COMPANY_LEAF =
            """
            -----BEGIN CERTIFICATE-----
            MIIBZjCCAQugAwIBAgIUD4hg3a99FbMXnUC5Jm+yhRKMmGswCgYIKoZIzj0EAwIw
            FTETMBEGA1UEAwwKQ29tcGFueSBDQTAgFw0yNjEyMzExNDUxMDlaGA8yMTI2MTIw
            NzE0NTEwOVowEzERMA8GA1UEAwwId2hhdGV2ZXIwWTATBgcqhkjOPQIBBggqhkjO
            PQMBBwNCAARXYV0fDgzV5Q7YxeDwTY6tXCd4tdPbgmzvnH5Gk1hkJyvc8XBu3IJS
            RxVCRQ1q2Mw6A4+L3uATSarl7DTRLer/ozkwNzAJBgNVHRMEAjAAMBUGA1UdEQQO
            MAyCCm5hbWVzLnRlc3QwEwYDVR0lBAwwCgYIKwYBBQUHAwEwCgYIKoZIzj0EAwID
            SQAwRgIhAMMYIDKs6YruEpt0vc3mg3yLhpHN9IfYAo8ZtYsvAyUHAiEA7jbEVKKW
            KS7pqmR/mfPEnLtKNuvHl2JeVdk25/a9gcI=
            -----END CERTIFICATE-----
            """.trimIndent()
        val COMPANY_KEY =
            """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQghQ0EkBCxxw6AHzle
            JPtZ5J+Hl10PxnwyrVa4CppG7B2hRANCAARXYV0fDgzV5Q7YxeDwTY6tXCd4tdPb
            gmzvnH5Gk1hkJyvc8XBu3IJSRxVCRQ1q2Mw6A4+L3uATSarl7DTRLer/
            -----END PRIVATE KEY-----
            """.trimIndent()
    }
}
