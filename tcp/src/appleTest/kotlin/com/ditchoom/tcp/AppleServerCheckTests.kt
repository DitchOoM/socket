package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableCertificates
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the table of server checks does not say of Network.framework: who waits for a verdict, for how long, and what a session may skip. */
@OptIn(InsecureTlsApi::class)
class AppleServerCheckTests {
    private val good = TableCertificates.GOOD
    private val goodKey = CertificateCheck.PinnedKey.of(KeyPins.of(good.keyPin()))
    private val agrees = ServerCertVerifier { ServerCertVerdict.Trusted }
    private val refuses = ServerCertVerifier { ServerCertVerdict.Rejected("no") }

    private suspend fun dial(
        port: Int,
        check: CertificateCheck,
        limit: Duration = 10.seconds,
    ) = connectTcp(
        Dial(TABLE_HOST, port),
        anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check)).let {
            TcpConfig.client(it.transport.withConnectTimeout(limit), tls = TlsConfig.Default.withCertificateCheck(check))
        },
    ) { }

    /** More of them than a dispatch queue has threads: were each to hold one, neither they nor the last connect would get there. */
    @Test
    fun verifiersThatNeverAnswerKeepNobodyElseWaiting() =
        served { server ->
            val asked = AtomicInt(0)
            val allAsked = CompletableDeferred<Unit>()
            val never =
                ServerCertVerifier {
                    if (asked.addAndGet(1) == MORE_THAN_THREADS) allAsked.complete(Unit).let { }
                    awaitCancellation()
                }
            val waiting = List(MORE_THAN_THREADS) { launch { dial(server.port, goodKey.withVerifiers(listOf(never)), 60.seconds).let { } } }
            allAsked.await()
            dial(server.port, goodKey.withVerifiers(listOf(agrees))).fold({ }, { fail("$it") })
            waiting.forEach { it.cancelAndJoin() }
        }

    @Test
    fun theConnectsLimitEndsAVerifierThatNeverAnswers() =
        served { server ->
            val left = CompletableDeferred<Unit>()
            val never =
                ServerCertVerifier {
                    try {
                        awaitCancellation()
                    } finally {
                        left.complete(Unit).let { }
                    }
                }
            val why = failure(dial(server.port, goodKey.withVerifiers(listOf(never)), 500.milliseconds))
            assertTrue(why !is Untrusted, "nobody said anything of the server: $why")
            left.await()
        }

    /** Neither the limit nor a cancel waits for a verifier that does not let itself be cancelled. */
    @Test
    fun aVerifierThatCannotBeCancelledHoldsNoConnect() =
        served { server ->
            val answer = CompletableDeferred<Unit>()
            val asked = Channel<Unit>(Channel.UNLIMITED)
            val stubborn =
                ServerCertVerifier {
                    withContext(NonCancellable) {
                        asked.send(Unit)
                        answer.await()
                    }
                    ServerCertVerdict.Trusted
                }
            val check = goodKey.withVerifiers(listOf(stubborn))
            assertTrue(failure(dial(server.port, check, 500.milliseconds)) !is Untrusted)
            asked.receive()
            val left = launch { dial(server.port, check, 60.seconds).let { } }
            asked.receive()
            left.cancelAndJoin()
            answer.complete(Unit).let { }
        }

    /** The verifier is asked while the client still holds its next flight back. */
    @Test
    fun theServerSeesNoClientCertificateWhileAVerifierThinks() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotCheckTlsChainHere(AppleServerCheckTests::class)) return@runTestNoTimeSkipping
            for (version in listOf(TlsVersion.Tls12, TlsVersion.Tls13)) {
                withTableServer(version, good, asksForACertificate = true) { server ->
                    val seenMeanwhile = CompletableDeferred<Int>()
                    val thinks =
                        ServerCertVerifier {
                            seenMeanwhile.complete(server.clientCertificatesSeen()).let { }
                            ServerCertVerdict.Trusted
                        }
                    val tls =
                        TlsConfig.Default
                            .withCertificateCheck(
                                goodKey.withVerifiers(listOf(thinks)),
                            ).withClientIdentity(testServerIdentity())
                    val seen = NWTcpConnection(anyNameIsLoopback(tls), NetworkBinding.DefaultRoute).handshakeAs(TABLE_HOST, server.port)
                    assertEquals(HandshakeSeen.Full, seen)
                    assertEquals(0, seenMeanwhile.await(), "over $version, while the verifier thought")
                    assertEquals(
                        1,
                        server.clientCertificatesSeen(),
                        "the control: over $version the server sees a certificate that is sent",
                    )
                }
            }
        }

    /**
     * Dialled by the address TLS is asked for, the one case in which Network.framework may resume. The sessions of [CertificateCheck.Skipped] are
     * the control: they are resumed, and by no check but it.
     */
    @Test
    fun noSessionAnswersForACheckOfTheAppsOwn() =
        served { server ->
            suspend fun shake(check: CertificateCheck) =
                NWTcpConnection(anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check)), NetworkBinding.DefaultRoute)
                    .handshakeAs("127.0.0.1", server.port)

            val asked = AtomicInt(0)
            val counts =
                ServerCertVerifier {
                    asked.addAndGet(1).let { }
                    ServerCertVerdict.Trusted
                }
            val open =
                listOf(
                    goodKey,
                    CertificateCheck.ShortLivedCertificate.of(good.certificateHash()),
                    CertificateCheck.VerifiersOnly.of(counts),
                )
            val refused =
                listOf(
                    CertificateCheck.Required.Default,
                    CertificateCheck.Required.Default.withRoots(only(TableCertificates.AUTHORITY_PEM)),
                    CertificateCheck.PinnedKey.of(KeyPins.of(TableCertificates.ANOTHER_KEY.keyPin())),
                    CertificateCheck.ShortLivedCertificate.of(TableCertificates.ANOTHER_KEY.certificateHash()),
                    CertificateCheck.VerifiersOnly.of(refuses),
                )
            assertTrue(HandshakeSeen.Resumed in List(4) { shake(CertificateCheck.Skipped) }, "the control: sessions are resumed here")
            for (first in open + CertificateCheck.Skipped) {
                for (second in refused) {
                    shake(first).let { }
                    val why = runCatching { shake(second) }.exceptionOrNull()
                    assertIs<TransportFailure.Tls>(assertIs<TransportException>(why, "$second after $first").failure)
                }
                for (second in open) {
                    shake(first).let { }
                    assertEquals(HandshakeSeen.Full, shake(second), "$second after $first")
                }
            }
            // As first and as second in a pair with each that opens, and as first before each that is refused.
            assertEquals((open.size + 1) + open.size + refused.size, asked.value, "asked on every connection")
        }

    /** The system's roots count beside the app's own, and not under [TrustedRoots.only]: a public server says which. */
    @Test
    fun theSystemsRootsCountOnlyWhereTheyAreAskedFor() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotCheckTlsChainHere(AppleServerCheckTests::class)) return@runTestNoTimeSkipping

            suspend fun to(check: CertificateCheck) =
                connectTcp(Dial("www.google.com", 443), TlsConfig.Default.withCertificateCheck(check)) { }.fold({ "opens" }, { it })

            val default = CertificateCheck.Required.Default
            val usual = to(default)
            if (usual is NotOpened && usual !is Untrusted) {
                recordSkip(
                    AppleServerCheckTests::class,
                    SkipReason.TransportUnavailable("a public TLS server: $usual"),
                    SkipGate.HostCannotProvideIt("a public TLS server"),
                )
                return@runTestNoTimeSkipping
            }
            val table = TableCertificates.AUTHORITY_PEM
            val beside = TrustedRoots.systemAnd(table.toReadBuffer()).fold({ it }, { fail("$it") })
            assertEquals("opens", usual)
            assertEquals("opens", to(default.withRoots(beside)))
            assertIs<TrustFailure.Chain>(assertIs<Untrusted>(to(default.withRoots(only(table)))).why)
        }

    @Test
    fun aVerdictIsGivenOnceWhoeverComesFirst() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val asked = CompletableDeferred<Unit>()
            val waits =
                ServerCertVerifier {
                    withContext(NonCancellable) {
                        asked.complete(Unit).let { }
                        gate.await()
                    }
                    ServerCertVerdict.Trusted
                }
            // The recess before the verifier's yes.
            val cut = Verdicts(goodKey.withVerifiers(listOf(waits)))
            cut.ask()
            asked.await()
            cut.judge.recess()
            assertEquals(listOf(false), cut.given, "the recess refuses at once")
            gate.complete(Unit).let { }
            // The yes before the recess, which then has nothing to say.
            val yes = Verdicts(goodKey.withVerifiers(listOf(agrees)))
            yes.ask()
            assertEquals(true, yes.first.await())
            yes.judge.recess()
            assertEquals(listOf(true), yes.given)
            // A question that comes when the connect is over.
            yes.ask()
            assertEquals(listOf(true, false), yes.given)
            // The verifier that said yes too late changed nothing: its judge gave one verdict.
            assertEquals(listOf(false), cut.given)
            // Without a verifier nobody waits, and the recess changes nothing.
            val pin = Verdicts(goodKey)
            pin.judge.recess()
            pin.ask()
            assertEquals(listOf(true), pin.given)
        }

    @Test
    fun aServerWithoutACertificateIsRefusedByEveryCheck() {
        for (check in listOf(CertificateCheck.Required.Default, goodKey, CertificateCheck.VerifiersOnly.of(agrees))) {
            val verdicts = Verdicts(check)
            verdicts.ask(certificates = emptyList())
            assertEquals(listOf(false), verdicts.given, "$check")
        }
    }

    /** The certificates are the app's to read, not to move: each verifier has views of its own. */
    @Test
    fun aVerifierThatReadsLeavesTheNextItsBytes() =
        runTest {
            val sizes = mutableListOf<Int>()

            fun reads() =
                ServerCertVerifier { chain: PeerCertificateChain ->
                    sizes += chain.leaf.remaining()
                    while (chain.leaf.hasRemaining()) chain.leaf.readByte().let { }
                    ServerCertVerdict.Trusted
                }
            val verdicts = Verdicts(CertificateCheck.VerifiersOnly.of(reads(), reads()))
            verdicts.ask()
            assertEquals(true, verdicts.first.await())
            assertEquals(1, sizes.distinct().size, "$sizes")
        }

    /** A judge and the verdicts it gave. */
    private inner class Verdicts(
        check: CertificateCheck,
    ) {
        val judge = ServerJudge(check, TrustAnchors.System, TABLE_HOST, AT_THE_EPOCH)
        val first = CompletableDeferred<Boolean>()
        private val all = kotlin.concurrent.AtomicReference(emptyList<Boolean>())
        val given: List<Boolean> get() = all.value

        fun ask(certificates: List<String> = listOf(good.chainPem)) {
            val sent = certificates.map(::derOf)
            judge.judge(0, sent, sent) { accepted ->
                while (true) {
                    val before = all.value
                    if (all.compareAndSet(before, before + accepted)) break
                }
                first.complete(accepted).let { }
            }
        }
    }

    private fun only(pem: String) = TrustedRoots.only(pem.toReadBuffer()).fold({ it }, { fail("$it") })

    private fun failure(outcome: Outcome<Unit, Failure>): Failure = outcome.fold({ fail("it opened") }, { it })

    private fun served(block: suspend kotlinx.coroutines.CoroutineScope.(RunningTableServer) -> Unit) =
        runTestNoTimeSkipping(timeout = 90.seconds) {
            if (cannotCheckTlsChainHere(AppleServerCheckTests::class)) return@runTestNoTimeSkipping
            withTableServer(TlsVersion.Tls12, good) { block(it) }
        }

    private companion object {
        /** The width of a global queue's pool for threads that block is 64. */
        const val MORE_THAN_THREADS = 100

        /** The time is nothing to these checks. */
        val AT_THE_EPOCH =
            object : Clock {
                override fun now() = Instant.fromEpochSeconds(0)
            }
    }
}
