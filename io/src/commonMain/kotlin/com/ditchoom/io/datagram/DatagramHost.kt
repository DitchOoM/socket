@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.GaugeTicket
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopTells
import com.ditchoom.io.StuckLoop
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.tell
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/** What [DatagramHost.add] did. */
@EngineApi
sealed interface LinkAdded {
    /** The link is hosted under its local end; the next turn tells the machine so ([DatagramMachine.onReady]). */
    data object Added : LinkAdded

    /** Another link is hosted under this local end already: nothing changed. */
    data object Duplicate : LinkAdded

    /** [PeerKey.Unknown] is not a local end a host can route to: nothing changed. */
    data object NotAnEnd : LinkAdded

    /** The loop this host runs on cannot wait on a link of this kind, or the link is closed: nothing changed, and the link is still the caller's to close. */
    data object NotDriven : LinkAdded

    /** [DatagramHost.close] was called, by whoever drives the host or by its machine: nothing changed, and the link is still the caller's to close. */
    data object HostClosed : LinkAdded
}

/**
 * One [DatagramMachine] over any number of links, each one socket and each hosted under its local [PeerKey]. It is the loop
 * body every datagram protocol would otherwise repeat: receive what waits on every link and offer each datagram to the
 * machine (`on` is the local end it came to), let the machine flush once, route each datagram it wrote to the link of its
 * `on` end, send, tell the machine what the network refused, and answer one [DatagramWake] for all of it.
 *
 * Routing is by local end: a datagram written from `on` leaves on the link hosted under `on`; a link hosted under a
 * wildcard address of its family and port (v4 `0.0.0.0`, v6 `::`) also serves any more specific `on` of that port, the
 * way a wildcard socket does. [PeerKey.Unknown] as `on` means the only link, when there is exactly one. A datagram for an end
 * that is none of these has no room ([DatagramOutlet.buffer] is full) or, through [DatagramOutlet.put], is dropped, and either way the
 * machine is told it was refused ([DatagramRefusal.PeerRefusal.NoSuchEnd], `peer` [PeerKey.Unknown] when the end was named before any peer).
 *
 * Memory: each link gets a [DatagramInbox] and a [DatagramOutbox] of its slots ([HostOptions]) from its factory, and nothing else is allocated per
 * datagram. One thread calls a host at a time, the loop's; the machine is called from it only.
 */
