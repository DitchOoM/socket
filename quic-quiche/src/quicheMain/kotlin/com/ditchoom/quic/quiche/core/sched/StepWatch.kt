package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicDefect
import com.ditchoom.quic.QuicStepHeld
import com.ditchoom.quic.StreamEnded
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.SocketEvents
import com.ditchoom.transport.StepSite
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What one connection's handler lanes tell its observer: steps held past the config's [SlowStep], handlers that threw,
 * and our own machinery's throws. [Off] (shared, nothing made) unless the connection is observed; then each report is
 * one volatile read and, only when it is worth telling, one event.
 */
internal sealed class StepWatch {
    /** A pool thread: a step of [site] returned after holding its thread for [heldNanos]. */
    abstract fun returned(
        site: HandlerSite,
        heldNanos: Long,
    )

    /** Any thread: the pool reported [observation] about this connection. */
    abstract fun reported(observation: HandlerObservation)

    object Off : StepWatch() {
        override fun returned(
            site: HandlerSite,
            heldNanos: Long,
        ) = Unit

        override fun reported(observation: HandlerObservation) = Unit
    }

    class On(
        private val tells: Watch.On,
        private val at: Where.Link,
        /** A step held over its bound is told as held; none is when steps may hold their thread. */
        private val slowStep: SlowStep,
    ) : StepWatch() {
        override fun returned(
            site: HandlerSite,
            heldNanos: Long,
        ) {
            when (val bound = slowStep) {
                is SlowStep.Over ->
                    if (heldNanos > bound.bound.inWholeNanoseconds) {
                        tells.offer(QuicStepHeld(site.public(), heldNanos.nanoseconds, bound.bound, where(site)))
                    }
                SlowStep.Allowed -> Unit
            }
        }

        override fun reported(observation: HandlerObservation) {
            when (observation) {
                is HandlerObservation.Failed -> tells.offer(StreamEnded(End.Threw(observation.thrown.throwable), where(observation.site)))
                is HandlerObservation.StepThrew -> tells.offer(QuicDefect(observation.thrown.throwable, at))
                is HandlerObservation.AcceptFailed -> tells.offer(QuicDefect(observation.thrown.throwable, at))
                is HandlerObservation.Stalled, is HandlerObservation.ThreadNotStarted -> Unit
            }
        }

        private fun where(site: HandlerSite): Where =
            when (site) {
                is HandlerSite.Stream -> Where.Stream(at, site.stream)
                is HandlerSite.Accepting, is HandlerSite.Offering, is HandlerSite.Unnamed, is HandlerSite.NoStep -> at
            }
    }

    companion object {
        /** [Off] when [watch] is; else reports go to its observer as about [at], steps judged by [slowStep]. */
        fun of(
            watch: Watch,
            at: Where.Link,
            slowStep: SlowStep,
        ): StepWatch =
            when (watch) {
                Watch.Off -> Off
                is Watch.On -> On(watch, at, slowStep)
            }
    }
}

private fun HandlerSite.public(): StepSite =
    when (this) {
        is HandlerSite.Stream -> SocketEvents.stream(stream)
        is HandlerSite.Accepting -> StepSite.Accepting
        is HandlerSite.Offering -> StepSite.Offering
        is HandlerSite.Unnamed, is HandlerSite.NoStep -> StepSite.Unnamed
    }
