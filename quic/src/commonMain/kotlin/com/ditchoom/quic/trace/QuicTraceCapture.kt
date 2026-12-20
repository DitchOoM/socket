package com.ditchoom.quic.trace

import com.ditchoom.outcome.Value
import com.ditchoom.trace.TraceSink

/**
 * Consumer opt-in for capturing a QUIC connection's deterministic-replay trace — the public door to
 * the `QuicTraceRecorder` (RFC_DETERMINISTIC_SIMULATION.md §5, v1 grammar). Set
 * [com.ditchoom.quic.QuicOptions.trace] to enable capture on a connection or server; the
 * production default is `null`, which is byte-identical to the pre-capture path (zero cost).
 *
 * When set, the QUIC engine wraps the connection's `UdpChannel`s in the recording decorator
 * (DGRAM_OUT / DGRAM_IN), mirrors state / path / close-error transitions, and polls path-stats on
 * the driver's timer wake — all encoded onto the sink [captureFor] mints for that connection.
 *
 * **One capture = one connection.** The v1 trace grammar carries no connection identifier and each
 * connection records against its own clock origin, so a single sink is meant to receive exactly one
 * connection's lines for a clean, replayable trace. [captureFor] is therefore a **factory**, invoked
 * once per captured connection: return a *fresh* [QuicConnectionCapture] each call (a new file, a new
 * buffer) and concurrent connections stay isolated and independently replayable. It mints the
 * connection's [QlogTarget] in the same call, so a consumer that also wants quiche's own frame-level
 * record names the two records together — `conn-0007.trace` beside `conn-0007.sqlog` — from one
 * sequence number it owns. [sharing], which takes a single
 * [com.ditchoom.trace.TraceSink], is the opposite choice on purpose — it hands the
 * *same* sink to every connection (log-sink semantics), fine for one connection or for aggregate
 * diagnostics but not for per-connection replay.
 *
 * A server bind invokes [captureFor] **once per accepted
 * connection**, so each accepted connection records onto its own sink — per-connection, independently
 * replayable server traces (this is what makes deterministic *server* replay possible). Return a
 * fresh capture per call, exactly as for the client; a factory that hands back one shared sink (the
 * single-[com.ditchoom.trace.TraceSink] convenience) instead interleaves every
 * accepted connection onto it — aggregate diagnostics, not per-connection replay. On the core server the factory runs
 * off the server's loop while the accepted connection is already being served, so a factory that blocks or throws delays
 * no connection. The sink it returns receives that connection's events from the first: up to 1,024 are held until the
 * factory returns, and past that the oldest are dropped and declared with one overflow `TraceEvent.Drop`. A factory that
 * throws leaves its connection untraced. The qlog and traffic-secrets targets it names are not opened for an accepted
 * connection, since quiche opens both before the connection's first datagram; the environment's directories still apply.
 *
 * @property captureFor mints the [QuicConnectionCapture] for a captured connection. Called once per
 *   connection — the client `connect`, or each accepted connection on a server `bind` — so return a
 *   fresh one per call for independent, replayable traces. The consumer owns the trace's IO (append
 *   to a file, ship over the network, buffer in memory) so capture stays platform-free; the qlog's IO
 *   is quiche's, which is why that half is a path. Each returned sink may be called from several
 *   coroutines over its life — treat it like a log sink. It is never called on the transport's own
 *   threads: events are queued as they are recorded and delivered, one at a time and in recording order
 *   across every connection, from the application's dispatcher (`Dispatchers.IO` on JVM/Android), so a
 *   sink may block. If delivery falls more than 65,536 events behind, the oldest queued are lost, and
 *   the sink then receives one `TraceEvent.Drop` of type
 *   `com.ditchoom.quic.quiche.trace.OffLoopTraceSink.Overflow` saying how many, before its next event.
 *   Delivery trails recording slightly; a connection's close waits up to 5 s for its events to arrive.
 * @property networkObservations whether the connection's network observations are recorded into the trace; see
 *   [NetworkObservations]. Liveness (LIVENESS) is captured separately via `QuicTraceRecorder.wrap`, wired at the transport seam
 *   that drives probes ([com.ditchoom.transport.Liveness]): that seam lives above the engine.
 * @property qlog whether [captureFor] names a [QlogTarget.Budgeted] target, declared up front so a connect or serve that
 *   cannot write one is refused before the factory is asked for anything; see [QlogDeclaration].
 */
@Value
class QuicTraceCapture private constructor(
    val captureFor: () -> QuicConnectionCapture,
    val qlog: QlogDeclaration,
    val networkObservations: NetworkObservations,
) {
    /** This capture with the connection's network observations [recorded] as named; see [networkObservations]. */
    fun withNetworkObservations(recorded: NetworkObservations): QuicTraceCapture = QuicTraceCapture(captureFor, qlog, recorded)

    companion object {
        /**
         * Every captured connection records onto the one [sink] (log-sink semantics). Correct for a single connection or for
         * aggregate server diagnostics; for per-connection replay across concurrent connections use [perConnection] or
         * [minting]. No qlog is named, and network observations are [NetworkObservations.Omitted].
         */
        fun sharing(sink: TraceSink): QuicTraceCapture =
            QuicTraceCapture({ QuicConnectionCapture(sink) }, QlogDeclaration.NotBudgeted, NetworkObservations.Omitted)

        /**
         * The trace-only factory form: [sinkFor] mints a fresh sink per connection and no qlog is named
         * ([QlogTarget.Off]). Network observations are [NetworkObservations.Omitted].
         */
        fun perConnection(sinkFor: () -> TraceSink): QuicTraceCapture =
            QuicTraceCapture({ QuicConnectionCapture(sinkFor()) }, QlogDeclaration.NotBudgeted, NetworkObservations.Omitted)

        /**
         * [captureFor] mints each connection's whole [QuicConnectionCapture], the qlog target included; [qlog] declares whether
         * it names a [QlogTarget.Budgeted] one. Network observations are [NetworkObservations.Omitted].
         */
        fun minting(
            captureFor: () -> QuicConnectionCapture,
            qlog: QlogDeclaration,
        ): QuicTraceCapture = QuicTraceCapture(captureFor, qlog, NetworkObservations.Omitted)
    }
}

/**
 * Whether a [QuicTraceCapture] writes the connection's network observations (NET / NET_CAP) into the trace alongside its QUIC
 * traffic. The monitor recorded is **the connection's own**, the one [com.ditchoom.quic.QuicOptions.networkMonitor] resolves, so
 * a captured trace, an automatic migration, and [com.ditchoom.quic.NetworkAtClose] all describe the same observation stream.
 * Ignored on a server bind: a server has no local client network path to observe.
 */
sealed interface NetworkObservations {
    /** The network observations are written into the trace. */
    data object Recorded : NetworkObservations

    /** The trace carries the connection's QUIC traffic only. */
    data object Omitted : NetworkObservations
}

/**
 * Whether a [QuicTraceCapture]'s factory names a [QlogTarget.Budgeted] target, so a connect or serve that cannot write one
 * is refused before the factory is asked for anything. A factory that names a budgeted target after declaring
 * [NotBudgeted] gets no qlog for that connection: a client's connect is refused, and a server counts the refusal.
 */
sealed interface QlogDeclaration {
    /** No capture the factory returns names a [QlogTarget.Budgeted] target. */
    data object NotBudgeted : QlogDeclaration

    /** The factory names a [QlogTarget.Budgeted] target. */
    data object Budgeted : QlogDeclaration
}