@EngineApi
@MustUseReturnValues
class DatagramHost private constructor(
    private val machine: DatagramMachine,
    private val factory: BufferFactory,
    options: HostOptions,
    private val seats: LinkSeats,
    private val memory: LinkMemory,
    private val pace: Pace,
) {
    /** What a test sets that no caller needs to. */
    internal class Pace(
        /**
         * How long a send that a link of [RoomWake.Poll] would not take waits before the next try. A link of [RoomWake.Signalled]
         * wakes its driver when room appears, and gets no timer.
         */
        val blockedRetry: Duration = 1.milliseconds,
        /** The most times one turn reads a link and flushes the machine again, so a flood or a machine that always answers cannot hold the loop. */
        val maxRounds: Int = 8,
        /** A turn that comes this long after the time the machine asked for is told as [DatagramLoopLate], and reported to [LateLoops]. */
        val lateBound: Duration = LateLoops.BOUND,
    )

    private val watch = options.watch

    /** Where a link's datagrams are received and written. */
    private sealed interface LinkMemory {
        /** An inbox and a send block per link, of [slots] each, for as long as it is hosted. */
        class Own(
            val slots: DatagramSlots,
        ) : LinkMemory

        /** [memory]'s, shared with every other host of the loop. */
        class Shared(
            val memory: HostMemory,
        ) : LinkMemory
    }

    private val slots: DatagramSlots =
        when (memory) {
            is LinkMemory.Own -> memory.slots
            is LinkMemory.Shared -> memory.memory.slots
        }
    private val keys = PeerKeys(options.cachedPeers)

    private class Hosted(
        val local: PeerKey,
        val link: DatagramLink,
        val inbox: DatagramInbox,
        val outbox: DatagramOutbox,
        val wildcard: Boolean,
        val told: HostedWatch,
    ) {
        var lost = false
        var ready = Ready.Untold

        /** Since when reading the link fails, and whether it is read at the moment. */
        val pause = ReadPause()
        var reading = Reading.On
        var readAgainAt = 0L
        var lostBecause: DatagramRefusal.LinkRefusal = DatagramRefusal.LinkRefusal.Closed
    }

    private val hosted = ArrayList<Hosted>()
    private val byLocal = HashMap<PeerKey, Hosted>()
    private val outlet = HostOutlet()
    private val arrived = Arrived()
    private var closed = false

    /** Whether [close] was called: by the driver, or by the machine itself from inside a call. A closed host carries nothing and takes no link. */
    val isClosed: Boolean get() = closed

    // How many of the host's own calls are on the stack: a machine may add, remove and close from inside one. A link that goes meanwhile is
    // closed at once and its memory, which the machine may have been lent, is given back when the outermost call is over.
    private var callsInside = 0

    // Whether a call of the machine is on the stack, and the links it lost meanwhile: it is told of each when that call has returned, since a
    // machine is never called from inside a call of its own.
    private var inMachine = InMachine.No
    private val lostMeanwhile = ArrayList<Hosted>()

    private enum class InMachine { No, Yes }

    /** Whether the machine was told that it can use a link. */
    private enum class Ready { Untold, Told }

    /** Links the machine was not told of yet. */
    private var newcomers = 0

    /** Whether a link is read in every turn, or left alone until its pause is over. */
    private enum class Reading { On, Resting }

    private val observing = watch is Watch.On
    private val passes = PassCounter()
    private val lateBoundNanos = pace.lateBound.inWholeNanoseconds

    // When the last turn asked to be called again, on the clock the driver turns the host by, or NO_WAKE; turns made and loop name for a late one.
    private var wakeDue = NO_WAKE
    private var turns = 0L

    // The name facts about datagrams no link carried are told under: the first link added.
    @Volatile
    private var firstAt: Where.Link? = null

    /** Any thread: the host's links hear from here that the loop which turns them is stuck ([DatagramLoopStuck]), when [loop] has an observer to tell. */
    @InternalIoApi
    fun hearOf(loop: LoopTells): GaugeTicket {
        val told = watch
        if (told !is Watch.On || !told.wants(DatagramLayer, Level.Problem)) return GaugeTicket { }
        return loop.tell(
            object : LateLoopSink {
                // The host says itself how late it was turned.
                override fun late(report: LateLoop) = Unit

                override fun stuck(report: StuckLoop) {
                    val at = firstAt ?: return
                    told.tell(DatagramLayer, Level.Problem) { DatagramLoopStuck(report, at) }
                }
            },
        )
    }

    // Peers of datagrams no link could carry, until the machine is told: a ring, so nothing is allocated for one.
    private val unroutedTo = Array(UNROUTED_CAPACITY) { PeerKey.Unknown }
    private val unroutedFrom = Array(UNROUTED_CAPACITY) { PeerKey.Unknown }
    private var unrouted = 0

    // What the host counted since it was made.
    var datagramsIn: Long = 0L
        private set
    var datagramsOut: Long = 0L
        private set
    var datagramsRefused: Long = 0L
        private set
    var datagramsDropped: Long = 0L
        private set

    /** Datagrams links cut because they were larger than a receive slot ([DatagramInbox.truncatedCount], summed over every link ever hosted). */
    var datagramsTruncated: Long = 0L
        private set

    /**
     * Whether a hosted link has a full socket and says so ([DatagramLink.sendWait] is [SendWait.SocketFull]) and wakes its driver when
     * room appears: the driver then also waits for that link's socket to take writes, which is what takes the place of the retry timer.
     * A link whose system queue is full ([SendWait.QueueFull]) is not awaited here: its socket takes writes at once, so the host's
     * own timer is the wait.
     */
    val awaitingRoom: Boolean
        get() {
            for (i in hosted.indices) {
                val entry = hosted[i]
                if (!entry.lost && entry.link.roomWake == RoomWake.Signalled && entry.link.sendWait == SendWait.SocketFull) return true
            }
            return false
        }

    /** How many links are hosted and not lost. */
    val linkCount: Int
        get() {
            var n = 0
            for (i in hosted.indices) if (!hosted[i].lost) n++
            return n
        }

    /** Hosts [link] under [local], the key of the socket's own address; its facts are told as about [at]. */
    fun add(
        local: PeerKey,
        link: DatagramLink,
        at: Where.Link = Where.Link("udp"),
    ): LinkAdded {
        if (closed) return LinkAdded.HostClosed
        if (local.family == PeerFamily.Unknown) return LinkAdded.NotAnEnd
        if (byLocal.containsKey(local)) return LinkAdded.Duplicate
        if (seats.seat(link) == Seated.NotDriven) return LinkAdded.NotDriven
        val entry =
            Hosted(
                local,
                link,
                inboxOf(memory),
                outboxOf(memory, link),
                isWildcard(local),
                HostedWatch(at, link),
            )
        if (firstAt == null) firstAt = at
        hosted.add(entry)
        newcomers++
        byLocal[local] = entry
        watch.tell(DatagramLayer, Level.Debug, passes) { HostMembership(Membership.Added, at) }
        return LinkAdded.Added
    }

    /** Stops hosting the link under [local] and closes it; the machine is told [DatagramRefusal.LinkRefusal.Closed]. Nothing when there is none. */
    fun remove(
        local: PeerKey,
        now: Nanos,
    ) {
        val entry = byLocal[local] ?: return
        inside {
            watch.tell(DatagramLayer, Level.Debug, passes) { HostMembership(Membership.Removed, entry.told.at) }
            lose(entry, DatagramRefusal.LinkRefusal.Closed, Closing.ByHost, now)
        }
    }

    /** Whoever drives the host cannot serve [link] any more, for [why]: it is closed, and the machine is told. Nothing when it is not hosted here. */
    fun lost(
        link: DatagramLink,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (entry.link === link) return inside { lose(entry, why, Closing.Refused(why), now) }
        }
    }

    /** Runs [call], and gives back what links that were lost in it held, once no call of the host's is on the stack. */
    private inline fun <T> inside(call: () -> T): T {
        callsInside++
        try {
            return call()
        } finally {
            callsInside--
            if (callsInside == 0) {
                reapLost()
                if (closed) outlet.free()
            }
        }
    }

    private fun inboxOf(memory: LinkMemory): DatagramInbox =
        when (memory) {
            is LinkMemory.Own -> DatagramInbox(factory, slots.count, slots.slotBytes, cachedPeers = 1)
            is LinkMemory.Shared -> memory.memory.inbox
        }

    private fun outboxOf(
        memory: LinkMemory,
        link: DatagramLink,
    ): DatagramOutbox =
        when (memory) {
            is LinkMemory.Own -> DatagramOutbox(link, factory, slots.count, slots.slotBytes)
            is LinkMemory.Shared -> DatagramOutbox(link, memory.memory)
        }

    /** A link that is hosted no more gives back what it held. */
    private fun freed(entry: Hosted) {
        if (memory is LinkMemory.Own) entry.inbox.free()
        entry.outbox.free()
    }

    /** Nothing more will be sent to or expected from [peer]: every link drops what it keeps for it. */
    fun forget(peer: PeerKey) {
        for (i in hosted.indices) if (!hosted[i].lost) hosted[i].link.forget(peer)
    }

    /**
     * One pass of the loop: receive, flush, send, tell, until nothing is left to do or [maxRounds] passes ran. Answers when to
     * call again: at the machine's time, or soon when the sockets would not take what it wrote, a flood was left unread, or a round was still due.
     */
    fun turn(now: Nanos): DatagramWake {
        if (closed) return DatagramWake.Idle
        return inside { turned(now) }
    }

    private fun turned(now: Nanos): DatagramWake {
        passes.began()
        turns++
        if (observing) tellTurn(now)
        if (wakeDue != NO_WAKE) judgeLate(now)
        var wake = DatagramWake.Idle
        var round = 0
        while (true) {
            round++
            val moreToRead = receiveAll(now)
            if (closed) return DatagramWake.Idle
            wake = calling(now) { machine.onFlush(outlet, now) }
            if (closed) return DatagramWake.Idle
            tellAsked(now)
            val owed = outlet.takeFull()
            val sentBefore = datagramsOut
            val told = sendAll(now) + tellUnrouted(now)
            if (closed) return DatagramWake.Idle
            // A link the machine added in this round is told and read in the next.
            val another = told > 0 || newcomers > 0 || (owed && datagramsOut > sentBefore)
            if (another && round < pace.maxRounds) continue
            // At the bound the round still due is the next turn's: nothing else may come to wake the loop for it.
            if (another || moreToRead) wake = wake.earlier(DatagramWake.at(now))
            break
        }
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (!entry.lost && entry.reading == Reading.Resting) wake = wake.earlier(DatagramWake.at(Nanos(entry.readAgainAt)))
        }
        if (anyPendingToPoll()) wake = wake.earlier(DatagramWake.at(now.after(pace.blockedRetry)))
        if (observing) look(now)
        wakeDue = wake.fold({ NO_WAKE }, { it.raw })
        return wake
    }

    /** A lost link is no longer hosted and gives its memory back. */
    private fun reapLost() {
        var i = hosted.size - 1
        while (i >= 0) {
            val entry = hosted[i]
            if (entry.lost) {
                hosted.removeAt(i)
                freed(entry)
            }
            i--
        }
    }

    /** Tells why this turn ran, when a link is hosted to say it about: the timer, or something that woke the loop before it. */
    private fun tellTurn(now: Nanos) {
        val at = firstAt ?: return
        val due = wakeDue
        watch.tell(DatagramLayer, Level.Debug, passes) {
            HostTurned(
                turns,
                when {
                    due == NO_WAKE -> TurnCause.Woken
                    now.raw >= due -> TurnCause.TimerFired((now.raw - due).nanoseconds)
                    else -> TurnCause.WokenBeforeTimer((due - now.raw).nanoseconds)
                },
                at,
            )
        }
    }

    /** The turn at [now] came after the time the last one asked for: reported when over the bound, to every live link when observed. */
    private fun judgeLate(now: Nanos) {
        val report = LateLoops.deadlineRanLate(firstAt?.name ?: "udp-host", now.raw - wakeDue, turns, lateBoundNanos) ?: return
        LateLoops.report(report)
        if (!observing) return
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (!entry.lost) watch.tell(DatagramLayer, Level.Warning, passes) { DatagramLoopLate(report.late, report.bound, entry.told.at) }
        }
    }

    /** Each live link says what changed about it since the last turn (route, batching, send wait), and the facts for it are told. */
    private fun look(now: Nanos) {
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (entry.lost) continue
            entry.told.turned(now.raw)
            entry.told.looked(watch, passes, entry.link, now.raw)
        }
    }

    /** Closes every link and frees their memory; the machine is told each end was lost, and may be the one that asks, from inside a call. A closed host answers every turn [DatagramWake.Idle]. */
    fun close(now: Nanos) {
        if (closed) return
        closed = true
        firstAt?.let { at -> watch.tell(DatagramLayer, Level.Debug, passes) { HostMembership(Membership.HostClosed, at) } }
        inside {
            for (i in hosted.indices) lose(hosted[i], DatagramRefusal.LinkRefusal.Closed, Closing.ByHost, now)
        }
    }

    private fun tellReady(
        entry: Hosted,
        now: Nanos,
    ) {
        entry.ready = Ready.Told
        newcomers--
        val info = entry.link.info
        calling(now) { machine.onReady(info[LinkFacts.Peer], entry.local, info, now) }
    }

    /** Reads every live link until it is empty. Whether a link was left with datagrams unread (the rounds ran out). */
    private fun receiveAll(now: Nanos): Boolean {
        var left = false
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (entry.lost) continue
            if (entry.ready == Ready.Untold) tellReady(entry, now)
            if (entry.lost || !reads(entry, now)) continue
            var passes = 0
            var count = 0
            var again = false
            while (passes < MAX_RECEIVE_PASSES) {
                passes++
                val cutBefore = entry.inbox.truncatedCount
                entry.inbox.forgetCut()
                count =
                    when (val result = entry.link.receive(entry.inbox)) {
                        is ReceiveResult.Got -> result.count
                        is ReceiveResult.Backlog -> result.count
                        ReceiveResult.Empty -> 0
                        is ReceiveResult.PeerRefused -> {
                            // A hint about one peer: told to the machine, never a reason to close this link or touch another peer.
                            datagramsRefused++
                            if (observing) entry.told.peerRefused(watch, this.passes, result.peer, result.why)
                            calling(now) { machine.onPeerRefused(result.peer, entry.local, result.why, now) }
                            // The machine may have given the link up when it heard that.
                            if (entry.lost) 0 else READ_AGAIN
                        }
                        is ReceiveResult.Refused -> {
                            when (val refusal = result.refusal) {
                                is DatagramRefusal.LinkRefusal -> lose(entry, refusal, Closing.Refused(refusal), now)
                                is DatagramRefusal.NotNow -> if (refusal != DatagramRefusal.NotNow.WouldBlock) rest(entry, refusal, now)
                            }
                            0
                        }
                    }
                again = count == READ_AGAIN
                if (again) {
                    count = 0
                    continue
                }
                if (count > 0) entry.pause.took()
                deliver(entry, count, cutBefore, now)
                if (entry.lost) count = 0
                if (count == 0) break
            }
            // The passes ran out with datagrams still arriving: the next turn reads on.
            if (count > 0 || again) left = true
        }
        return left
    }

    /** Whether [entry]'s link is read at [now]: not while it rests. */
    private fun reads(
        entry: Hosted,
        now: Nanos,
    ): Boolean {
        if (entry.reading == Reading.On) return true
        if (now.raw < entry.readAgainAt) return false
        entry.reading = Reading.On
        entry.pause.readsAgain(now)
        seats.readAgain(entry.link)
        return true
    }

    /** Reading [entry]'s link failed: it is read again after its pause, on the clock the driver turns the host by. */
    private fun rest(
        entry: Hosted,
        why: DatagramRefusal.NotNow,
        now: Nanos,
    ) {
        val pause = entry.pause.failed(now)
        entry.readAgainAt = now.after(pause).raw
        entry.reading = Reading.Resting
        seats.rest(entry.link)
        val failures = entry.pause.failures
        if (observing) entry.told.readsPaused(watch, passes, why, pause, failures)
    }

    private fun deliver(
        entry: Hosted,
        count: Int,
        cutBefore: Long,
        now: Nanos,
    ) {
        val inbox = entry.inbox
        val cut = inbox.truncatedCount - cutBefore
        datagramsTruncated += cut
        var bytes = 0L
        if (observing) {
            for (n in 0 until count) bytes += inbox.length(n)
            if (cut > 0L) {
                entry.told.cutBy(cut)
                watch.tell(DatagramLayer, Level.Warning, passes) { DatagramsTruncated(cut, slots.bytes, entry.told.at) }
            }
            if (count > 0) {
                entry.told.received(count, bytes)
                watch.tell(DatagramLayer, Level.Debug, passes) { DatagramsReceived(count, bytes.bytes, entry.told.at) }
            }
        }
        for (n in 0 until count) {
            // The machine may have removed this link when it was handed the one before.
            if (entry.lost) break
            datagramsIn++
            val arrived = inbox.arrivedOn(n, keys)
            val from = inbox.peer(n, keys)
            if (observing) entry.told.heard(watch, passes, from)
            this.arrived.lend(
                wireFrom = from,
                wireOn = entry.local,
                on = if (arrived.family == PeerFamily.Unknown) entry.local else arrived,
                group = inbox.group(n, keys),
                via = inbox.via(n),
                mark = inbox.mark(n),
                hopLimit = inbox.hopLimit(n),
                payload = inbox.view(n),
            )
            try {
                calling(now) { machine.onDatagram(this.arrived, now) }
            } finally {
                inbox.release()
            }
        }
        var n = 0
        while (n < inbox.cutCount && !entry.lost) {
            val from = inbox.cutPeer(n++, keys)
            calling(now) { machine.onCut(from, entry.local, now) }
        }
        inbox.forgetCut()
    }

    /** Sends what every outbox holds. How many refusals the machine was told. */
    private fun sendAll(now: Nanos): Int {
        var told = 0
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (entry.lost) continue
            val outbox = entry.outbox
            while (outbox.count > 0) {
                val before = outbox.count
                val took =
                    when (val result = entry.link.send(outbox)) {
                        is SendResult.Took -> result.count
                        is SendResult.Refused -> {
                            when (val refusal = result.refusal) {
                                is DatagramRefusal.LinkRefusal -> lose(entry, refusal, Closing.Refused(refusal), now)
                                is DatagramRefusal.NotNow -> Unit
                            }
                            0
                        }
                    }
                if (entry.lost) break
                var sentCount = 0
                var sentBytes = 0L
                for (n in 0 until took) {
                    when (val outcome = outbox.outcome(n)) {
                        is RecordOutcome.Refused -> {
                            datagramsRefused++
                            told++
                            if (observing) entry.told.peerRefused(watch, passes, outbox.target(n), outcome.reason)
                            calling(now) {
                                machine.onPeerRefused(outbox.target(n), endOf(entry, outbox.sourceOf(n)), outcome.reason, now)
                            }
                        }
                        RecordOutcome.Sent -> {
                            datagramsOut++
                            sentCount++
                            if (observing) {
                                sentBytes += outbox.length(n)
                                entry.told.took(watch, passes, outbox.options(n).via())
                            }
                        }
                        // A record inside the taken count that was not settled stays settled as nothing: it was consumed.
                        RecordOutcome.WouldBlock -> datagramsDropped++
                        RecordOutcome.NoBuffers -> {
                            datagramsDropped++
                            if (observing) entry.told.groupDropped(watch, passes, outbox.options(n).via())
                        }
                    }
                }
                if (observing && sentCount > 0) {
                    entry.told.sent(sentCount, sentBytes)
                    watch.tell(DatagramLayer, Level.Debug, passes) { DatagramsSent(sentCount, sentBytes.bytes, entry.told.at) }
                }
                // Told of a refused peer, the machine may have removed this link: what it had to send is gone.
                if (entry.lost) break
                outbox.consume(took)
                if (took == 0 || outbox.count == before) break
            }
            outbox.rest()
        }
        return told
    }

    private fun tellAsked(now: Nanos) {
        if (!outlet.askedAny) return
        val end = outlet.askedUnroutable
        outlet.askedAny = false
        outlet.askedUnroutable = PeerKey.Unknown
        calling(now) { machine.onPeerRefused(PeerKey.Unknown, end, DatagramRefusal.PeerRefusal.NoSuchEnd, now) }
    }

    /** The end the machine wrote from when it named one, else the key the link is hosted under. */
    private fun endOf(
        entry: Hosted,
        named: PeerKey,
    ): PeerKey = if (named.family == PeerFamily.Unknown) entry.local else named

    private fun tellUnrouted(now: Nanos): Int {
        val n = unrouted
        for (i in 0 until n) {
            val at = firstAt
            if (observing && at != null) {
                watch.tell(
                    DatagramLayer,
                    Level.Warning,
                    passes,
                ) { PeerRefused(unroutedTo[i], DatagramRefusal.PeerRefusal.NoSuchEnd, RefusalRun.Alone, at) }
            }
            calling(now) { machine.onPeerRefused(unroutedTo[i], unroutedFrom[i], DatagramRefusal.PeerRefusal.NoSuchEnd, now) }
            unroutedTo[i] = PeerKey.Unknown
            unroutedFrom[i] = PeerKey.Unknown
        }
        unrouted = 0
        return n
    }

    private fun anyPendingToPoll(): Boolean {
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (entry.lost || entry.outbox.count == 0) continue
            // Nobody waits for room at a link that rests.
            if (entry.reading == Reading.Resting) return true
            // A full interface queue (ENOBUFS) is waited out on the timer whatever the link's room wake: its socket takes writes at once.
            if (entry.link.roomWake == RoomWake.Poll || entry.link.sendWait == SendWait.QueueFull) return true
        }
        return false
    }

    private fun lose(
        entry: Hosted,
        why: DatagramRefusal.LinkRefusal,
        closing: Closing,
        now: Nanos,
    ) {
        if (entry.lost) return
        entry.lost = true
        if (entry.ready == Ready.Untold) newcomers--
        if (byLocal[entry.local] === entry) byLocal.remove(entry.local)
        entry.outbox.clear()
        seats.unseat(entry.link)
        // The answer of this close, a LinkClosed.Failed, is dropped on purpose and nobody needs it: the link is already lost for `why`, the
        // first and true cause, which the machine hears in onLinkLost and the observer in LinkEnded; a failure of the close that follows is
        // the same dead socket again, it comes after the link released what it could, and the host has taken the link out of every table and
        // gives its memory back whatever it says.
        val _ = entry.link.close()
        if (observing) {
            entry.told.turned(now.raw)
            entry.told.refusalsOver(watch, passes)
            entry.told.linkEnds(watch, passes)
            watch.tell(
                DatagramLayer,
                Level.Problem,
                passes,
            ) { LinkEnded(closing, entry.told.totals(), entry.told.lifetime(), entry.told.at) }
        }
        entry.lostBecause = why
        lostMeanwhile.add(entry)
        if (inMachine == InMachine.No) tellLost(now)
    }

    /** One call of the machine; what it lost by it, it is told once the call has returned. */
    private inline fun <T> calling(
        now: Nanos,
        call: () -> T,
    ): T {
        inMachine = InMachine.Yes
        val answer =
            try {
                call()
            } finally {
                inMachine = InMachine.No
            }
        if (lostMeanwhile.isNotEmpty()) tellLost(now)
        return answer
    }

    private fun tellLost(now: Nanos) {
        while (lostMeanwhile.isNotEmpty()) {
            val entry = lostMeanwhile.removeAt(0)
            inMachine = InMachine.Yes
            try {
                machine.onLinkLost(entry.local, entry.lostBecause, now)
            } finally {
                inMachine = InMachine.No
            }
        }
    }

    private fun route(from: PeerKey): Hosted? {
        if (from.family == PeerFamily.Unknown) {
            var only: Hosted? = null
            for (i in hosted.indices) {
                if (hosted[i].lost) continue
                if (only != null) return null
                only = hosted[i]
            }
            return only
        }
        val exact = byLocal[from]
        if (exact != null) return if (exact.lost) null else exact
        for (i in hosted.indices) {
            val entry = hosted[i]
            if (!entry.lost && entry.wildcard && entry.local.port == from.port && carries(entry, from.family)) return entry
        }
        return null
    }

    /** A wildcard link carries every end of its family, and an IPv4 end too when it is IPv6's and does not say that it is IPv6 alone. */
    private fun carries(
        entry: Hosted,
        end: PeerFamily,
    ): Boolean =
        entry.local.family == end ||
            (entry.local.family == PeerFamily.V6 && end == PeerFamily.V4 && entry.link.info[LinkFacts.Families] != LinkFamilies.V6)

    private fun unroutable(
        to: PeerKey,
        from: PeerKey,
    ): Put {
        // The machine keeps what it cannot be told of yet: it is asked again once it heard of these.
        if (unrouted == UNROUTED_CAPACITY) return Put.Full
        datagramsDropped++
        unroutedTo[unrouted] = to
        unroutedFrom[unrouted] = from
        unrouted++
        return Put.Taken
    }

    private fun isWildcard(key: PeerKey): Boolean =
        when (key.family) {
            PeerFamily.V4 -> key.lo == 0L
            PeerFamily.V6 -> key.hi == 0L && key.lo == 0L
            PeerFamily.Unknown -> false
        }

    /** What the machine writes through: routes to the outbox of the link `on` names. */
    private inner class HostOutlet : DatagramOutlet {
        private var lent: Hosted? = null

        // A buffer with no room, lent when no link carries `on`: written to, it throws, and the machine sees remaining() == 0 first.
        private val none = factory.allocate(1.bytes).also { it.setLimit(0) }

        private var full = false

        /** The end the machine last asked room on that no link carries, until the host has told it; [PeerKey.Unknown] when none. */
        var askedUnroutable: PeerKey = PeerKey.Unknown
        var askedAny = false

        /** Whether a datagram was refused as [Put.Full] since the last call: the machine owes more than the outbox held. */
        fun takeFull(): Boolean {
            val was = full
            full = false
            return was
        }

        override fun buffer(on: PeerKey): WriteBuffer {
            val entry = route(on)
            lent = entry
            // An end no link carries gives no room to write into. Asking is not sending: the machine is told once after the flush,
            // and it is no datagram refused, dropped or counted, and no reason for another round.
            if (entry == null) {
                askedUnroutable = on
                askedAny = true
            }
            return entry?.outbox?.buffer(on) ?: none
        }

        override fun cut(
            to: PeerKey,
            with: SendOptions,
        ): Put {
            val entry = lent ?: return Put.Full
            lent = null
            return note(entry.outbox.cut(to, with))
        }

        override fun put(
            to: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put {
            val entry = route(on)
            if (entry == null) return note(unroutable(to, on))
            return note(entry.outbox.put(to, on, payload, with))
        }

        private fun note(put: Put): Put {
            if (put == Put.Full) full = true
            return put
        }

        override fun maxPayload(
            to: PeerKey,
            on: PeerKey,
        ): PayloadLimit {
            val entry = route(on) ?: return PayloadLimit.of(slots.slotBytes)
            return entry.outbox.maxPayload(to, on)
        }

        override fun pathEpoch(on: PeerKey): PathEpoch = route(on)?.link?.pathEpoch ?: PathEpoch.First

        override fun carries(end: PeerKey): EndCarried = if (route(end) == null) EndCarried.NoSuchEnd else EndCarried.Yes

        fun free() = none.freeNativeMemory()
    }

    @EngineApi
    companion object {
        private const val MAX_RECEIVE_PASSES = 16
        private const val READ_AGAIN = -1
        private const val UNROUTED_CAPACITY = 16
        private const val NO_WAKE = -1L

        /** A host whose driver calls [turn] and waits on the links itself. All memory is [factory]'s. */
        operator fun invoke(
            machine: DatagramMachine,
            factory: BufferFactory,
            options: HostOptions = HostOptions.Default,
        ): DatagramHost = DatagramHost(machine, factory, options, LinkSeats.Nobody, own(options), Pace())

        /** A host of a loop of many: the loop waits on the links ([seats]), and [memory] serves every host that has no slots of its own. */
        @InternalLinkLoopApi
        fun onLoop(
            machine: DatagramMachine,
            factory: BufferFactory,
            options: HostOptions,
            seats: LinkSeats,
            memory: HostMemory,
        ): DatagramHost =
            when (options.slots) {
                HostSlots.Given -> DatagramHost(machine, factory, options, seats, LinkMemory.Shared(memory), Pace())
                is HostSlots.Own -> DatagramHost(machine, factory, options, seats, own(options), Pace())
            }

        internal fun paced(
            machine: DatagramMachine,
            factory: BufferFactory,
            pace: Pace,
        ): DatagramHost = DatagramHost(machine, factory, HostOptions.Default, LinkSeats.Nobody, own(HostOptions.Default), pace)

        private fun own(options: HostOptions): LinkMemory =
            LinkMemory.Own(
                when (val slots = options.slots) {
                    HostSlots.Given -> DatagramSlots.Standard
                    is HostSlots.Own -> slots.slots
                },
            )
    }
}
