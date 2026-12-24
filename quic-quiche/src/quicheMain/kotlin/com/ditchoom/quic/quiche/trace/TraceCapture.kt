package com.ditchoom.quic.quiche.trace

import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trace.TrafficSecretsLog
import kotlinx.coroutines.Job

/** Whether a connection records a trace, and where quiche writes its qlog and TLS secrets beside it. */
internal sealed interface TraceCapture {
    data object Off : TraceCapture

    data class On(
        val recorder: QuicTraceRecorder,
        val qlog: QlogTarget = QlogTarget.Off,
        val trafficSecrets: TrafficSecretsLog = TrafficSecretsLog.Off,
        /** This holder's part in the memory [recorder] writes to: let go of once it records no datagram any more. */
        val memory: TraceMemory = TraceMemory.InPlace,
        val writes: RecordingWrites = RecordingWrites.Gathered.Default,
        /** The place of the application's factory while it waits for its turn: an ended connection's is not asked any more. */
        val factory: Job = Job(),
    ) : TraceCapture
}

/** The same capture for one more holder of its memory; [TraceCapture.Off] where that went back meanwhile. */
internal fun TraceCapture.another(): TraceCapture =
    when (this) {
        TraceCapture.Off -> TraceCapture.Off
        is TraceCapture.On ->
            when (val held = memory.another()) {
                is TraceMemory.Another.One -> copy(memory = held.memory)
                TraceMemory.Another.Over -> TraceCapture.Off
            }
    }

/** This holder records no datagram any more. Any number of times. */
internal fun TraceCapture.letGo() =
    when (this) {
        TraceCapture.Off -> Unit
        is TraceCapture.On -> {
            factory.cancel()
            memory.letGo()
        }
    }

/** What [make] makes, which then lets go of this capture itself; let go of here if [make] throws. */
internal inline fun <T> TraceCapture.backIfThrows(make: () -> T): T =
    when (this) {
        TraceCapture.Off -> make()
        is TraceCapture.On -> memory.backIfThrows(make)
    }

/**
 * Run [block] against the recorder, or nothing at all when capture is off.
 *
 * `inline`, so [block] is only evaluated in the [TraceCapture.On] branch and costs neither a lambda
 * nor a call when off — the FFI reads some call sites make stay behind the branch.
 */
internal inline fun TraceCapture.record(block: (QuicTraceRecorder) -> Unit) {
    when (this) {
        TraceCapture.Off -> Unit
        is TraceCapture.On -> block(recorder)
    }
}

/** [record], for a call site that produces a value: [ifOff] is returned when capture is off. */
internal inline fun <T> TraceCapture.recordOr(
    ifOff: T,
    block: (QuicTraceRecorder) -> T,
): T =
    when (this) {
        TraceCapture.Off -> ifOff
        is TraceCapture.On -> block(recorder)
    }
