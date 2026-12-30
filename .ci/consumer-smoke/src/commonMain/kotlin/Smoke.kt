package consumer.smoke

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkInterfaceInfo
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.listNetworkInterfaces
import com.ditchoom.network.networkId
import com.ditchoom.network.open
import com.ditchoom.network.shared
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlin.time.Duration.Companion.seconds

/**
 * Touches the published API surface a real consumer uses, on EVERY declared target. Compiling this
 * in commonMain is already stronger than dependency resolution — it catches an API that resolves but
 * does not compile. [connectAndGet] additionally references [connectHttp3], which on Kotlin/Native
 * pulls the whole QUIC backend (http3 → quic → its cinterop → libquiche.a):
 * linking a K/N test binary that reaches it is what turns a missing/undistributed static lib into the
 * link-time undefined-symbol failure it really is, rather than letting it slip past resolution.
 */
object Smoke {
    /** Not checked on purpose: nothing is dialled. An app writes this opt-in too, or its code does not compile. */
    @OptIn(InsecureTlsApi::class)
    fun apiSurface(): QuicClientOptions =
        QuicClientOptions.Default
            .withCertificateCheck(
                QuicCertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    // A consumer opts in explicitly: the http family is @ExperimentalHttpApi until its 1.0 bar (http-core/build.gradle.kts).

    /** Never asserted on here — its purpose is to make the full QUIC/H3 stack reachable for the K/N linker. */
    @OptIn(ExperimentalHttpApi::class)
    suspend fun connectAndGet(
        host: String,
        port: Int,
    ): Int =
        connectHttp3(
            Quiche,
            Origin.Https(host, port),
            apiSurface(),
            TransportConfig.Default.withBufferFactory(BufferFactory.deterministic()).withConnectTimeout(5.seconds),
        ) {
            val r = request(Http3Request(method = Method.Get, authority = Authority(host), path = RequestTarget("/")))
            try {
                r.status.code
            } finally {
                r.close()
            }
        }.getOrElse { -1 }

    /**
     * What an app does first with the HTTP client: one owner, one client, one call that decodes the answer as text. Compiled on every
     * declared target (it is reached from the K/N link gate too); [HttpResult] is its own case for each status, so nothing here throws
     * because of the network.
     */
    @OptIn(ExperimentalHttpApi::class)
    suspend fun httpGet(url: String): String =
        connectionScope {
            when (val answer = httpClient().get(url, Bodies.Text)) {
                is HttpResult.Success -> answer.value
                else -> answer.toString()
            }
        }

    /**
     * Network awareness, reached through `com.ditchoom:quic` **alone** (the core `socket` no longer brings it) — note that no
     * `com.ditchoom:network-monitor` dependency is declared in this project's build file, deliberately.
     *
     * Since issue #269 every [NetworkMonitor], [NetworkMonitor.Companion.open] and
     * [listNetworkInterfaces] lives in that separate published module, re-exported over quic's
     * `api` edge. Two things only an external consumer can prove, and neither is exercised by the
     * source-built lanes (where it is a *project* dependency):
     *
     * 1. quic's published POM/module metadata carries `network-monitor` at **compile** scope, so this
     *    file compiles on every declared target without naming it.
     * 2. On Kotlin/Native the Apple `NWPathMonitor` + `getifaddrs` helpers and the Linux netlink
     *    helpers must actually be embedded in the published cinterop klibs. Reaching [open] and
     *    [listNetworkInterfaces] from a linked test binary is the same Gap-A shape the `quiche_*`
     *    symbols get: `ld64` has no `--unresolved-symbols=ignore`, so a helper left out of the
     *    published klib fails the Apple link rather than surviving to runtime.
     *
     * Returns a description rather than asserting: the values are host-dependent (a CI runner's
     * interface set and rung are whatever they are), and the point is reaching the calls at all.
     */
    suspend fun networkAwareness(): String {
        val interfaces: List<NetworkInterfaceInfo> = listNetworkInterfaces()
        val firstIndex: InterfaceIndex? = interfaces.firstOrNull()?.index

        // shared() is the entry point real consumers use (QUIC auto-migration reads it). It is
        // a process-wide singleton by contract, so it is deliberately NOT closed here.
        val shared: NetworkMonitor = NetworkMonitor.shared()
        val sharedCapability: MonitorCapability = shared.capability

        // open() constructs a fresh, caller-owned monitor — this one we do close.
        val monitor: NetworkMonitor = NetworkMonitor.open()
        return try {
            val state: NetworkState = monitor.state.value
            val id: NetworkId = state.networkId
            "interfaces=${interfaces.size} firstIndex=${firstIndex?.value} " +
                "state=$state id=$id capability=${monitor.capability} shared=$sharedCapability"
        } finally {
            monitor.close()
        }
    }
}
