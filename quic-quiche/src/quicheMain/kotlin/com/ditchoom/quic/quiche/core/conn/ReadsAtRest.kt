@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.IdleMemory
import com.ditchoom.io.loop.DeadlineFired
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Queue
import com.ditchoom.io.loop.Rearmable
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.time.LoopClock
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch

/** The connections of a loop that keep a read buffer, as a list through their own links. */
internal sealed interface RestLink {
    data object End : RestLink
}

/** Whether a connection's reads stay on their loop's list after a tick. */
internal enum class RestTick { Stays, Leaves }

/** Whether a loop has room for one more connection that keeps a read buffer. */
internal enum class RestRoom { Free, Full }

/** What a [RestSeat] knows of its connection's reads since the last tick. */
private enum class ReadsSeen {
    /** Not on the loop's list. */
    Unlisted,

    /** Listed, and nothing was read since the last tick. */
    Quiet,

    /** Listed, and something was read since the last tick. */
    Read,
}

/** A connection's place on its loop's list, on it at most once; [giveBack] frees the buffer the connection keeps, if it keeps one. */
@Queue
internal class RestSeat(
    private val giveBack: () -> Unit,
) : RestLink {
    private val seen = AtomicReference(ReadsSeen.Unlisted)
    private var after: RestLink = RestLink.End
    private var list: RestList = RestList.NoLoop

    /** Before the connection's first read: the list of its loop. */
    fun on(loop: RestList) {
        list = loop
    }

    /**
     * Any thread: a buffer was kept just now, so the seat is listed from here, and not quiet at the next tick. With [RestRoom.Full] the
     * loop's other connections keep as many as it allows: the caller frees the buffer.
     */
    fun read(): RestRoom {
        while (true) {
            when (val was = seen.load()) {
                ReadsSeen.Read -> return RestRoom.Free
                ReadsSeen.Quiet -> if (seen.compareAndSet(was, ReadsSeen.Read)) return RestRoom.Free
                ReadsSeen.Unlisted ->
                    when (val to = list) {
                        is RestList.NoLoop -> return RestRoom.Free
                        is RestList.OfLoop -> {
                            if (to.enter() == RestRoom.Full) return RestRoom.Full
                            if (seen.compareAndSet(was, ReadsSeen.Read)) {
                                to.list(this)
                                return RestRoom.Free
                            }
                            to.leave()
                        }
                    }
            }
        }
    }

    /** The loop: a tick came. After [RestTick.Leaves] any thread may list it again. */
    fun ticked(): RestTick {
        if (seen.compareAndSet(ReadsSeen.Read, ReadsSeen.Quiet)) return RestTick.Stays
        // Before it leaves the list: a buffer kept after this is seen by the read that lists it again.
        giveBack()
        return if (seen.compareAndSet(ReadsSeen.Quiet, ReadsSeen.Unlisted)) RestTick.Leaves else RestTick.Stays
    }

    /** Whoever puts it on the list. */
    fun before(link: RestLink) {
        after = link
    }

    /** The loop, before [ticked]. */
    fun next(): RestLink = after
}

/** Where a connection's reads list themselves while they keep a buffer. */
internal sealed interface RestList {
    /** Of reads that no loop serves: what they keep goes back when they end. */
    data object NoLoop : RestList

    class OfLoop(
        private val rests: ReadsAtRest,
        private val port: LoopPort<LoopWork, ConnEnd>,
        private val clock: LoopClock,
    ) : RestList {
        /** Any thread: takes a place among the connections that keep a buffer, if the loop has one left. */
        fun enter(): RestRoom = rests.enter()

        /** Any thread: gives back the place [enter] took. */
        fun leave() = rests.leave()

        /** Any thread. */
        fun list(seat: RestSeat) = rests.list(seat, port, clock)
    }
}

/**
 * The read buffers kept between two reads by those connections of one loop that have a buffer factory of their own. One tick every
 * [IdleMemory.KEPT_NANOS] for all of them, and only while one of them keeps a buffer: a loop whose connections are all idle has none
 * armed, so it wakes nobody. A connection that read nothing between two ticks gives its buffer back, so after its last read a
 * buffer is kept for that time at least and twice that time at most. At most [MOST_KEPT] connections of the loop keep one at a time.
 */
@Queue
internal class ReadsAtRest {
    private val listed = AtomicReference<RestLink>(RestLink.End)
    private val tick = AtomicReference<Tick>(Tick.None)
    private val seats = AtomicInt(0)

    /** Any thread: takes one of the [MOST_KEPT] places. */
    fun enter(): RestRoom {
        while (true) {
            val taken = seats.load()
            if (taken == MOST_KEPT) return RestRoom.Full
            if (seats.compareAndSet(taken, taken + 1)) return RestRoom.Free
        }
    }

    /** Any thread: gives a place back. */
    fun leave() {
        seats.decrementAndFetch().let { }
    }

    private sealed interface Tick {
        /** No tick is armed. */
        data object None : Tick

        /** Made once by the first connection that keeps a buffer; the one tick is armed, or being armed. */
        class Armed(
            port: LoopPort<LoopWork, ConnEnd>,
            fired: DeadlineFired,
        ) : Tick {
            val deadline: Rearmable = port.rearmable(fired)
            val resting = Resting(this)
        }

        /** Made, and not armed. */
        class Resting(
            val made: Armed,
        ) : Tick
    }

    /** Any thread: [seat]'s connection, which the loop of [port] serves by [clock], keeps a buffer from now on. */
    fun list(
        seat: RestSeat,
        port: LoopPort<LoopWork, ConnEnd>,
        clock: LoopClock,
    ) {
        push(seat)
        arm(port, clock.now())
    }

    private fun push(seat: RestSeat) {
        while (true) {
            val first = listed.load()
            seat.before(first)
            if (listed.compareAndSet(first, seat)) return
        }
    }

    /** Any thread: one tick is armed from here, by this call or by one before it. */
    private fun arm(
        port: LoopPort<LoopWork, ConnEnd>,
        now: Nanos,
    ) {
        while (true) {
            val armed =
                when (val was = tick.load()) {
                    is Tick.Armed -> return
                    is Tick.Resting -> if (tick.compareAndSet(was, was.made)) was.made else continue
                    is Tick.None -> Tick.Armed(port) { due -> ticked(port, due) }.let { if (tick.compareAndSet(was, it)) it else continue }
                }
            return port.arm(armed.deadline, now + IdleMemory.KEPT_NANOS)
        }
    }

    /** The loop: every listed connection either stays, and the next tick is armed, or gives its buffer back. */
    private fun ticked(
        port: LoopPort<LoopWork, ConnEnd>,
        due: Long,
    ) {
        var link = listed.exchange(RestLink.End)
        while (link is RestSeat) {
            val seat = link
            link = seat.next()
            when (seat.ticked()) {
                RestTick.Stays -> push(seat)
                RestTick.Leaves -> leave()
            }
        }
        when (val now = tick.load()) {
            is Tick.Armed -> {
                if (listed.load() is RestLink.End) {
                    tick.store(now.resting)
                    // One that listed itself before the line above found the tick armed.
                    if (listed.load() is RestLink.End) return
                    arm(port, Nanos(due))
                } else {
                    port.arm(now.deadline, Nanos(due) + IdleMemory.KEPT_NANOS)
                }
            }
            is Tick.Resting, is Tick.None -> Unit
        }
    }

    companion object {
        /** As many as the process keeps for all connections of its own factory. */
        const val MOST_KEPT = 256
    }
}
