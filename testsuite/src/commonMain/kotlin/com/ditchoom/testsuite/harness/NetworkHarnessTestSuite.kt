@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testsuite.harness

import com.ditchoom.address.Dial
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.connectTcp
import com.ditchoom.testsuite.quic.TEST_ALPN
import com.ditchoom.testsuite.quic.runQuicTest
import com.ditchoom.testsuite.quic.scaled
import com.ditchoom.testsuite.quic.within
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.asWriteException
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * W6 validation of the consumer-facing harness control plane: `withNetworkHarness`
 * resolves the controller's `/describe` manifest and drives real scenarios through
 * the typed accessors.
 *
 * Follows the harness discipline end to end:
 *  - **skip-on-unreachable** — with the docker stack down every test is a clean
 *    no-op (a printed skip line, never a failure);
 *  - **wall-clock runner** — [runQuicTest] (real dispatcher, no virtual-time
 *    fast-forwarding) because these tests do real network I/O;
 *  - deadlines are [scaled] by `QUIC_TEST_TIME_SCALE`, assertions are not.
 *
 * Published in `commonMain` (like the other suites in this module) so consumers can
 * subclass it from their own `commonTest` to validate their harness deployment.
 * In-repo it is materialized on every target by `NetworkHarnessTests` in `commonTest`.
 */
abstract class NetworkHarnessTestSuite {
    private suspend fun echoRoundTrip(
        endpoint: HarnessEndpoint,
        payload: String,
    ): String =
        connectTcp(
            Dial(endpoint.host, endpoint.port),
            ClientTls.Plaintext,
            config = TransportConfig.Default.withConnectTimeout(5.seconds.scaled),
        ) {
            val socket = this
            socket.write(Deadline.Within(5.seconds.scaled)) { writeText(payload) }.orReturn { throw it.asWriteException(5.seconds.scaled) }
            socket.readText(5.seconds.scaled)
        }.orReturn { error("no connection: $it") }

    /** Manifest resolves and a payload echoes through the `echo()` accessor. */
    @Test
    fun manifestResolvesAndEchoRoundTrips() =
        runQuicTest {
            val payload = "w6-withNetworkHarness-echo"
            val ran =
                withNetworkHarness {
                    val endpoint = echo()
                    val echoed = echoRoundTrip(endpoint, payload)
                    assertTrue(
                        echoed.startsWith(payload),
                        "expected echoed payload to start with '$payload', got '$echoed'",
                    )
                }
            if (!ran) println("[NetworkHarnessTestSuite] harness down — manifestResolvesAndEchoRoundTrips skipped")
        }

    /**
     * An `impaired(latency = 200 ms)` round-trip is measurably slower than direct: the fastest impaired
     * round-trip exceeds the fastest direct one by at least [MIN_ADDED_LATENCY] of the configured 200 ms.
     *
     * Each path is warmed with one unmeasured round-trip, then measured over [LATENCY_ROUNDS]. The
     * fastest sample of each is compared because a loaded machine only ever adds time to a round-trip:
     * the minimum is the sample least disturbed by it, where a median moves with the load.
     */
    @Test
    fun impairedLatencyRoundTripMeasurablySlower() =
        runQuicTest(timeout = 60.seconds) {
            val ran =
                withNetworkHarness {
                    val endpoint = echo()
                    echoRoundTrip(endpoint, "w6-direct-warmup")
                    val direct = roundTrips { echoRoundTrip(endpoint, "w6-direct") }
                    var impaired = emptyList<Duration>()
                    impaired(latency = IMPAIRED_LATENCY) { proxy ->
                        echoRoundTrip(proxy, "w6-impaired-warmup")
                        impaired = roundTrips { echoRoundTrip(proxy, "w6-impaired") }
                    }
                    val added = impaired.min() - direct.min()
                    val measured =
                        "fastest direct=${direct.min()} impaired=${impaired.min()} over " +
                            "$LATENCY_ROUNDS round-trips each (direct=$direct, impaired=$impaired)"
                    println("[NetworkHarnessTestSuite] added=$added; $measured")
                    assertTrue(
                        added >= MIN_ADDED_LATENCY,
                        "impaired(latency=$IMPAIRED_LATENCY) added only $added to a round-trip, expected at " +
                            "least $MIN_ADDED_LATENCY; $measured",
                    )
                }
            if (!ran) println("[NetworkHarnessTestSuite] harness down — impairedLatencyRoundTrip skipped")
        }

    private suspend fun roundTrips(roundTrip: suspend () -> Unit): List<Duration> = List(LATENCY_ROUNDS) { measureTime { roundTrip() } }

    /**
     * Skip semantics are deterministic regardless of stack state: pointing at a port
     * nothing listens on must return `false` without running the block — and without
     * throwing. (TCP port 9 / discard is never bound on CI or dev machines.)
     */
    @Test
    fun skipsCleanlyWhenControllerUnreachable() =
        runQuicTest {
            var executed = false
            val ran =
                withNetworkHarness(controllerPort = 9) {
                    executed = true
                }
            assertFalse(ran, "withNetworkHarness claimed to run against a dead controller port")
            assertFalse(executed, "block executed despite unreachable controller")
        }

