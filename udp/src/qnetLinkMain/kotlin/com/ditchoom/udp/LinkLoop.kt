@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.GaugeTicket
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LookClock
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.HostMemory
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.LinkSeats
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.Seated
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.loop.AfterPass
import com.ditchoom.io.loop.LoopPass
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.PollingDriver
import com.ditchoom.io.loop.PortGauge
import com.ditchoom.io.loop.PortWork
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.ReusableInboxItem
import com.ditchoom.io.loop.SeatNumber
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCounter
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CompletableJob
import com.ditchoom.io.loop.Nanos as LoopNanos

/** Work on a [LinkLoop]: runs once on its thread, or is told that the loop ended. */
internal abstract class LinkTask : ReusableInboxItem<LinkTask>() {
    abstract fun run(now: Nanos)

    abstract fun gone(how: LoopEnd)

    final override fun self(): LinkTask = this
}

/** How a loop's poller waits for a link. */
internal sealed interface SeatRef {
    /** By its descriptor or channel. */
    class Polled(
        val socket: SocketRef,
    ) : SeatRef

    /** The link calls back when it has news. */
    class CallsBack(
        val waits: LinkWaits.Callbacks,
    ) : SeatRef

    /** Not in a way this loop's poller has. */
    data object NotHere : SeatRef
}

/** What a loop waits with: its poller, and how that poller takes a link. */
internal interface LoopWaiting {
    val poller: Poller

    fun refOf(link: DatagramLink): SeatRef
}

/**
 * One thread that turns the [DatagramHost]s of many machines, each only when it has a reason: a link of it is ready, a command was posted, or
 * its machine's time has come. A pass costs what has news, however many machines wait. What a machine throws ends that machine and no other.
 *
 * The waiting is `:io-loop`'s: [PollingDriver] blocks, and [LoopPort] takes work and deadlines from any thread and wakes the poller only when
 * the loop sleeps past them. The poller is opened by the loop's own thread ([LateWaiting]); one that cannot be opened ends the loop
 * ([LoopEnd.LoopFailed]).
 */
