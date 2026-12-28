package com.ditchoom.quic.quiche.trace

import com.ditchoom.file.path.FilePath
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.describe
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.edge.ConnectionPhase
import com.ditchoom.quic.quiche.core.edge.CrashSite
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.network.toTraced
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.TimeMark

/**
 * Opt-in capture tap for a quiche-backed QUIC connection — the W3 `TraceRecorder` of
 * RFC_DETERMINISTIC_SIMULATION.md §5/§5.1. A connection with a recorder records its datagrams ([datagrams]) and
 * mirrors its state transitions into the trace. The connectivity tap ([observe]) is caller-wired, since that seam lives above the connection.
 *
 * All timestamps are offsets from one [origin], a monotonic mark; a replay passes its own clock's mark.
 *
 * ## Trace line grammar (version `v1`)
 *
 * One event per line; fields are single-space-delimited; payloads are lowercase hex (the
 * embedded-hex portability pattern — no runtime file IO needed to replay):
 *
 * ```
 * line       := "v1" SP t-nanos SP event
 * t-nanos    := decimal nanoseconds since the recorder's clock origin (monotonic)
 * event      := "DGRAM_OUT" SP len SP path SP hex        ; observation: datagram sent
 *             | "DGRAM_IN"  SP len SP path SP hex        ; input: datagram received
 *             | ("DGRAM_IN_OVERWRITTEN" | "DGRAM_OUT_OVERWRITTEN") SP len SP path
 *                                                        ; observation: a recorded datagram whose
 *                                                        ;   payload was overwritten (core)
 *             | "STATE" SP name [SP detail...]           ; observation: connection phase
 *             | "PATH_STATE" SP phase SP host SP port    ; observation: path state (host "-" / port
 *                                                        ;   0 when the state names no endpoint)
 *             | "ERROR" SP type SP message...            ; input: typed error (class name + message)
 *             | "STATS" SP f1 .. f18                     ; observation: QuicPathStats snapshot, in
 *                                                        ;   declaration order (durations as nanos,
 *                                                        ;   active as 0/1)
 *             | "NET" SP netstate                                       ; input: NetworkState rung
 *             | "NET_GAP" SP dropped                                    ; input: observations lost
 *                                                                       ;   before the NEXT "NET" line
 *             | "NET_CAP" SP mechanism SP resolution                    ; input: MonitorCapability, once
 *             | "LIVENESS" SP (Alive|Dead|Unknown)                      ; input
 *             | "CALL" SP name SP path SP a SP b                         ; observation: a call that changed
 *                                                                       ;   the connection (DriverCall says
 *                                                                       ;   what a and b are); path is the
 *                                                                       ;   path's number, never an address
 *             | "QLOG_UNAVAILABLE" SP path                              ; observation: this build
 *                                                                       ;   has no qlog (shipped engine)
 *             | "QLOG_REFUSED" SP path                                  ; observation: quiche's
 *                                                                       ;   `create_new` open refused
 *             | "TRAFFIC_SECRETS_REFUSED" SP path                       ; observation: the key log
 *                                                                       ;   could not be opened
 *             | "TIMER_FIRED"                                           ; observation: the host ran
 *                                                                       ;   quiche's timeout (core)
 *             | "OP" SP stage SP operation SP id SP stream SP detail SP value
 *                                                                       ; observation: one stage of a
 *                                                                       ;   caller's operation (core)
 * path       := "-" | family ":" port ":" hi-hex ":" lo-hex             ; PathKey
 * netstate   := "Unknown" | "Offline" | "LinkLocal" SP netid | "Routable" SP netid SP internet
 * internet   := "Unobserved" | "Confirmed" | "Pending" | "Limited" | "Blocked:CaptivePortal" | "Blocked:Suspended"
 * mechanism  := "PlatformSignalled" | "Static" | "Unknown" | "Polled(" nanos ")"
 * resolution := "RouteAndInternet" | "RouteOnly" | "LinkOnly" | "Asserted"
 * netid      := "Unidentified" | "KindOnly:" kind | "Link:" kind ":" handle
 * kind       := "Wifi" | "Cellular" | "Ethernet"
 *             | "Vpn(" [kind ("," kind)*] ")" | "Other(" escaped-label ")"
 * ```
 *
 * `detail`/`message` are the line's tail (may contain spaces; newlines are flattened). The
 * `Other(...)` label is %-escaped so no `kind` ever contains a delimiter. [TraceEvent.parse]
 * decodes lines back into [TraceEvent]s; `parse(e.toString()) == e` holds for every event type. A kind it does not know, from a
 * newer recorder, is a [TraceEvent.Unrecognized]: `v1` grows by kinds, never by fields of one it has.
 */