    /**
     * The [NetworkHarnessScope.tls] accessor resolves the cert-matrix vhosts: an EXPIRED cert is
     * rejected by default validation (`Untrusted`, independent of whether the harness CA is
     * trusted), and the same matrix's VALID cert completes a handshake under `TlsConfig.Insecure`. Mirrors
     * the root module's `TlsConformanceTests` rejection/insecure pairs, driven through the accessor.
     *
     * Skip-safe: absent from the manifest (a fixture without the TLS vhosts) → the whole block no-ops.
     */
    @Test
    fun tlsAccessorRejectsExpiredCertAndAcceptsValidWithInsecure() =
        runQuicTest {
            val ran =
                withNetworkHarness {
                    val expired = manifest.scenarioOrNull(TlsScenario.EXPIRED.manifestKey)
                    val valid = manifest.scenarioOrNull(TlsScenario.VALID.manifestKey)
                    if (expired == null || valid == null) {
                        println("[NetworkHarnessTestSuite] tls cert-matrix absent — tlsAccessor test skipped")
                        return@withNetworkHarness
                    }
                    // Default validation must reject the backdated cert regardless of CA trust.
                    val ep = tls(TlsScenario.EXPIRED)
                    val config =
                        TcpConfig.client(
                            TransportConfig.Default.withConnectTimeout(5.seconds.scaled),
                        )
                    val refused =
                        connectTcp(
                            Dial(ep.host, ep.port),
                            TlsConfig.Default,
                            config = config.transport,
                        ) { fail("the handshake must fail") }
                    refused.fold({ fail("connected to an expired certificate") }, { why -> assertIs<Untrusted>(why) })
                    // The valid vhost speaks TLS; TlsConfig.Insecure completes the handshake without CA setup.
                    val validEp = tls(TlsScenario.VALID)
                    connectTcp(Dial(validEp.host, validEp.port), TlsConfig.Insecure, config = config.transport) {
                        assertTrue(isOpen, "tls(VALID) + TlsConfig.Insecure should complete the handshake")
                        assertIs<Tls.Negotiated>(tls)
                    }.orReturn { error("no connection: $it") }
                }
            if (!ran) println("[NetworkHarnessTestSuite] harness down — tlsAccessor test skipped")
        }

    /**
     * The [NetworkHarnessScope.quicEcho] accessor resolves the QUIC/UDP echo server and a stream round-trips.
     * `certificateCheck = QuicCertificateCheck.Skipped` accepts the harness's self-signed peer cert directly — this exercises the QUIC client API
     * surface, not cert validation.
     *
     * Skip-safe: no `quic-echo` scenario (e.g. a fixture without the UDP server) → the block no-ops. Where the harness
     * is reachable the native quiche binding is present (the echo server is quiche itself), so no native-missing guard
     * is needed here.
     *
     * The send buffer comes from the connection's own [com.ditchoom.quic.QuicConnection.bufferFactory], whose
     * native memory every QUIC write requires on every platform; that a heap buffer is *rejected by type* rather than
     * crashing is [com.ditchoom.testsuite.quic.QuicServerTestSuite]'s to prove on every backend.
     */
    @Test
    fun quicEchoAccessorStreamRoundTrips() =
        runQuicTest(timeout = 30.seconds) {
            val ran =
                withNetworkHarness {
                    val ep =
                        manifest.scenarioOrNull("quic-echo") ?: run {
                            println("[NetworkHarnessTestSuite] quic-echo absent — quicEchoAccessor test skipped")
                            return@withNetworkHarness
                        }
                    // Confirm the accessor points at the same endpoint the manifest resolved.
                    assertTrue(quicEcho() == ep, "quicEcho() must resolve the manifest's quic-echo endpoint")
                    val payload = "w6-quic-echo"
                    val connect =
                        connectQuic(
                            Quiche,
                            Dial(ep.host, ep.port),
                            TEST_ALPN,
                            QuicClientOptions.Default
                                .withCertificateCheck(
                                    QuicCertificateCheck.Skipped,
                                ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout),
                            within(10.seconds.scaled),
                        ) {
                            val connection = this
                            connection
                                .openStream {
                                    val sendBuf = connection.bufferFactory.allocate(payload.length.bytes)
                                    try {
                                        sendBuf.writeText(payload, Utf8.Strict)
                                        sendBuf.resetForRead()
                                        assertIs<StreamWrite.Written>(
                                            send.seam.write(sendBuf, policy = Deadline.Within(5.seconds.scaled)),
                                        )
                                    } finally {
                                        sendBuf.freeIfNeeded()
                                    }
                                    receive
                                        .seam
                                        .read(Deadline.Within(5.seconds.scaled)) { it.readText(it.remaining()) }
                                        .getOrElse { throw AssertionError("quic-echo returned no data: $it") }
                                }.getOrElse { throw AssertionError("no stream opened: $it") }
                        }
                    val echoed = connect.getOrElse { throw AssertionError("not connected to quic-echo: $it") }
                    assertTrue(echoed.startsWith(payload), "expected echo of '$payload', got '$echoed'")
                }
            if (!ran) println("[NetworkHarnessTestSuite] harness down — quicEchoAccessor test skipped")
        }

