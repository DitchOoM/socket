package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.observe.OpRecord
import com.ditchoom.quic.quiche.core.observe.OpStage
import com.ditchoom.quic.quiche.core.observe.word
import com.ditchoom.transport.trace.TraceEvent
import kotlin.time.Duration

/** [record] as its v1 trace line's event, at [at] since the trace's origin. */
internal fun opEvent(
    record: OpRecord,
    at: Duration,
): TraceEvent.Op {
    val mark = record.mark

    fun op(
        stage: String,
        detail: String,
        value: Long,
    ) = TraceEvent.Op(at, stage, mark.kind.name, mark.id, record.stream, detail, value)
    return when (val stage = record.stage) {
        is OpStage.Submitted -> op("SUBMITTED", stage.place.name, 0L)
        is OpStage.Parked -> op("PARKED", "Bound", stage.boundNanos)
        is OpStage.Woken -> op("WOKEN", "${stage.by.name}/${stage.landing.name}", 0L)
        is OpStage.Resumed -> op("RESUMED", stage.on.name, 0L)
        is OpStage.Completed -> op("COMPLETED", stage.outcome.name, stage.value)
        is OpStage.Ended -> op("ENDED", stage.why.name, 0L)
        is OpStage.Held -> op("HELD", stage.on.name, stage.nanos)
        is OpStage.Moved -> op("MOVED", "${stage.to.name}/${stage.why::class.simpleName}", stage.why.word)
    }
}
