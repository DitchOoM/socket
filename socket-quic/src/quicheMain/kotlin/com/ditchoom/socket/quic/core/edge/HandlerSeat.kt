@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.conn.OpLog
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.sched.ConnSteer
import com.ditchoom.socket.quic.core.sched.CrowdWord
import com.ditchoom.socket.quic.core.sched.Entered
import com.ditchoom.socket.quic.core.sched.HandlerHome
import com.ditchoom.socket.quic.core.sched.HandlerLane
import com.ditchoom.socket.quic.core.sched.HandlerObservation
import com.ditchoom.socket.quic.core.sched.HandlerPool
import com.ditchoom.socket.quic.core.sched.HandlerSite
import com.ditchoom.socket.quic.core.sched.LaneName
import com.ditchoom.socket.quic.core.sched.LoopHandlers
import com.ditchoom.socket.quic.core.sched.StreamSeat
import com.ditchoom.socket.quic.core.sched.StreamSteer
import com.ditchoom.socket.quic.session.QuicSessionId
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/** What [HandlerSeat.claim] answered. */
internal sealed interface HandlerClaim {
    /** The caller handles the connection's streams on [lane], the pool entered for it, resumed from [after]; then [HandlerSeat.left]. */
    class Claimed(
        val lane: HandlerLane,
        val after: HandlerLane,
    ) : HandlerClaim

    /** Another call handles them already. */
    data object Taken : HandlerClaim

    /** The endpoint stopped: the connection has ended or is ending, and no handler starts. The seat is left as it was. */
    data object Refused : HandlerClaim
}

/** What [HandlerSeat.enter] answered. */
internal sealed interface LaneEntry {
    /** The caller's block runs on [lane], the pool entered for it; it calls [HandlerSeat.left] after. */
    class Entered(
        val lane: HandlerLane,
    ) : LaneEntry

    /** The endpoint stopped: no block is placed. */
    data object Refused : LaneEntry
}

/** Whether a connection's lane on its own loop's thread is made yet. */
private sealed interface LoopLane {
    data object Unmade : LoopLane

    class Made(
        val lane: HandlerLane,
    ) : LoopLane
}

/**
 * The lanes a connection has: for its handlers, on its loop's thread ([loop]), which may be the same one, and on its
 * endpoint's workers ([workers]) where each stream is placed apart.
 */
private sealed class Seat(
    val loop: LoopLane,
    val workers: WorkersLane,
) {
    /** No application code has run on the handlers' lane yet. */
    class Empty(
        loop: LoopLane,
        workers: WorkersLane,
    ) : Seat(loop, workers)

    class Laned(
        val lane: HandlerLane,
        loop: LoopLane,
        workers: WorkersLane,
    ) : Seat(loop, workers)

    /** A [handleStreams] call runs. */
    class Handling(
        val lane: HandlerLane,
        loop: LoopLane,
        workers: WorkersLane,
    ) : Seat(loop, workers)
}

/** Whether a connection's lane of its endpoint's workers is made yet, for a home that places each stream. */
private sealed interface WorkersLane {
    data object Unmade : WorkersLane

    /** With [crowd], where the connection's placed streams are together, off a saturated loop or not. */
    class Made(
        val lane: HandlerLane,
        val crowd: ConnSteer,
    ) : WorkersLane
}

/** Every connection's seat at first, one object for all of them. */
private val NOTHING_YET = Seat.Empty(LoopLane.Unmade, WorkersLane.Unmade)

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
 * a client's at its first [handleStreams]. A connection that ends before then costs the pool nothing but this seat.
 */
