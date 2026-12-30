@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.conn.OpLog
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.sched.ConnSteer
import com.ditchoom.quic.quiche.core.sched.CrowdWord
import com.ditchoom.quic.quiche.core.sched.Entered
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.HandlerLane
import com.ditchoom.quic.quiche.core.sched.HandlerObservation
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.sched.LaneName
import com.ditchoom.quic.quiche.core.sched.LoopHandlers
import com.ditchoom.quic.quiche.core.sched.StepWatch
import com.ditchoom.quic.quiche.core.sched.StreamSeat
import com.ditchoom.quic.quiche.core.sched.StreamSteer
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.SlowStep
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/** Where an endpoint's handlers run and the loop its connections are on, from which each connection gets its seat. */
internal class HandlerSeats(
    private val home: HandlerHome,
    private val loop: LoopHandlers,
) {
    fun seat(connection: QuicSessionId): HandlerSeat = HandlerSeat(home, loop, connection)
}

/**
 * Where one connection's application code runs: its handlers on the lane its [home] gives, and what asks for its loop's
 * thread on [dispatcher]. Handlers whose home is the loop run on that same lane. The handlers' lane is made at the
 * connection's first application code: a server's at its offer, once its handshake completed (or its 0-RTT was accepted);
 * a client's at its first [acceptEachStream]. A connection that ends before then costs the pool nothing but this seat.
 */
