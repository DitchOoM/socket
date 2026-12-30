package com.ditchoom.quic.quiche

import com.ditchoom.io.Clocks
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.TraceMemory
import com.ditchoom.quic.quiche.trace.backIfThrows
import com.ditchoom.quic.quiche.trace.letGo
import com.ditchoom.quic.quiche.trace.record
import com.ditchoom.quic.trace.NetworkObservations
import com.ditchoom.quic.trace.QuicTraceCapture
import kotlinx.coroutines.CoroutineScope

/*
 * Translates the public capture opt-in (QuicOptions.trace) into the recorder a connection or server writes to.
 */

/** Nobody records under what was made. */
internal fun TraceMemory.Made<TraceCapture>.letGo() =
    when (this) {
        is TraceMemory.Made.Ok -> value.letGo()
        is TraceMemory.Made.Refused -> Unit
    }

/**
 * The [QuicTraceRecorder] [quicOptions] ask for, or [TraceCapture.Off] when capture is off, with its caller's part in the
 * capture's memory, taken before the application's factory is asked for anything. The connection's buffer factory is no part of this:
 * a recording may wait for a stuck sink after its connection closed. The
 * recorder reads one monotonic clock, so every trace timestamp shares it.
 */
internal fun traceRecorderFor(
    quicOptions: QuicOptions,
    clocks: Clocks,
): TraceMemory.Made<TraceCapture> =
    when (val trace = quicOptions.trace) {
        is Tracing.Off -> TraceMemory.Made.Ok(TraceCapture.Off)
        is Tracing.Captured ->
            when (val made = TraceMemory.of(trace.capture.writes, clocks)) {
                is TraceMemory.Made.Refused -> made
                is TraceMemory.Made.Ok ->
                    made.value.backIfThrows {
                        val connection = trace.capture.captureFor()
                        val recorder = QuicTraceRecorder(made.value.sinkFor(connection.sink), clocks.marks.markNow())
                        TraceMemory.Made.Ok(
                            TraceCapture.On(recorder, connection.qlog, connection.trafficSecrets, made.value, trace.capture.writes),
                        )
                    }
            }
    }

/**
 * Client-side connectivity tap (RFC §5.1): when the capture opt-in asked for network observations,
 * record [monitor]'s capability once (NET_CAP), then collect its single `state` flow into [recorder] for
 * the connection's lifetime (NET — one collector, so the recorded stream is time-ordered rather than
 * scheduling-interleaved). [scope] is the connection's own, so the collector is cancelled when the connection closes.
 *
 * [monitor] is the connection's **own** resolved monitor, passed in rather than read from a field on
 * [QuicTraceCapture]: a second monitor — one for auto-migration, one for the trace — would give a
 * capture whose NET lines index an observation stream nothing else in the connection has seen.
 *
 * No-op when capture is off or the capture did not ask for observations. The server bind path never
 * calls this at all (a server has no local client network path to observe).
 */
internal fun wireClientConnectivityTap(
    quicOptions: QuicClientOptions,
    capture: TraceCapture,
    scope: CoroutineScope,
    monitor: NetworkMonitor,
) {
    when (val trace = quicOptions.trace) {
        is Tracing.Off -> Unit
        is Tracing.Captured ->
            if (trace.capture.networkObservations is NetworkObservations.Recorded) {
                capture.record {
                    it.observe(
                        monitor,
                        scope,
                    )
                }
            }
    }
}