    /**
     * The [NetworkHarnessScope.rst] deterministic peer-close sidecar: after the client's first byte the
     * server sets `SO_LINGER=0` and closes → RST, so a parked read surfaces a `TransportFailure.Closed`
     * (the root module's `pendingReadDuringPeerReset` contract, driven through the accessor).
     *
     * Skip-safe: the `rst` sidecar is Linux-CI-only (`network_mode: host`); absent from the manifest on
     * the macOS/native fixture (and on dev Macs), the block no-ops.
     */
    @Test
    fun rstAccessorSurfacesSocketClosedException() =
        runQuicTest(timeout = 30.seconds) {
            val ran =
                withNetworkHarness {
                    val ep =
                        manifest.scenarioOrNull("rst") ?: run {
                            println("[NetworkHarnessTestSuite] rst sidecar absent — rstAccessor test skipped")
                            return@withNetworkHarness
                        }
                    assertTrue(rst() == ep, "rst() must resolve the manifest's rst endpoint")
                    connectTcp(
                        Dial(ep.host, ep.port),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.withConnectTimeout(5.seconds.scaled),
                    ) {
                        coroutineScope {
                            // Park the read; UNDISPATCHED runs it up to the kernel-side read before returning.
                            val readResult =
                                async<Throwable?>(start = CoroutineStart.UNDISPATCHED) {
                                    try {
                                        readText(5.seconds.scaled)
                                        null
                                    } catch (t: Throwable) {
                                        t
                                    }
                                }
                            // Keep writing 1-byte triggers until the read observes the close (the sidecar
                            // RSTs after the first byte), or our own write hits the closed peer first.
                            while (!readResult.isCompleted) {
                                try {
                                    write(
                                        Deadline.Within(1.seconds.scaled),
                                    ) { writeText("x") }.orReturn { throw it.asWriteException(1.seconds.scaled) }
                                } catch (thrown: TransportException) {
                                    if (thrown.failure !is TransportFailure.Closed) throw thrown
                                    break
                                }
                                yield()
                            }
                            val thrown = readResult.await()
                            assertNotNull(thrown, "expected the parked read to throw after peer reset")
                            assertTrue(
                                (thrown is TransportException && thrown.failure is TransportFailure.Closed),
                                "expected SocketClosedException, got ${thrown::class.simpleName}(${thrown.message})",
                            )
                        }
                    }.orReturn { error("no connection: $it") }
                }
            if (!ran) println("[NetworkHarnessTestSuite] harness down — rstAccessor test skipped")
        }

    /**
     * The [NetworkHarnessScope.blackhole] endpoint answers ARP and accepts the SYN, but an egress `tc`
     * filter drops every TCP packet it sends from its port (the SYN-ACK), so the client retransmits
     * until its connect deadline fires, which every backend answers as `NotOpened(Timeout)`;
     * anything else — a completed connect, or `NoRouteToHostException` from a blackhole that has
     * stopped answering ARP, which is what the first CI run of this test found (PR #501) — fails.
     *
     * Skip-safe: the filter needs `NET_ADMIN` + `tc`; absent from the fixture manifest, the block
     * no-ops.
     */
    @Test
    fun blackholeAccessorConnectTimesOut() =
        runQuicTest(timeout = 30.seconds) {
            val ran =
                withNetworkHarness {
                    if (manifest.scenarioOrNull("blackhole") == null) {
                        println("[NetworkHarnessTestSuite] netem blackhole absent — blackholeAccessor test skipped")
                        return@withNetworkHarness
                    }
                    blackhole { ep ->
                        val deadline = 2.seconds.scaled
                        // A connect that hits its own deadline answers NotOpened(Timeout); a completed connect, or any
                        // other failure (NoRouteToHost from a blackhole that stopped answering ARP, PR #501), fails.
                        connectTcp(
                            Dial(ep.host, ep.port),
                            ClientTls.Plaintext,
                            config = TransportConfig.Default.withConnectTimeout(deadline),
                        ) {
                            // unreachable: the SYN-ACK is dropped, connect times out
                        }.fold(
                            ok = {
                                fail(
                                    "connect to the blackhole ${ep.host}:${ep.port} completed inside $deadline: its SYN-ACK was not dropped",
                                )
                            },
                            no = { why ->
                                assertIs<NotOpened.NoAnswer.Silent>(why, "the blackhole connect failed as $why")
                            },
                        )
                    }
                }
            if (!ran) println("[NetworkHarnessTestSuite] harness down — blackholeAccessor test skipped")
        }
}

/** The latency toxic [NetworkHarnessTestSuite.impairedLatencyRoundTripMeasurablySlower] configures. */
private val IMPAIRED_LATENCY = 200.milliseconds

/** Three quarters of [IMPAIRED_LATENCY]: what the toxic must at least add, with room for scheduler noise. */
private val MIN_ADDED_LATENCY = IMPAIRED_LATENCY * 3 / 4

/** Round-trips measured per path. */
private const val LATENCY_ROUNDS = 5
