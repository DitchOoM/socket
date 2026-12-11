package com.ditchoom.quic.quiche.core.observe

/** One stage of an operation, read back from an [OpTrail]. */
internal sealed interface OpStage {
    class Submitted(
        val place: OpPlace,
    ) : OpStage

    /** Parked with its deadline [boundNanos] after it parked. */
    class Parked(
        val boundNanos: Long,
    ) : OpStage

    class Woken(
        val by: OpThread,
        val landing: Landed,
    ) : OpStage

    class Resumed(
        val on: OpThread,
    ) : OpStage

    /** Completed with [outcome]; [value] is its bytes, or the stream an open made. */
    class Completed(
        val outcome: OpOutcome,
        val value: Long,
    ) : OpStage

    class Ended(
        val why: OpEndWhy,
    ) : OpStage

    /** A step of a stream's handler held its thread, on [on], for [nanos]. */
    class Held(
        val on: StreamSide,
        val nanos: Long,
    ) : OpStage

    /** A stream's handler moved [to] its loop or its workers. */
    class Moved(
        val to: StreamSide,
        val why: MoveWhy,
    ) : OpStage
}

/** What a trail says of this stage. */
internal fun OpStage.said(): String =
    when (this) {
        is OpStage.Submitted -> "SUBMITTED(${place.label})"
        is OpStage.Parked -> "PARKED(deadline in ${boundNanos / NANOS_PER_MILLI} ms)"
        is OpStage.Woken ->
            when (landing) {
                Landed.First -> "WOKEN(by ${by.label})"
                Landed.Late -> "WOKEN(late, by ${by.label}, dropped)"
            }
        is OpStage.Resumed -> "RESUMED(on ${on.label})"
        is OpStage.Completed -> "COMPLETED(${outcome.label}, $value)"
        is OpStage.Ended -> "ENDED(${why.label})"
        is OpStage.Held -> "HELD(${on.name} for ${nanos / NANOS_PER_MILLI} ms)"
        is OpStage.Moved -> "MOVED(to ${to.name}: ${why.said()})"
    }

/** What a trail that stops at this stage never saw; an operation that completed or ended saw everything. */
private fun OpStage.next(): String =
    when (this) {
        is OpStage.Submitted -> "never PARKED or WOKEN"
        is OpStage.Parked -> "never WOKEN"
        is OpStage.Woken -> "never RESUMED"
        is OpStage.Resumed -> "never COMPLETED"
        is OpStage.Completed, is OpStage.Ended, is OpStage.Held, is OpStage.Moved -> "finished"
    }

/** One record of an [OpTrail]: [stage] of the operation [mark], on [stream] for an operation of a stream, at [nanos]. */
internal class OpRecord(
    val nanos: Long,
    val mark: OpMark,
    val stream: Long,
    val stage: OpStage,
)

/** Every record [OpTrail] holds, oldest first, up to the first one claimed and not yet published. */
internal fun OpTrail.records(): List<OpRecord> = ArrayList<OpRecord>(capacity).also { read(0L, it) }

/**
 * The trail of every operation [records] holds that neither completed nor ended, one line each, timed against
 * [nowNanos] on the loop clock: `read #12 on stream 0: SUBMITTED(handed to loop) 5012 ms ago, PARKED(deadline in
 * 10000 ms) 5011 ms ago, never WOKEN`.
 */
internal fun pendingTrails(
    records: List<OpRecord>,
    nowNanos: Long,
): List<String> {
    val byOp = LinkedHashMap<Long, MutableList<OpRecord>>()
    for (record in records) byOp.getOrPut(record.mark.word) { ArrayList() } += record
    val lines = ArrayList<String>()
    for (trail in byOp.values) {
        if (trail.any { it.stage is OpStage.Completed || it.stage is OpStage.Ended }) continue
        val first = trail.first()
        val kind = first.mark.kind
        // A handler's records say where its steps ran; it waits on nothing.
        if (kind == OpKind.Handler) continue
        val stream = trail.maxOf { it.stream }
        val target =
            when (kind.target) {
                OpTarget.Stream -> " on stream $stream"
                OpTarget.Connection -> ""
            }
        val stages = trail.joinToString { "${it.stage.said()} ${(nowNanos - it.nanos) / NANOS_PER_MILLI} ms ago" }
        lines += "${kind.label} #${first.mark.id}$target: $stages, ${trail.last().stage.next()}"
    }
    return lines
}

private const val NANOS_PER_MILLI = 1_000_000L