internal class LinkLoop(
    private val name: String,
    makeWaiting: () -> LoopWaiting,
    private val clock: Clock,
    factory: BufferFactory,
    slots: DatagramSlots,
    /** Told on the loop's thread that it failed, before its machines are: what they start then finds another loop. */
    private val onFailed: () -> Unit,
    /** Hears of each thing of this loop that threw when it was given back. The rest is given back all the same. */
    private val onKept: (Throwable) -> Unit,
    /** Completed when the memory and the poller are given back, and nothing of this loop is left but its thread's last steps. */
    private val stopped: CompletableJob,
    /** The time that who looks at this loop from outside is woken on. */
    looks: LookClock = LookClock.Process,
) : LoopPass {
    private val waiting = LateWaiting(makeWaiting)
    private val poller: Poller = waiting
    private val ready = ReadyTokens(READY_TOKENS)
    private val time = LoopTime { LoopNanos(clock.now().raw) }
    private val port: LoopPort<LinkTask, LoopEnd> = LoopPort(poller, WakeCounter { }, Tasks(), name, time = time, looks = looks)
    private val memory = HostMemory(factory, slots)
    private val sessions = ArrayList<Session>()
    private val toTurn = ArrayList<Session>()
    private var seats = Array<Place>(INITIAL_SEATS) { Place.Vacant }
    private var free = IntArray(INITIAL_SEATS) { INITIAL_SEATS - 1 - it }
    private var freeCount = INITIAL_SEATS
    private var after = AfterPass.Wait

    /** Why the loop ends, for what is handed to it afterwards. */
    private var how: LoopEnd = LoopEnd.Closed
    private var passBegan = Nanos(0L)

    /** Any thread: a machine to host here from the next pass on. */
    fun host(
        machine: DatagramMachine,
        factory: BufferFactory,
        options: HostOptions,
        ended: LoopEnded,
    ): DatagramLoop {
        val session = Session(machine, factory, options, ended)
        port.submit(session.opening)
        return session
    }

    /** Any thread: every machine is closed, and the thread ends. */
    fun close() =
        port.submit(
            object : LinkTask() {
                override fun run(now: Nanos) {
                    after = AfterPass.End
                    endAll(LoopEnd.Closed, now)
                }

                override fun gone(how: LoopEnd) = Unit
            },
        )

    /** For a loop whose thread is never started; what was handed to it hears [how]. */
    fun discard(how: LoopEnd) {
        port.stop(how)
        giveBack()
    }

    /** The body of the loop's thread. */
    fun run() {
        val listed = LateLoops.register(PortGauge(name, port, time))
        try {
            PollingDriver(poller, port, time, ready).drive(this)
        } finally {
            listed.stopped()
            endAll(how, passBegan)
            freeing { port.stop(how) }
            giveBack()
        }
    }

    /** However many machines are here and whatever their ends throw, none is here afterwards. */
    private fun endAll(
        how: LoopEnd,
        now: Nanos,
    ) {
        while (sessions.isNotEmpty()) {
            val session = sessions[sessions.size - 1]
            freeing { session.end(how, now) }
            sessions.remove(session)
        }
    }

    private fun giveBack() {
        freeing { memory.free() }
        freeing { poller.close() }
        stopped.complete()
    }

    /** One step of giving back: the next ones are taken whatever it throws. */
    private inline fun freeing(step: () -> Unit) =
        try {
            step()
        } catch (thrown: Throwable) {
            onKept(thrown)
            reportOnThisThread(thrown)
        }

    // ------------------------------------------------------------------------------------------------------------- a pass

    override fun started(now: LoopNanos) = waiting.make()

    override fun pass(now: LoopNanos): NextDue {
        passBegan = Nanos(now.value)
        port.fireDue(now)
        for (i in 0 until ready.count) {
            when (val place = seats[ready.tokenAt(i)]) {
                is Place.Held -> place.seat.session.news()
                // Given up since the wait found it ready.
                Place.Vacant -> Unit
            }
        }
        ready.clear()
        port.runWork()
        // A turn may give another machine of this loop news through the network only, which the next wait reports.
        for (i in toTurn.indices) {
            port.serves(toTurn[i].token, 0, toTurn.size - 1 - i)
            toTurn[i].turn(passBegan)
        }
        toTurn.clear()
        return port.nextDue(time.now())
    }

    override fun passed(
        began: LoopNanos,
        ended: LoopNanos,
    ): AfterPass {
        port.endPass()
        return after
    }

    /** The wait itself failed: no machine can be served here any more. */
    override fun failed(failure: Throwable) {
        how = LoopEnd.LoopFailed(End.Threw(failure))
        onFailed()
        endAll(how, passBegan)
    }

    private inner class Tasks : PortWork<LinkTask, LoopEnd> {
        override fun run(
            work: LinkTask,
            port: LoopPort<LinkTask, LoopEnd>,
        ) = work.run(passBegan)

        override fun gone(
            work: LinkTask,
            end: LoopEnd,
        ) = work.gone(end)
    }

    // ---------------------------------------------------------------------------------------------------------- the seats

    /** What a token of the poller stands for. */
    private sealed interface Place {
        data object Vacant : Place

        class Held(
            val seat: LinkLoop.Seat,
        ) : Place
    }

    /** One link's place in the poller, by [token]. */
    private inner class Seat(
        val session: Session,
        val link: DatagramLink,
        val token: Int,
    ) : LinkSeat {
        private var write = WriteInterest.None
        private var watched = Watched.Yes

        /** What a link that calls back submits from its own thread: one object, queued at most once. */
        val called: LinkTask =
            object : LinkTask() {
                override fun run(now: Nanos) {
                    port.calledBack(token)
                    session.news()
                }

                override fun gone(how: LoopEnd) = Unit
            }

        /** After a turn: the poller watches for room exactly while the link's socket has none. */
        fun look() {
            if (watched == Watched.No) return
            val full = link.sendWait == SendWait.SocketFull && link.roomWake == RoomWake.Signalled
            val wanted = if (full) WriteInterest.Wanted else WriteInterest.None
            if (wanted == write) return
            write = wanted
            watchedOr(poller.interest(token, wanted)) { lostToThePoller(it) }
        }

        /** Reading the link failed: off the poller, which would report the failure at once each time, until [watch]. */
        fun rest() {
            watched = Watched.No
            poller.remove(token)
        }

        /** The rest is over. */
        fun watch() {
            if (watched == Watched.No) socketCame()
        }

        /** The poller cannot watch the link any more, and says why ([refused]): the host closes it in its machine's next turn, which hears the reason. The others go on. */
        private fun lostToThePoller(refused: PollerAnswer.Refused) {
            session.unwatched += Unwatched(link, refused)
            port.submit(called)
        }

        override fun linkClosed() = port.submit(called)

        override fun socketLeaves() = poller.remove(token)

        override fun socketCame() {
            write = WriteInterest.None
            watched = Watched.Yes
            when (val ref = waiting.refOf(link)) {
                is SeatRef.Polled -> watchedOr(poller.add(ref.socket, token)) { lostToThePoller(it) }
                is SeatRef.CallsBack, SeatRef.NotHere -> Unit
            }
        }
    }

    private inline fun watchedOr(
        answer: PollerAnswer,
        refused: (PollerAnswer.Refused) -> Unit,
    ) = when (answer) {
        PollerAnswer.Taken -> Unit
        is PollerAnswer.Refused -> refused(answer)
    }

    /** A [link] the poller cannot watch any more, as it answered. */
    private class Unwatched(
        val link: DatagramLink,
        val answer: PollerAnswer.Refused,
    )

    private fun seat(
        session: Session,
        link: DatagramLink,
    ): Seated {
        if (freeCount == 0) growSeats()
        val token = free[freeCount - 1]
        val seat = Seat(session, link, token)
        when (val ref = waiting.refOf(link)) {
            is SeatRef.Polled -> {
                if (link is SeatedLink && link.seated(seat) == Seating.LinkClosed) return Seated.NotDriven
                watchedOr(poller.add(ref.socket, token)) {
                    if (link is SeatedLink) link.unseated()
                    return Seated.NotDriven
                }
            }
            is SeatRef.CallsBack -> ref.waits.wake.install { port.submit(seat.called) }
            SeatRef.NotHere -> return Seated.NotDriven
        }
        freeCount--
        seats[token] = Place.Held(seat)
        session.seats.add(seat)
        return Seated.Yes
    }

    private fun unseat(
        session: Session,
        link: DatagramLink,
    ) {
        for (i in session.seats.indices) {
            val seat = session.seats[i]
            if (seat.link !== link) continue
            poller.remove(seat.token)
            seats[seat.token] = Place.Vacant
            free[freeCount++] = seat.token
            session.seats.removeAt(i)
            if (link is SeatedLink) link.unseated()
            return
        }
    }

    private inline fun seatOf(
        session: Session,
        link: DatagramLink,
        act: (Seat) -> Unit,
    ) {
        for (i in session.seats.indices) {
            val seat = session.seats[i]
            if (seat.link === link) return act(seat)
        }
    }

    private fun growSeats() {
        val size = seats.size
        seats = Array(size * 2) { if (it < size) seats[it] else Place.Vacant }
        free = IntArray(size * 2).also { for (i in 0 until size) it[i] = size * 2 - 1 - i }
        freeCount = size
    }

    // -------------------------------------------------------------------------------------------------------- one machine

    /** Whether a machine is on its loop. */
    private enum class Stage { Opening, Running, Ended }

    /** One machine on this loop. Everything but [post] and [close] is the loop thread's. */
    private inner class Session(
        machine: DatagramMachine,
        factory: BufferFactory,
        options: HostOptions,
        private val ended: LoopEnded,
    ) : DatagramLoop {
        val seats = ArrayList<Seat>(1)

        /** What the loop's steps name the machine by: its first link's token. */
        val token: SeatNumber get() = if (seats.isEmpty()) SeatNumber.None else SeatNumber.of(seats[0].token)
        private val fused = Fused(machine)
        private val host =
            DatagramHost.onLoop(
                fused,
                factory,
                options,
                seats =
                    object : LinkSeats {
                        override fun seat(link: DatagramLink): Seated = this@LinkLoop.seat(this@Session, link)

                        override fun unseat(link: DatagramLink) = this@LinkLoop.unseat(this@Session, link)

                        override fun rest(link: DatagramLink) = seatOf(this@Session, link) { it.rest() }

                        override fun readAgain(link: DatagramLink) = seatOf(this@Session, link) { it.watch() }
                    },
                memory = memory,
            )
        private val deadline = port.rearmable { news() }
        private var armed = DatagramWake.Idle
        private var hears = GaugeTicket { }
        private var stage = Stage.Opening
        private var turning = Turning.No

        /** What the poller lost, to be told in the next turn: never inside a turn, which walks the seats. */
        var unwatched: List<Unwatched> = emptyList()

        val opening: LinkTask =
            object : LinkTask() {
                override fun run(now: Nanos) {
                    // The close was handed over before it, and this pass is the last one.
                    if (after == AfterPass.End) return gone(LoopEnd.Closed)
                    stage = Stage.Running
                    sessions.add(this@Session)
                    hears = host.hearOf(port.watch)
                    news()
                }

                /** The loop ended before it took the machine in: the host has no link yet, and memory of its own all the same. */
                override fun gone(how: LoopEnd) {
                    freeing { host.close(clock.now()) }
                    tell(how)
                }
            }

        override fun post(command: LoopCommand) =
            port.submit(
                object : LinkTask() {
                    override fun run(now: Nanos) = this@Session.run(command, now)

                    override fun gone(how: LoopEnd) = tellGone(command, how)
                },
            )

        override fun close() =
            port.submit(
                object : LinkTask() {
                    override fun run(now: Nanos) = end(LoopEnd.Closed, now)

                    override fun gone(how: LoopEnd) = Unit
                },
            )

        private var how: LoopEnd = LoopEnd.Closed

        private fun run(
            command: LoopCommand,
            now: Nanos,
        ) {
            if (stage != Stage.Running) return tellGone(command, how)
            try {
                command.run(host, now)
            } catch (thrown: Throwable) {
                return end(LoopEnd.MachineThrew(End.Threw(thrown)), now)
            }
            if (host.isClosed) return end(LoopEnd.Closed, now)
            news()
        }

        /** What a command throws when it is told is its own: the loop, or the poster's thread, goes on. */
        private fun tellGone(
            command: LoopCommand,
            how: LoopEnd,
        ) = try {
            command.gone(how)
        } catch (thrown: Throwable) {
            reportOnThisThread(thrown)
        }

        /** This machine has a reason to be turned in this pass: once, however many reasons there are. */
        fun news() {
            if (stage != Stage.Running || turning == Turning.Yes) return
            turning = Turning.Yes
            toTurn.add(this)
        }

        fun turn(now: Nanos) {
            turning = Turning.No
            if (stage != Stage.Running) return
            val wake =
                try {
                    loseUnwatched(now)
                    host.turn(now)
                } catch (thrown: Throwable) {
                    return end(LoopEnd.MachineThrew(End.Threw(thrown)), now)
                }
            // The machine closed its host itself: that is its end.
            if (host.isClosed) return end(LoopEnd.Closed, now)
            for (i in seats.indices) seats[i].look()
            if (wake == armed) return
            armed = wake
            wake.fold(idle = { deadline.disarm() }, at = { port.arm(deadline, LoopNanos(it.raw)) })
        }

        private fun loseUnwatched(now: Nanos) {
            while (unwatched.isNotEmpty()) {
                val lost = unwatched.first()
                unwatched = unwatched.drop(1)
                host.lost(lost.link, DatagramRefusal.LinkRefusal.NotWatched(End.Threw(lost.answer.failure)), now)
            }
        }

        fun end(
            how: LoopEnd,
            now: Nanos,
        ) {
            if (stage != Stage.Running) return
            stage = Stage.Ended
            hears.stopped()
            this.how = how
            // A machine that threw is not called again, not even to hear that its links are gone.
            if (how is LoopEnd.MachineThrew) fused.blow()
            try {
                host.close(now)
            } catch (thrown: Throwable) {
                // It threw at the news of its end: the links it had left are closed without telling it.
                fused.blow()
                while (seats.isNotEmpty()) {
                    val link = seats[seats.size - 1].link
                    unseat(this, link)
                    val _ = link.close()
                }
            }
            deadline.disarm()
            sessions.remove(this)
            tell(how)
        }

        private fun tell(how: LoopEnd) {
            stage = Stage.Ended
            this.how = how
            try {
                ended.ended(how)
            } catch (thrown: Throwable) {
                reportOnThisThread(thrown)
            }
        }
    }

    private enum class Turning { No, Yes }

    /** Whether the poller has a seat's link. */
    private enum class Watched { Yes, No }

    private companion object {
        const val READY_TOKENS = 1024
        const val INITIAL_SEATS = 16
    }
}

/** A machine that can be cut off: once blown, no call reaches it. */
private class Fused(
    private val machine: DatagramMachine,
) : DatagramMachine {
    private enum class Fuse { Whole, Blown }

    private var fuse = Fuse.Whole

    fun blow() {
        fuse = Fuse.Blown
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) {
        if (fuse == Fuse.Whole) machine.onReady(peer, on, info, now)
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        if (fuse == Fuse.Whole) machine.onDatagram(d, now)
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) {
        if (fuse == Fuse.Whole) machine.onCut(from, on, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        if (fuse == Fuse.Whole) machine.onPeerRefused(peer, on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (fuse == Fuse.Whole) machine.onLinkLost(on, why, now)
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake = if (fuse == Fuse.Whole) machine.onFlush(out, now) else DatagramWake.Idle
}
