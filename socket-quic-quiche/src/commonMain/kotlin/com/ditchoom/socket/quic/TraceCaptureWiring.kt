package com.ditchoom.socket.quic

import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.quic.trace.OffLoopTraceSink
import com.ditchoom.socket.quic.trace.QuicTraceCapture
import com.ditchoom.socket.quic.trace.QuicTraceRecorder
import com.ditchoom.socket.quic.trace.TraceCapture
import com.ditchoom.socket.quic.trace.record
import kotlinx.coroutines.CoroutineScope

/*
 * Translates the public capture opt-in (QuicOptions.trace) into the recorder a connection or server writes to.
 */

/**
 * Build the opt-in [QuicTraceRecorder] for [quicOptions], or `null` when capture is off. The
 * recorder reads one monotonic clock, so every trace timestamp shares it.
 */
internal fun traceRecorderFor(quicOptions: QuicOptions): TraceCapture =
    quicOptions.trace?.let {
        val connection = it.captureFor()
        // The sink is application code: it is called off the transport's threads, never on a loop.
        val sink = OffLoopTraceSink(connection.sink)
        TraceCapture.On(QuicTraceRecorder(sink), connection.qlog, connection.trafficSecrets)
    } ?: TraceCapture.Off

/**
 * Client-side connectivity tap (RFC §5.1): when the capture opt-in asked for network observations,
 * record [monitor]'s capability once (NET_CAP), then collect its single `state` flow into [recorder] for
 * the connection's lifetime (NET — one collector, so the recorded stream is time-ordered rather than
 * scheduling-interleaved). [scope] is the connection itself (every `QuicScope` is a
 * [CoroutineScope]), so the collector is cancelled when the connection closes.
 *
 * [monitor] is the connection's **own** resolved monitor, passed in rather than read from a field on
 * [QuicTraceCapture]: a second monitor — one for auto-migration, one for the trace — would give a
 * capture whose NET lines index an observation stream nothing else in the connection has seen.
 *
 * No-op when capture is off or the capture did not ask for observations. The server bind path never
 * calls this at all (a server has no local client network path to observe).
 */
internal fun wireClientConnectivityTap(
    quicOptions: QuicOptions,
    capture: TraceCapture,
    scope: CoroutineScope,
    monitor: NetworkMonitor,
) {
    if (quicOptions.trace?.recordNetworkObservations != true) return
    capture.record { it.observe(monitor, scope) }
}