internal class QuicTraceRecorder(
    private val sink: RecorderSink,
    private val origin: TimeMark,
) {
    /** Offset from the recorder's single clock origin — a Duration, matching [TraceEvent.at]. */
    internal fun now(): Duration = origin.elapsedNow()

    /** See [RecorderSink.flush]. */
    suspend fun flush() {
        sink.flush()
    }

    /** The connection ended: see [RecorderSink.hurry]. */
    fun hurry() = sink.hurry()

    /** Emit one pre-stamped [event] to the sink. The sink owns serialization ([TraceEvent.toString]). */
    fun record(event: TraceEvent) {
        sink.emit(event)
    }

    /** Where a connection to [peer] records its datagrams. */
    fun datagrams(peer: PathKey): DatagramTrace = sink.datagrams(peer)

    /**
     * Record a connection's phase change (STATE). [TraceEvent.State.name] is the phase's
     * **qualified** class name so an obfuscated Android-release trace retraces against `mapping.txt`.
     * [crash] is where the end was thrown, where [state] is one that was.
     */
    internal fun connectionState(
        state: ConnectionPhase,
        crash: CrashSite,
    ) {
        val detail =
            when (state) {
                is ConnectionPhase.Handshaking -> null
                is ConnectionPhase.Established -> state.applicationProtocol.name
                // The end itself, side first: the trace is the artifact someone reads after the fact.
                is ConnectionPhase.Closed ->
                    when (crash) {
                        CrashSite.None -> state.end.describe()
                        CrashSite.Processing, CrashSite.Caller, CrashSite.Loop -> "${state.end.describe()}, in $crash"
                    }
            }
        record(TraceEvent.State(now(), state::class.qualifiedName ?: "Unknown", detail))
    }

    /** Record a `NetworkMonitor.state` emission (NET) — the whole state, identity included. */
    fun networkState(state: NetworkState) {
        record(TraceEvent.Net(now(), state.toTraced()))
    }

    /** Record the monitor's [MonitorCapability] (NET_CAP), once — it never changes. */
    fun networkCapability(capability: MonitorCapability) {
        record(TraceEvent.NetCapability(now(), capability.toTraced()))
    }

    /**
     * Record that quiche refused to open this connection's qlog at [path] (QLOG_REFUSED) — the
     * `create_new` guard found a file already there, or a missing directory. Diagnostics only: the
     * connection runs on unaffected, but a refused qlog is otherwise visible only on stdout, so a
     * walk's own replay trace would carry no evidence a connection ran with no frame-level capture.
     */
    fun qlogRefused(path: FilePath) {
        record(TraceEvent.QlogRefused(now(), path))
    }

    /**
     * Record that this connection asked for a qlog at [path] and the library has none (QLOG_UNAVAILABLE): the shipped QUIC
     * engine is built without qlog, and only the diagnostic library writes one. Distinct from [qlogRefused], where qlog exists
     * and one path could not be opened. The connection runs on unaffected.
     */
    fun qlogUnavailable(path: FilePath) {
        record(TraceEvent.QlogUnavailable(now(), path))
    }

    /** Record that quiche could not open this connection's TLS key log at [path] (TRAFFIC_SECRETS_REFUSED). */
    fun trafficSecretsRefused(path: FilePath) {
        record(TraceEvent.TrafficSecretsRefused(now(), path))
    }

    /**
     * Record [monitor]'s capability (NET_CAP), then collect its `state` flow into the trace (NET),
     * including the current value, until [scope] is cancelled. Returns the collector [Job].
     *
     * **One collector**, which is what makes the recorded stream monotonic: the two-flow version this
     * replaced launched a collector per flow, so two independently-stamped streams interleaved by
     * scheduling rather than by time (RFC_NETWORK_REACHABILITY §1.2).
     */
    fun observe(
        monitor: NetworkMonitor,
        scope: CoroutineScope,
    ): Job =
        scope.launch(CoroutineName("quic-trace/network-observer")) {
            networkCapability(monitor.capability)
            monitor.state.collect { networkState(it) }
        }
}

/** Takes a connection's datagrams for its trace, each while its bytes are there: the call is over before they are used again. */
internal fun interface DatagramTrace {
    fun datagram(
        direction: TraceDirection,
        atNanos: Long,
        bytes: NativeBytes,
        offset: Int,
        length: Int,
    )
}
