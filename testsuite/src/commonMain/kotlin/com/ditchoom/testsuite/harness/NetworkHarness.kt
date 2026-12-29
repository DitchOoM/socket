package com.ditchoom.testsuite.harness

import com.ditchoom.testkit.fault.FaultSchedule
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Default controller endpoint — `CONTROLLER_PORT` in `test-harness/harness.env`. */
const val DEFAULT_CONTROLLER_HOST: String = "127.0.0.1"
const val DEFAULT_CONTROLLER_PORT: Int = 14100

/**
 * Consumer entry point to the container harness control plane
 * (RFC_DETERMINISTIC_SIMULATION §7).
 *
 * Fetches the scenario manifest from the harness controller's `GET /describe`, then
 * runs [block] with a [NetworkHarnessScope] that resolves scenarios to typed
 * [HarnessEndpoint]s and provisions impairments through toxiproxy — plain
 * `commonTest` code, no docker CLI, no platform-specific test code:
 *
 * ```kotlin
 * withNetworkHarness {
 *     val echoed = roundTrip(echo(), "hello")           // plain TCP echo
 *     tls(TlsScenario.EXPIRED)                          // typed cert-matrix endpoint
 *     impaired(latency = 200.milliseconds) { proxy ->   // +200 ms via toxiproxy
 *         roundTrip(proxy, "slow")
 *     }
 * }
 * ```
 *
 * **Skip-on-unreachable, never flaky-fail** (the `isHarnessAvailable()` /
 * `QuicPublicEndpointInteropTests` idiom): when the controller can't be reached, or
 * returns something unparsable, [block] is skipped, a single loud line is printed,
 * and `false` is returned — the harness being down (no docker, Windows CI,
 * `HARNESS_DISABLED=true`) must never fail a consumer's suite. Exceptions thrown by
 * [block] itself (real assertion failures) always propagate.
 *
 * Runs on every :testsuite target (JVM/Android/Linux/Apple) — the control
 * transport is the library's own [com.ditchoom.tcp.TcpConnection]. Browser targets
 * are future work (no js/wasmJs target on this module today; the controller already
 * serves CORS headers so a `fetch`-based transport can slot in).
 *
 * @return `true` if the manifest resolved and [block] ran; `false` if skipped.
 */
suspend fun withNetworkHarness(
    controllerHost: String = DEFAULT_CONTROLLER_HOST,
    controllerPort: Int = DEFAULT_CONTROLLER_PORT,
    block: suspend NetworkHarnessScope.() -> Unit,
): Boolean {
    val manifest =
        try {
            val (code, body) =
                harnessHttpExchange(
                    host = controllerHost,
                    port = controllerPort,
                    method = "GET",
                    path = "/describe",
                    connectTimeout = 2.seconds,
                )
            if (code !in 200..299) {
                println(
                    "[withNetworkHarness] controller at http://$controllerHost:$controllerPort/describe " +
                        "returned HTTP $code — skipping harness scenarios",
                )
                return false
            }
            HarnessManifest.parse(body, defaultHost = controllerHost)
        } catch (t: Throwable) {
            println(
                "[withNetworkHarness] harness controller unreachable at " +
                    "http://$controllerHost:$controllerPort/describe — skipping harness scenarios " +
                    "(${t.message})",
            )
            return false
        }
    NetworkHarnessScope(controllerHost, manifest).block()
    return true
}

/** How long taking a toxic or a schedule down may take, when the test that put it up was cancelled. */
private val CLEAN_UP_WITHIN = 10.seconds

/**
 * Scoped accessors over a resolved [HarnessManifest]. Obtained via
 * [withNetworkHarness]; every endpoint comes from the controller's manifest, never
 * from build-time constants.
 */
