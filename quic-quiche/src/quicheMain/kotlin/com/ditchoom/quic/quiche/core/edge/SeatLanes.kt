package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.sched.ConnSteer
import com.ditchoom.quic.quiche.core.sched.HandlerLane
import com.ditchoom.quic.quiche.core.sched.StepWatch

/** Whether a connection's lane on its own loop's thread is made yet. */
internal sealed interface LoopLane {
    data object Unmade : LoopLane

    class Made(
        val lane: HandlerLane,
    ) : LoopLane
}

/**
 * The lanes a connection has: for its handlers, on its loop's thread ([loop]), which may be the same one, and on its
 * endpoint's workers ([workers]) where each stream is placed apart; and what its observer is told of their steps
 * ([steps]), which each lane is handed as it is made.
 */
internal sealed class Seat(
    val loop: LoopLane,
    val workers: WorkersLane,
    val steps: StepWatch,
) {
    /** No application code has run on the handlers' lane yet. */
    class Empty(
        loop: LoopLane,
        workers: WorkersLane,
        steps: StepWatch,
    ) : Seat(loop, workers, steps)

    class Laned(
        val lane: HandlerLane,
        loop: LoopLane,
        workers: WorkersLane,
        steps: StepWatch,
    ) : Seat(loop, workers, steps)

    /** A [acceptEachStream] call runs, for the streams of [handled]. */
    class Handling(
        val lane: HandlerLane,
        loop: LoopLane,
        workers: WorkersLane,
        steps: StepWatch,
        val handled: Handled,
    ) : Seat(loop, workers, steps)
}

/** Which streams of a connection a call handles: those the peer opened bidirectional, unidirectional, or both. */
internal enum class Handled {
    Bidirectional,
    Unidirectional,
    Both,
    ;

    /** Whether a call for [other] would take a stream this one takes already. */
    fun overlaps(other: Handled): Boolean = this == Both || other == Both || this == other

    /** The streams handled once [other] is handled too. */
    operator fun plus(other: Handled): Handled = if (this == other) this else Both
}

/** Whether a connection's lane of its endpoint's workers is made yet, for a home that places each stream. */
internal sealed interface WorkersLane {
    data object Unmade : WorkersLane

    /** With [crowd], where the connection's placed streams are together, off a saturated loop or not. */
    class Made(
        val lane: HandlerLane,
        val crowd: ConnSteer,
    ) : WorkersLane
}

/** Every connection's seat at first, one object for all of them. */
internal val NOTHING_YET = Seat.Empty(LoopLane.Unmade, WorkersLane.Unmade, StepWatch.Off)
