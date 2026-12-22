package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.observe.FlightKind
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.OpEndWhy
import com.ditchoom.quic.quiche.core.observe.OpId
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.observe.OpOutcome
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.observe.OpTrail
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.kind
import com.ditchoom.quic.quiche.core.observe.threadRole
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.observe.word
import com.ditchoom.quic.quiche.core.sched.SeatLog
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.monotonicNanos
import kotlin.time.Duration

/** Where an [OpLog] reads its time. */
internal enum class OpClock {
    /** The platform's monotonic clock, which the loop's clock counts on: read directly, not through the loop's clock seam. */
    Platform,

    /** The loop's own clock, such as a test's virtual time. */
    Loop,
}

/**
 * Writes the stages of a connection's operations into its [trail], each one record: submitted, parked, woken, resumed,
 * then completed or ended. Any thread; allocates nothing. A stage whose outcome is known only after work it starts
 * ([submitted], [woken]) claims its record first, so the stages that work records come after it. A stage is stamped on
 * the loop's timeline ([now]); a loop clock on the platform's clock is read directly, so the stages add no reading of
 * the loop's clock seam.
 */
@Published
internal class OpLog(
    val trail: OpTrail,
    private val clock: LoopClock,
) : SeatLog {
    private val time =
        when (clock.base()) {
            is ClockBase.Libquiche -> OpClock.Platform
            is ClockBase.Own -> OpClock.Loop
        }

    /** The time a stage written now is stamped with, on the loop's timeline. */
    fun now(): Long =
        when (time) {
            OpClock.Platform -> monotonicNanos()
            OpClock.Loop -> clock.now().value
        }

    /** A new operation's id, for an operation object that knows its kind. */
    fun id(): OpId = trail.id()

    /** A new operation of [kind]. */
    fun mark(kind: OpKind): OpMark = trail.mark(kind)

    /** Hands [mark] on [stream] to the connection by [submit], which says where it went. */
    inline fun submitted(
        mark: OpMark,
        stream: Long,
        submit: () -> OpPlace,
    ) {
        val n = trail.claim()
        val at = now()
        trail.put(n, at, FlightKind.OpSubmit, mark, submit().ordinal, stream, 0L)
    }

    /** Inside: [mark] waits, its deadline [bound] from now. */
    fun parked(
        mark: OpMark,
        stream: Long,
        bound: Duration,
    ) = trail.put(trail.claim(), now(), FlightKind.OpPark, mark, 0, stream, bound.inWholeNanoseconds)

    /** Lands [mark]'s answer by [land], which resumes a waiting caller and says whether the answer was the first. */
    inline fun woken(
        mark: OpMark,
        stream: Long,
        land: () -> Landed,
    ): Landed {
        val n = trail.claim()
        val at = now()
        val by = threadRole()
        return traced(
            TraceSection.OpWake,
        ) { land() }.also { trail.put(n, at, FlightKind.OpWake, mark, by.ordinal, stream, it.ordinal.toLong()) }
    }

    /** The caller of [mark] runs on with its answer. */
    fun resumed(
        mark: OpMark,
        stream: Long,
    ) = trail.put(trail.claim(), now(), FlightKind.OpResume, mark, threadRole().ordinal, stream, 0L)

    /** [mark] gave its caller [outcome]; [value] is its bytes, or the stream an open made. */
    fun completed(
        mark: OpMark,
        stream: Long,
        outcome: OpOutcome,
        value: Long,
    ) = trail.put(trail.claim(), now(), FlightKind.OpComplete, mark, outcome.ordinal, stream, value)

    /** [mark] ended without its result, for [why]. */
    fun ended(
        mark: OpMark,
        stream: Long,
        why: OpEndWhy,
    ) = trail.put(trail.claim(), now(), FlightKind.OpEnd, mark, why.ordinal, stream, 0L)

    /** A step of the handler [mark] of [stream] held its thread, [on] its loop or its workers, for [nanos]. */
    fun handlerHeld(
        mark: OpMark,
        stream: Long,
        on: StreamSide,
        nanos: Long,
    ) = trail.put(trail.claim(), now(), FlightKind.HandlerHeld, mark, on.ordinal, stream, nanos)

    override fun newOp(): Int = trail.id().value

    override fun moved(
        op: Int,
        stream: Long,
        to: StreamSide,
        why: MoveWhy,
    ) = handlerMoved(OpId(op).of(OpKind.Handler), stream, to, why)

    override fun held(
        op: Int,
        stream: Long,
        on: StreamSide,
        nanos: Long,
    ) = handlerHeld(OpId(op).of(OpKind.Handler), stream, on, nanos)

    /** The handler [mark] of [stream] moved [to] its loop or its workers, for [why]. */
    fun handlerMoved(
        mark: OpMark,
        stream: Long,
        to: StreamSide,
        why: MoveWhy,
    ) = trail.put(trail.claim(), now(), FlightKind.HandlerMoved, mark, to.ordinal or (why.kind shl 1), stream, why.word)
}