class NetworkHarnessScope internal constructor(
    val controllerHost: String,
    val manifest: HarnessManifest,
) {
    /** Plain TCP echo (socat `EXEC:cat`). The cheapest end-to-end round-trip. */
    fun echo(): HarnessEndpoint = manifest.scenario("echo")

    /** HTTP/1.1 (nginx): `/get` → `ok`, `/json`, `/large`, CORS-permissive. */
    fun http(): HarnessEndpoint = manifest.scenario("http")

    /** TLS cert-matrix vhost for [scenario] (valid / expired / wrong-host / …). */
    fun tls(scenario: TlsScenario): HarnessEndpoint = manifest.scenario(scenario.manifestKey)

    /** QUIC echo server (UDP) — the harness replacement for public QUIC hosts. */
    fun quicEcho(): HarnessEndpoint = manifest.scenario("quic-echo")

    /**
     * Plain UDP datagram echo (`socat UDP-RECVFROM … EXEC:cat`) — the datagram analogue of [echo], a
     * clean (unimpaired) round-trip endpoint for `:udp`'s `UdpSocket`. For faults, front it with
     * [impairedUdp].
     */
    fun udpEcho(): HarnessEndpoint = manifest.scenario("udp-echo")

    /**
     * Deterministic peer-close sidecar: after the client's first byte, the server
     * sets `SO_LINGER=0` and closes → RST. The test controls *when* by *when* it
     * writes (see the root module's `pendingReadDuringPeerReset` consumer).
     */
    fun rst(): HarnessEndpoint = manifest.scenario("rst")

    /**
     * The blackhole endpoint: ARP answered, SYN accepted, the SYN-ACK (egress TCP from
     * its port) dropped, so connects retransmit until their deadline fires. No
     * provisioning needed — exposed in block form for API symmetry with
     * [impaired]/[peerReset].
     */
    suspend fun blackhole(block: suspend (HarnessEndpoint) -> Unit) {
        block(manifest.scenario("blackhole"))
    }

    /**
     * Run [block] against a toxiproxy-fronted echo endpoint with [latency] (±
     * [jitter]) added to every downstream chunk. The proxy is (re)provisioned
     * through the toxiproxy control API and its toxics are cleared afterwards, so
     * scenarios are isolated.
     */
    suspend fun impaired(
        latency: Duration,
        jitter: Duration? = null,
        block: suspend (HarnessEndpoint) -> Unit,
    ) {
        val (client, tox) = provisionEchoProxy()
        client.addLatencyToxic(
            proxy = ECHO_PROXY,
            latencyMs = latency.inWholeMilliseconds,
            jitterMs = jitter?.inWholeMilliseconds ?: 0,
        )
        try {
            block(HarnessEndpoint(tox.host, tox.echo))
        } finally {
            // Also when the test was cancelled: a toxic left installed would reach the next test.
            // cancellation-ok: inside NonCancellable
            withContext(NonCancellable) { withTimeoutOrNull(CLEAN_UP_WITHIN) { runCatching { client.clearToxics(ECHO_PROXY) } } }
        }
    }

    /**
     * Run [block] against a toxiproxy-fronted echo endpoint that RSTs the connection
     * on the next packet through the proxy (`reset_peer`, timeout 0). For the
     * *deterministic single-byte-triggered* variant use the [rst] sidecar instead.
     */
    suspend fun peerReset(block: suspend (HarnessEndpoint) -> Unit) {
        val (client, tox) = provisionEchoProxy()
        client.addResetPeerToxic(proxy = ECHO_PROXY, timeoutMs = 0)
        try {
            block(HarnessEndpoint(tox.host, tox.echo))
        } finally {
            // Also when the test was cancelled: a toxic left installed would reach the next test.
            // cancellation-ok: inside NonCancellable
            withContext(NonCancellable) { withTimeoutOrNull(CLEAN_UP_WITHIN) { runCatching { client.clearToxics(ECHO_PROXY) } } }
        }
    }

    /**
     * Run [block] against a `udp-toxi`-fronted UDP echo endpoint, impairing the two datagram legs with
     * [clientToServer] (client→echo) and [serverToClient] (echo→client) — the Tier-C twin of the
     * in-process [com.ditchoom.socket.udp] `ImpairedDatagramPipe`. The same [FaultSchedule] drives both
     * tiers (via the shared codec + engine), so a schedule that reproduces bit-for-bit in Tier-A
     * reproduces on the wire here.
     *
     * The relay is (re)provisioned through the `udp-toxi` control API and its schedules are cleared
     * afterwards, so scenarios stay isolated. The endpoint handed to [block] is the relay's data-plane
     * UDP port — send `:udp` datagrams there and they are impaired on the way to `udp-echo` and
     * back.
     */
    suspend fun impairedUdp(
        clientToServer: FaultSchedule,
        serverToClient: FaultSchedule = FaultSchedule.CLEAN,
        block: suspend (HarnessEndpoint) -> Unit,
    ) {
        val (client, relay) = provisionUdpRelay()
        client.setSchedule(SUITE_UDP_RELAY, RelayDirection.ClientToServer, clientToServer)
        client.setSchedule(SUITE_UDP_RELAY, RelayDirection.ServerToClient, serverToClient)
        try {
            block(HarnessEndpoint(relay.host, relay.data))
        } finally {
            // Also when the test was cancelled: a toxic left installed would reach the next test.
            // cancellation-ok: inside NonCancellable
            withContext(NonCancellable) { withTimeoutOrNull(CLEAN_UP_WITHIN) { runCatching { client.clearSchedules(SUITE_UDP_RELAY) } } }
        }
    }

    /**
     * Run [block] against a `udp-toxi`-fronted **QUIC** endpoint, impairing the two datagram legs with
     * [clientToServer] (client→server) and [serverToClient] (server→client).
     *
     * The datagram-level twin of [impairedUdp], pointed at `quic-echo` instead of `udp-echo` — which is
     * all it takes, because the relay is transport-agnostic: it moves datagrams and QUIC is datagrams.
     * What that buys is the first end-to-end interop cell in this repository where **our client talks to
     * our server across a lossy path**, rather than either an in-process pipe or a clean loopback.
     *
     * ⚠️ Impairing QUIC is not impairing UDP with a different port number. A dropped datagram here is a
     * lost QUIC packet, so loss is absorbed by loss recovery and shows up as latency rather than as a
     * failed read, and a schedule harsh enough to break an echo may instead break the *handshake* — a
     * different failure with a different meaning. Assert on what the connection did, not on individual
     * datagrams.
     *
     * ⚠️ Its own relay name and listen port ([SUITE_QUIC_RELAY], the [QUIC_RELAY_SCENARIO] endpoint):
     * one listen port cannot host two relays, so sharing [impairedUdp]'s would make the two suites
     * mutually exclusive and they would only discover that as a flake when they happened to overlap.
     */
    suspend fun impairedQuic(
        clientToServer: FaultSchedule,
        serverToClient: FaultSchedule = FaultSchedule.CLEAN,
        block: suspend (HarnessEndpoint) -> Unit,
    ) {
        val (client, quicRelay) = provisionQuicRelay()
        client.setSchedule(SUITE_QUIC_RELAY, RelayDirection.ClientToServer, clientToServer)
        client.setSchedule(SUITE_QUIC_RELAY, RelayDirection.ServerToClient, serverToClient)
        try {
            block(quicRelay)
        } finally {
            // Also when the test was cancelled: a toxic left installed would reach the next test.
            // cancellation-ok: inside NonCancellable
            withContext(NonCancellable) { withTimeoutOrNull(CLEAN_UP_WITHIN) { runCatching { client.clearSchedules(SUITE_QUIC_RELAY) } } }
        }
    }

    /**
     * What the QUIC relay's legs did during the enclosing [impairedQuic] block.
     *
     * The discriminator an impairment test otherwise lacks: a successful echo proves the connection
     * survived, not that anything was ever dropped, so without this a relay silently defaulting to
     * CLEAN passes every assertion. Read it inside the block, before the schedules are cleared.
     */
    suspend fun quicRelayStats(): RelayStats {
        val relay =
            manifest.udpToxi
                ?: throw HarnessUnavailable(HarnessUnavailable.Reason.UdpToxiNotInManifest)
        return UdpToxiClient(relay.host, relay.api).relayStats(SUITE_QUIC_RELAY)
    }

    /**
     * Upsert the QUIC relay (its own name and data port, schedules cleared) and return the control
     * client + ports. Upstream is the compose service address ([QUIC_ECHO_UPSTREAM]) — resolvable from
     * *inside* the harness network, where `udp-toxi` runs.
     */

    private suspend fun provisionQuicRelay(): Pair<UdpToxiClient, HarnessEndpoint> {
        val relay =
            manifest.udpToxi
                ?: throw HarnessUnavailable(HarnessUnavailable.Reason.UdpToxiNotInManifest)
        // Its own scenario key, NOT a field on udp-toxi. A required field there would make a controller
        // that predates it report no udp-toxi at all, which disables `impairedUdp` — an existing,
        // unrelated suite — for a QUIC-only addition. Scenario absence is the manifest's own primitive
        // for "this runtime does not have it", and it is per-scenario for exactly this reason.
        val quicRelay = manifest.scenario(QUIC_RELAY_SCENARIO)
        val client = UdpToxiClient(relay.host, relay.api)
        client.upsertRelay(name = SUITE_QUIC_RELAY, listenPort = quicRelay.port, upstream = QUIC_ECHO_UPSTREAM)
        return client to quicRelay
    }

    /**
     * Upsert the suite UDP relay (bound to its own data port, schedules cleared) and return the control
     * client + ports. The upstream uses the compose service address ([UDP_ECHO_UPSTREAM]) — resolvable
     * from *inside* the harness network, where `udp-toxi` runs.
     */
    private suspend fun provisionUdpRelay(): Pair<UdpToxiClient, UdpToxiPorts> {
        val relay =
            manifest.udpToxi
                ?: throw IllegalStateException(
                    "harness manifest has no 'udp-toxi' scenario — UDP impairments unavailable on this runtime",
                )
        val client = UdpToxiClient(relay.host, relay.api)
        client.upsertRelay(name = SUITE_UDP_RELAY, listenPort = relay.data, upstream = UDP_ECHO_UPSTREAM)
        return client to relay
    }

    /**
     * Upsert the echo proxy (fresh, enabled, toxic-free) and return the control
     * client + ports. The upstream uses the compose service address ([ECHO_UPSTREAM])
     * — resolvable from *inside* the harness network, where toxiproxy lives.
     */
    private suspend fun provisionEchoProxy(): Pair<ToxiproxyClient, ToxiproxyPorts> {
        val tox =
            manifest.toxiproxy
                ?: throw IllegalStateException(
                    "harness manifest has no 'toxiproxy' scenario — impairments unavailable on this runtime",
                )
        val client = ToxiproxyClient(tox.host, tox.api)
        client.upsertProxy(name = ECHO_PROXY, listen = "0.0.0.0:${tox.echo}", upstream = ECHO_UPSTREAM)
        return client to tox
    }

    private companion object {
        /**
         * Deliberately NOT the root module's `"echo"` proxy: the root tests and this
         * suite run in parallel Gradle test tasks against one toxiproxy, and toxics /
         * enable-disable on a shared proxy would bleed between them. Own name + own
         * listen port (`manifest.toxiproxy.echo`, pinned by `TOXIPROXY_SUITE_ECHO_PORT`)
         * → fully isolated proxy state.
         */
        const val ECHO_PROXY = "suite-echo"

        /** Compose-internal address of the echo upstream (toxiproxy resolves it in-network). */
        const val ECHO_UPSTREAM = "echo:14000"

        /**
         * The suite's own `udp-toxi` relay name — isolated (own name + own data port, pinned by
         * `UDP_TOXI_SUITE_PORT`) from any relay a parallel test-task family provisions, the datagram
         * twin of [ECHO_PROXY].
         */
        const val SUITE_UDP_RELAY = "suite-udp"

        /** Compose-internal address of the UDP echo upstream (udp-toxi resolves it in-network). */
        const val UDP_ECHO_UPSTREAM = "udp-echo:14434"

        /** The QUIC relay's name, distinct from [SUITE_UDP_RELAY] so their schedules never collide. */
        const val SUITE_QUIC_RELAY = "suite-quic"

        /**
         * `quic-echo`'s address **inside** the harness network — the relay dials it from there, so this
         * is the compose service name, never `HARNESS_HOST`.
         */
        const val QUIC_ECHO_UPSTREAM = "quic-echo:14433"

        /**
         * The QUIC relay's data plane, as its **own** manifest scenario rather than a field on
         * `udp-toxi`. A required field there would make a controller predating it report no udp-toxi at
         * all, disabling [impairedUdp] — an existing, unrelated suite — for a QUIC-only addition.
         */
        const val QUIC_RELAY_SCENARIO = "udp-toxi-quic"
    }
}