@Published
internal class HandlerSeat(
    private val home: HandlerHome,
    private val loop: LoopHandlers,
    private val connection: QuicSessionId,
) {
    private val seat = AtomicReference<Seat>(NOTHING_YET)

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
                    val lane = made.made()
                    if (seat.compareAndSet(now, now.with(lane, now.workers))) return lane.lane
                }
            }
        }
    }

    /** Any thread: the caller handles the connection's streams, unless another call does or the endpoint stopped. */
    fun claim(): HandlerClaim {
        while (true) {
            val now = seat.load()
            if (now is Seat.Handling) return HandlerClaim.Taken
            when (home.pool.enter()) {
                Entered.Entered -> Unit
                Entered.Refused -> return HandlerClaim.Refused
            }
            val next = laned(now) { lane, loop -> Seat.Handling(lane, loop, now.workers) }
            if (seat.compareAndSet(now, next)) return HandlerClaim.Claimed(next.lane, offLoop(next.lane))
            home.pool.leave()
        }
    }

    /**
     * Any thread: the connection's lane for a block of the caller's, made if this is its first application code: its
     * workers' lane where each stream is placed apart, as a stream's receiver runs there.
     */
    fun enter(): LaneEntry =
        when (home.pool.enter()) {
            Entered.Entered ->
                LaneEntry.Entered(
                    when (home) {
                        is HandlerHome.Auto -> placed().lane
                        is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> handlerLane()
                    },
                )
            Entered.Refused -> LaneEntry.Refused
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
            is HandlerHome.Auto -> Placement.Seated(seat(ops, stream))
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> Placement.OnLane
        }

    /** As [placing], for a block of the connection's on [lane]: the dispatcher it runs on. */
    fun placingBlock(
        lane: HandlerLane,
        ops: OpLog,
    ): CoroutineContext =
        when (home) {
            is HandlerHome.Auto -> seat(ops, 0L)
            is HandlerHome.Workers, is HandlerHome.ConnectionLoop -> lane
        }

    private fun seat(
        ops: OpLog,
        stream: Long,
    ): StreamSeat {
        val placed = placed()
        val start = StreamSteer.startOn(placed.crowd)
        val report = TrailReport(ops, stream)
        return StreamSeat(dispatcher(), placed.lane, start, StreamSteer(loop.load, placed.crowd, start, report), report)
    }

    /**
     * The loop, once the connection is to be offered: the connection gets its lane, and [offered] runs on it, as a step of
     * its own. Nothing is offered once the endpoint stopped.
     */
    fun offer(offered: Runnable) =
        when (home.pool.enter()) {
            Entered.Entered -> offLoop(handlerLane()).dispatch(HandlerSite.Offering, OfferStep(offered, home.pool))
            Entered.Refused -> Unit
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

    /** A use that entered the pool ended. */
    fun left() = home.pool.leave()

    fun report(observation: HandlerObservation) = home.pool.report(observation)

    /** Any thread: the connection's lane of its endpoint's workers and its streams' steer, made at the first call; of two, one is kept. */
    private fun placed(): WorkersLane.Made {
        while (true) {
            val now = seat.load()
            when (val made = now.workers) {
                is WorkersLane.Made -> return made
                is WorkersLane.Unmade -> {
                    val next = WorkersLane.Made(home.pool.lane(loop.outbox, LaneName(connection.hex)), ConnSteer(loop.load))
                    if (seat.compareAndSet(now, now.with(now.loop, next))) return next
                }
            }
        }
    }

    /** This seat with [loop] and [workers] for its lanes on the loop's thread and on the workers. */
    private fun Seat.with(
        loop: LoopLane,
        workers: WorkersLane,
    ): Seat =
        when (this) {
            is Seat.Empty -> Seat.Empty(loop, workers)
            is Seat.Laned -> Seat.Laned(lane, loop, workers)
            is Seat.Handling -> Seat.Handling(lane, loop, workers)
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
                    val next = laned(now) { lane, loop -> Seat.Laned(lane, loop, now.workers) }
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
                    is HandlerHome.Workers -> make(home.pool.lane(loop.outbox, LaneName(connection.hex)), now.loop)
                    is HandlerHome.ConnectionLoop, is HandlerHome.Auto -> now.loop.made().let { make(it.lane, it) }
                }
        }

    private fun LoopLane.made(): LoopLane.Made =
        when (this) {
            is LoopLane.Made -> this
            is LoopLane.Unmade -> LoopLane.Made(loop.lane(LaneName(connection.hex), ::poolContained))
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