@Published
internal class HandlerSeat(
    private val home: HandlerHome,
    private val loop: LoopHandlers,
    private val connection: QuicSessionId,
) {
    private val seat = AtomicReference<Seat>(NOTHING_YET)

    /**
     * Any thread: the connection's held steps and handler throws go to [watch]'s observer as about [at]. The seat keeps it
     * for the lanes it makes from now on; the lanes it has made are handed it once the seat holds it.
     */
    fun observe(
        watch: Watch,
        at: Where.Link,
        slowStep: SlowStep,
    ) {
        val on = StepWatch.of(watch, at, slowStep)
        if (on === StepWatch.Off) return
        while (true) {
            val now = seat.load()
            if (!seat.compareAndSet(now, now.with(now.loop, now.workers, on))) continue
            val loopLane = now.loop
            if (loopLane is LoopLane.Made) loopLane.lane.watchedBy(on)
            val workersLane = now.workers
            if (workersLane is WorkersLane.Made) workersLane.lane.watchedBy(on)
            when (now) {
                is Seat.Laned -> now.lane.watchedBy(on)
                is Seat.Handling -> now.lane.watchedBy(on)
                is Seat.Empty -> Unit
            }
            return
        }
    }

    /**
     * Any thread: the connection's one lane on its loop's thread, made at the first call. It runs a step handed to it at any
     * time: after the connection ended too, and on the default dispatcher once the loop stopped.
     */
    fun dispatcher(): HandlerLane {
        while (true) {
            val now = seat.load()
            when (val made = now.loop) {
                is LoopLane.Made -> return made.lane
                is LoopLane.Unmade -> {
                    val lane = made.made(now.steps)
                    if (seat.compareAndSet(now, now.with(lane, now.workers, now.steps))) return lane.lane
                }
            }
        }
    }

    /** Any thread: the caller handles the connection's streams, unless another call does or the endpoint stopped. */
    fun claim(wants: Handled): HandlerClaim {
        while (true) {
            val now = seat.load()
            if (now is Seat.Handling && now.handled.overlaps(wants)) return HandlerClaim.Taken
            when (home.pool.enter()) {
                Entered.Entered -> Unit
                Entered.Refused -> return HandlerClaim.Refused
            }
            val handled = if (now is Seat.Handling) now.handled + wants else wants
            val next = laned(now) { lane, loop -> Seat.Handling(lane, loop, now.workers, now.steps, handled) }
            if (seat.compareAndSet(now, next)) return HandlerClaim.Claimed(next.lane, offLoop(next.lane))
            home.pool.leave()
        }
    }

    /**
     * Any thread: the connection's lane for a block of the caller's, made if this is its first application code: its
     * workers' lane where each stream is placed apart, as a stream's receiver runs there.
     */
    fun enter(): LaneEntry = entering({ LaneEntry.Entered(it) }, { LaneEntry.Refused })

    /** [enter], answering to [entered] or [refused] in place: a caller on a hot path makes no [LaneEntry] to be told by. */
    inline fun <R> entering(
        entered: (HandlerLane) -> R,
        refused: () -> R,
    ): R =
        when (entersPool()) {
            Entered.Entered -> entered(laneOfEntry())
            Entered.Refused -> refused()
        }

    /** The pool entered for a block of the caller's, or refused it. */
    fun entersPool(): Entered = home.pool.enter()

    /** The lane an entered block runs on. */
    fun laneOfEntry(): HandlerLane =
        when (home) {
            is HandlerHome.Auto -> placed().lane
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> handlerLane()
        }

    /**
     * Any thread, having [enter]ed or claimed: where one stream's handler, or one block the library places, runs. Where the
     * home places each stream apart, a seat of its own that starts on the loop unless the loop is busy; else [lane].
     */
    fun placing(
        /** The connection's operation trail, which records where the stream's steps ran. */
        ops: OpLog,
        stream: Long,
    ): Placement =
        when (home) {
            is HandlerHome.Auto -> {
                val placed = placed()
                Placement.Seated(seat(ops, stream, placed, StreamSteer.startOn(placed.crowd)))
            }
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> Placement.OnLane
        }

    /** As [placing], from a step of the connection that ended at [at] on the loop's clock: the loop's load as of then. */
    fun placing(
        ops: OpLog,
        stream: Long,
        at: Long,
    ): Placement =
        when (home) {
            is HandlerHome.Auto -> {
                val placed = placed()
                Placement.Seated(seat(ops, stream, placed, StreamSteer.startOn(placed.crowd, at)))
            }
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> Placement.OnLane
        }

    /** As [placing], for a block of the connection's on [lane]: the dispatcher it runs on. */
    fun placingBlock(
        lane: HandlerLane,
        ops: OpLog,
    ): CoroutineContext =
        when (home) {
            is HandlerHome.Auto -> {
                val placed = placed()
                seat(ops, 0L, placed, StreamSteer.startOn(placed.crowd))
            }
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> lane
        }

    private fun seat(
        ops: OpLog,
        stream: Long,
        placed: WorkersLane.Made,
        start: StreamSide,
    ): StreamSeat = StreamSeat(dispatcher(), placed.lane, start, StreamSteer(loop.load, placed.crowd, start), ops, stream)

    /**
     * The loop, once the connection is to be offered: the connection gets its lane, and [offered] runs on it, as a step of
     * its own. Nothing is offered once the endpoint stopped: [Entered.Refused], and [offered] never runs, so the connection
     * is still the caller's to give back.
     */
    fun offer(offered: Runnable): Entered =
        when (val entered = home.pool.enter()) {
            Entered.Entered -> entered.also { offLoop(handlerLane()).dispatch(HandlerSite.Offering, OfferStep(offered, home.pool)) }
            Entered.Refused -> entered
        }

    /**
     * Any thread, reading no window: where the connection's placed streams are together, and how often they left the loop
     * together. A connection with none placed yet is on the loop and never left it.
     */
    fun together(): CrowdWord =
        when (val made = seat.load().workers) {
            is WorkersLane.Made -> made.crowd.now()
            is WorkersLane.Unmade -> CrowdWord.ON_THE_LOOP
        }

    /** Any thread, for a failure's text: the connection's lanes, where its streams are together, and the pool. */
    fun described(): String {
        val now = seat.load()
        val onLoop =
            when (val made = now.loop) {
                is LoopLane.Made -> made.lane.described()
                is LoopLane.Unmade -> "none"
            }
        val onWorkers =
            when (val made = now.workers) {
                is WorkersLane.Made -> made.lane.described()
                is WorkersLane.Unmade -> "none"
            }
        val crowd = together()
        return "crowd=${crowd.side} outings=${crowd.outings}\n    loop lane: $onLoop\n    workers lane: $onWorkers\n    " +
            "pool: ${home.pool.described()}"
    }

    /** A use that entered the pool ended. */
    fun left() = home.pool.leave()

    fun report(observation: HandlerObservation) {
        home.pool.report(observation)
        seat.load().steps.reported(observation)
    }

    /** Any thread: the connection's lane of its endpoint's workers and its streams' steer, made at the first call; of two, one is kept. */
    private fun placed(): WorkersLane.Made {
        while (true) {
            val now = seat.load()
            when (val made = now.workers) {
                is WorkersLane.Made -> return made
                is WorkersLane.Unmade -> {
                    val lane = home.pool.lane(loop.outbox, LaneName(connection.hex)).also { it.watchedBy(now.steps) }
                    val next = WorkersLane.Made(lane, ConnSteer(loop.load))
                    if (seat.compareAndSet(now, now.with(now.loop, next, now.steps))) return next
                }
            }
        }
    }

    /** This seat with [loop], [workers] and [steps] for its lanes on the loop's thread and on the workers, and what they report to. */
    private fun Seat.with(
        loop: LoopLane,
        workers: WorkersLane,
        steps: StepWatch,
    ): Seat =
        when (this) {
            is Seat.Empty -> Seat.Empty(loop, workers, steps)
            is Seat.Laned -> Seat.Laned(lane, loop, workers, steps)
            is Seat.Handling -> Seat.Handling(lane, loop, workers, steps, handled)
        }

    /** Where the application's own code resumes beside the handlers on [lane]: the workers, where each stream is placed apart. */
    private fun offLoop(lane: HandlerLane): HandlerLane =
        when (home) {
            is HandlerHome.Auto -> placed().lane
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> lane
        }

    private fun handlerLane(): HandlerLane {
        while (true) {
            when (val now = seat.load()) {
                is Seat.Laned -> return now.lane
                is Seat.Handling -> return now.lane
                is Seat.Empty -> {
                    val next = laned(now) { lane, loop -> Seat.Laned(lane, loop, now.workers, now.steps) }
                    if (seat.compareAndSet(now, next)) return next.lane
                }
            }
        }
    }

    /** [make] with the handlers' lane after [now], made if there is none, and the lane on the loop's thread. */
    private inline fun <S : Seat> laned(
        now: Seat,
        make: (HandlerLane, LoopLane) -> S,
    ): S =
        when (now) {
            is Seat.Laned -> make(now.lane, now.loop)
            is Seat.Handling -> make(now.lane, now.loop)
            is Seat.Empty ->
                when (home) {
                    is HandlerHome.Workers ->
                        make(home.pool.lane(loop.outbox, LaneName(connection.hex)).also { it.watchedBy(now.steps) }, now.loop)
                    is HandlerHome.ConnectionLoop, is HandlerHome.Auto -> now.loop.made(now.steps).let { make(it.lane, it) }
                }
        }

    private fun LoopLane.made(steps: StepWatch): LoopLane.Made =
        when (this) {
            is LoopLane.Made -> this
            is LoopLane.Unmade -> LoopLane.Made(loop.lane(LaneName(connection.hex), ::poolContained).also { it.watchedBy(steps) })
        }
}

/** The offer, run on the connection's lane; the pool use it entered for ends with it, whatever it does. */
private class OfferStep(
    private val offered: Runnable,
    private val pool: HandlerPool,
) : Runnable {
    override fun run() {
        try {
            offered.run()
        } finally {
            pool.leave()
        }
    }
}
