@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's path silence is judged here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.NO_RTT_NANOS
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.PeerTransportParams
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.migrationPermission
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.RouteSilence
import com.ditchoom.transport.network.Spread
import kotlin.time.Duration.Companion.nanoseconds

/** Whether the awaiting-peer probe is to be sent now ([PathCommand.Ping]). */
internal enum class ProbeStep { Rested, Pinged }

/** The news a connection has not recorded in its flight yet. */
internal enum class Unrecorded { None, Silent, Answering }

private enum class WatchPhase { Handshaking, Established }

/** The last comparable read of the active path. [Baselined] is the watch's own, filled in place. */
private sealed interface Progress {
    data object Unread : Progress

    class Baselined : Progress {
        var index = 0L
        var probes = 0L
    }
}

/** The run of unanswered PTO expiries on the active path. */
private sealed interface Run {
    data object None : Run

    /** The expiries are counted by [PathSilence.expiries]. */
    data object Building : Run

    data object Declared : Run

    /** The path is heard and the peer acknowledges nothing of ours ([PathProof]): silent whatever arrives, until it does or another path carries. */
    data object Unreached : Run

    /** The carrying socket is gone: silent whatever arrives or migrates, until another socket carries ([PathSilence.carried]). */
    data object SocketGone : Run
}

/** Whether the path owes an answer to ack-eliciting data handed to quiche since it last answered. */
private sealed interface Owed {
    data object None : Owed

    /** What was owed was asked before a time nobody was here ([PathSilence.unattended]): the path is asked anew in this serve. */
    data object Unattended : Owed

    /** Since [at], the last new send that counts at [tried] ([PathSilence.sends] counts them); the watch wakes for it at [due]. */
    class Owing : Owed {
        var at = 0L
        var tried = 0L
        var due = 0L
        var data: DataOwed = DataOwed.PingsOnly
    }
}

/** What the peer said in its handshake that the watch judges by: whether it allows a move, and how long it may hold an acknowledgement. */
internal class PeerTerms(
    val moves: PeerMigrationPermission,
    val ackDelay: Span,
) {
    companion object {
        /** Nothing said yet: RFC 9000 §18.2's default of 25 ms. */
        val UNKNOWN = PeerTerms(PeerMigrationPermission.NotYetNegotiated, Span(25 * NANOS_PER_MILLI))
    }
}

internal fun peerTermsOf(params: PeerTransportParams): PeerTerms =
    when (params) {
        is PeerTransportParams.NotYetNegotiated -> PeerTerms.UNKNOWN
        is PeerTransportParams.Negotiated -> PeerTerms(params.migrationPermission, Span(params.maxAckDelayMillis * NANOS_PER_MILLI))
    }

private const val NANOS_PER_MILLI = 1_000_000L

internal fun Nanos.sansio() = com.ditchoom.sansio.Nanos(value)

/** The pause to make from [now] where [pause] is meant. */
internal fun Spread.of(
    pause: Span,
    now: Nanos,
): Span = Span(of(pause.nanos.nanoseconds, now.sansio()).inWholeNanoseconds)

/** Whether an answer that is overdue on the active path was told of. */
private enum class Overdue { No, Told }

/** Whether what an [Owed] answer is owed to holds data of the application: a PING alone is never late, so an idle client asks no network. */
private sealed interface DataOwed {
    data object PingsOnly : DataOwed

    /** Data unanswered since [at]; judged late next at [due]. */
    class Unanswered : DataOwed {
        var at = 0L
        var due = 0L
    }
}

/**
 * A client's watch on its active path, inside the connection. With [Silence.On] it samples quiche's PTO expiries of the
 * active path (found by its flag, never by index 0) when quiche's timer fires, resets the run on every arrival, and
 * declares the path [PathNews.Silent] once [SilenceThreshold] is met: at the expiry that meets it, at the run's floor,
 * or once an owed answer is overdue for the path's round trip. The first read after establishment is the baseline; a read of another path or
 * of a counter that went back is a baseline again.
 *
 * Whatever [Silence], an established client with a read waiting, nothing ack-eliciting unanswered and nothing arrived
 * for the floor sends one PING (the awaiting-peer probe): a peer whose flight a NAT rebinding lost then learns the new
 * address. Each probe doubles the next wait, up to the probe cap; data handed to a reader resets it. Every state is the
 * watch's own object, so a sample, an arrival or a wake allocates nothing.
 */
@Confined
internal class PathSilence(
    private val facts: PathFacts,
    rule: SilenceRule,
    private val threshold: SilenceThreshold = SilenceThreshold.SHIPPED,
) {
    private val watch = rule.watch
    private val cap = rule.probeCap.nanos
    private val cell = rule.news
    private val read = Progress.Baselined()
    private var progress: Progress = Progress.Unread
    private val expiries = RouteSilence(threshold.expiriesLimit)

    /** The oldest send without an answer, and what was tried after it: new sends and expiries. */
    private val sends = RouteSilence(threshold.sendsLimit)
    private val proof = PathProof(facts, threshold)
    private var run: Run = Run.None
    private var goneAt = Nanos(0L)
    private val owing = Owed.Owing()
    private var owed: Owed = Owed.None
    private var phase = WatchPhase.Handshaking
    private var peer = PeerTerms.UNKNOWN
    private val dataSince = DataOwed.Unanswered()
    private var handedSeen = 0L
    private var dataSeen = 0L
    private var handedUpSeen = 0L
    private var quietSince = 0L
    private val spread = rule.spread

    /** The wait for the awaiting-peer probe, and how long the next one is meant to be. */
    private var pause = threshold.floor.nanos
    private var interval = threshold.floor.nanos
    private var news: PathNews = PathNews.Answering

    /** What [news], when it is [PathNews.Answering], rests on. */
    private var answer = Answer.Current

    /** Whether the path stopped answering, and the number its next packet had then: an acknowledgement below it is of what was sent before. */
    private val stoppedAt = Stopped.AtPacket()
    private var stopped: Stopped = Stopped.Not
    private var recorded: PathNews = PathNews.Answering

    /** The handshake completed, so the path is known good: the baseline is read. */
    fun baseline() {
        phase = WatchPhase.Established
        owed = Owed.None
        proof.begin()
        if (run is Run.SocketGone) return
        when (watch) {
            Silence.Off -> Unit
            Silence.On -> {
                noRun()
                peer = facts.peerTerms()
                facts.activeProbes().fold(none = { progress = Progress.Unread }, read = { index, probes ->
                    rebase(index, probes)
                })
                if (news !is PathNews.Answering) tell(PathNews.Answering)
            }
        }
    }

    /**
     * The active path is new at [now], migrated to or reopened under the connection: it is judged afresh. A run, an owed
     * answer and the probe's backoff of the old path end, and it is [PathNews.Unheard] until a datagram arrives on it ([answered]).
     */
    fun newPath(now: Nanos) {
        quietSince = now.value
        owed = Owed.None
        proof.newPath(now)
        firstPause()
        if (watch == Silence.Off || run is Run.SocketGone) return
        noRun()
        progress = Progress.Unread
        facts.activeProbes().fold(none = { Unit }, read = { index, probes -> rebase(index, probes) })
        if (news !is PathNews.Unheard) tell(PathNews.Unheard)
    }

    /**
     * The carrying socket failed for good at [now]: nothing is left to judge, so the path is silent from now, whatever [Silence] says, until
     * another socket carries.
     */
    fun socketGone(now: Nanos) {
        if (run is Run.SocketGone) return
        run = Run.SocketGone
        goneAt = now
        tell(PathNews.Silent)
    }

    /** The loop has another socket carry at [now]: a path that was silent for want of one is judged afresh. */
    fun carried(now: Nanos) {
        if (run !is Run.SocketGone) return
        noRun()
        newPath(now)
        if (news !is PathNews.Unheard) tell(PathNews.Unheard)
    }

    /** What the watch says of the active path now. */
    fun now(): PathNews = news

    /** Whether the path is silent for want of a socket. */
    fun withoutSocket(): Boolean = run is Run.SocketGone

    /** At [now], for how long the peer has not answered on a silent path. One whose socket went is silent since then. */
    fun silentFor(now: Nanos): Span {
        val first =
            when (run) {
                is Run.Unreached -> proof.since
                is Run.Declared, is Run.Building -> if (owed is Owed.Owing) return Span(now.value - owing.at) else expiries.since
                is Run.SocketGone -> return Span(now.value - goneAt.value)
                is Run.None -> return Span(0L)
            }
        return first.fold(nothingOpen = { Span(0L) }, at = { Span(now.value - it.raw) })
    }

    /** A datagram arrived at [now]: the path answered, unless the peer is known to hear nothing of ours ([read]). */
    fun answered(now: Nanos) {
        quietSince = now.value
        owed = Owed.None
        if (run is Run.SocketGone || run is Run.Unreached) return
        noRun()
        // Whatever arrives, it answers: whether it answers what was sent since the path stopped answering is read with [read], once quiche has it.
        if (news !is PathNews.Answering) tell(PathNews.Answering, if (stopped === Stopped.Not) Answer.Current else Answer.Stale)
    }

    /** quiche read the datagram [answered] was told of: what the peer acknowledged by now is counted, for the paths [acks] says. */
    fun read(acks: Acks) {
        if (watch == Silence.Off) return
        // Read only while an answer rests on nothing sent since: a path that answers costs no call.
        val at = stopped
        if (answer == Answer.Stale && at is Stopped.AtPacket && facts.answeredTo() > at.next) tell(PathNews.Answering)
        val now = Nanos(quietSince)
        when (run) {
            is Run.SocketGone, is Run.Declared -> Unit
            is Run.None, is Run.Building -> proof.heard(now, acks)
            is Run.Unreached ->
                if (proof.again(now, acks) == Reached.Yes) {
                    noRun()
                    tell(PathNews.Answering)
                }
        }
    }

    /** At [now], a path that is heard and whose peer has acknowledged nothing for as long as [SilenceThreshold.proofTime] is silent too. */
    fun unreached(
        now: Nanos,
        acks: Acks,
    ) {
        if (watch == Silence.Off || phase == WatchPhase.Handshaking) return
        when (run) {
            is Run.SocketGone, is Run.Declared, is Run.Unreached -> return
            is Run.None, is Run.Building -> Unit
        }
        if (now.value - proof.since.fold(nothingOpen = { now.value }, at = { it.raw }) < threshold.heldFor(peer.ackDelay).nanos) return
        if (proof.reached(now, acks) == Reached.Yes) return
        run = Run.Unreached
        tell(PathNews.Silent)
    }

    /**
     * Nobody was here for a while, to ask or to hear: that time counts for nothing. What was asked before it is no reason to call the path
     * silent; an answer still owed is asked for again at once ([probe]) and has its whole time from there. A path called silent before stays so.
     */
    fun unattended() {
        when (run) {
            is Run.Declared, is Run.Unreached, is Run.SocketGone -> return
            is Run.Building, is Run.None -> noRun()
        }
        proof.begin()
        if (owed is Owed.Owing) owed = Owed.Unattended
    }

    /** By [now], [data] hand-offs of the application's (stream data, datagrams) and [pings] of the keep-alive's were made in all. */
    fun handed(
        now: Nanos,
        data: Long,
        pings: Long,
    ) {
        val count = data + pings
        if (count == handedSeen) return
        handedSeen = count
        owe(now)
        if (data == dataSeen) return
        dataSeen = data
        if (owing.data is DataOwed.PingsOnly) dataOwed(now)
    }

    private fun dataOwed(now: Nanos) {
        dataSince.at = now.value
        dataSince.due = (now + SilenceThreshold.LATE_FLOOR.nanos).value
        owing.data = dataSince
    }

    /** quiche's timer fired at [now]: the active path's expiries are read and the run grows, or is declared. */
    fun sample(now: Nanos) {
        if (watch == Silence.Off) return
        facts.activeProbes().fold(none = { Unit }, read = { index, probes -> fold(now, index, probes) })
    }

    /** At [now], a run past the count is declared at its floor, and an owed answer that is overdue is declared. */
    fun verdict(now: Nanos) {
        if (watch == Silence.Off) return
        when (run) {
            is Run.Declared, is Run.Unreached, is Run.SocketGone -> return
            is Run.Building -> if (expiries.silentAt(threshold.floorTime).isBy(now.sansio())) return declare()
            is Run.None -> Unit
        }
        if (progress !is Progress.Baselined) return
        val o = owed
        if (o is Owed.Owing) late(now, o)
        // Nothing is read before the floor, so a path that answers costs no call.
        if (o !is Owed.Owing || now.value - o.at < threshold.floor.nanos) return
        val age = Span(now.value - o.at)
        val held = threshold.heldFor(peer.ackDelay)
        if (age < held) {
            o.due = o.at + held.nanos
            return
        }
        val roundTrip = roundTrip()
        val overdue = threshold.overdue(roundTrip)
        if (sends.silentAt(overdue.nanos.nanoseconds).isBy(now.sansio())) return declare()
        o.due = o.at + (if (age < overdue) overdue else threshold.patience).nanos
    }

    /** At [now], data owed an answer for longer than the path takes three PTOs is late: told once, until the path answers or is silent. */
    private fun late(
        now: Nanos,
        o: Owed.Owing,
    ) {
        val since =
            when (val d = o.data) {
                is DataOwed.PingsOnly -> return
                is DataOwed.Unanswered -> d
            }
        if (overdue() == Overdue.Told || now.value < since.due) return
        since.due = since.at + threshold.late(roundTrip(), peer.ackDelay).nanos
        if (now.value >= since.due) tell(PathNews.Late)
    }

    /** Whether an answer the active path owes was told to be late, or the path silent. */
    private fun overdue(): Overdue =
        when (news) {
            is PathNews.Answering, is PathNews.Unheard -> Overdue.No
            is PathNews.Late, is PathNews.Silent -> Overdue.Told
        }

    /** How long an answer may take on the active path before it is late. */
    fun lateAfter(): Span = threshold.late(roundTrip(), peer.ackDelay)

    /** Whether a path that answers after [there] is to carry in place of the active one: that stopped answering, or is clearly slower. One never timed is not. */
    fun isWorseThan(there: Span): Boolean {
        if (overdue() == Overdue.Told) return true
        val here = facts.activeRttNanos()
        return here != NO_RTT_NANOS && IntoVpn.isBetter(there.nanos.nanoseconds, here.nanoseconds)
    }

    /** The active path's round trip; none reads as one so long that only the patience decides. */
    private fun roundTrip(): Span {
        val nanos = facts.activeRttNanos()
        return if (nanos == NO_RTT_NANOS) threshold.patience else Span(nanos)
    }

    /**
     * The awaiting-peer probe at [now], with [readers] reads waiting and [handedUp] arrivals handed up in all: one PING
     * is to be sent once the wait passed, the next wait doubled. One is sent at once for an answer that is owed since before a time nobody was
     * here, whoever reads.
     */
    fun probe(
        now: Nanos,
        readers: Int,
        handedUp: Long,
    ): ProbeStep {
        if (handedUp != handedUpSeen) {
            handedUpSeen = handedUp
            firstPause()
        }
        if (owed !is Owed.Unattended) {
            val due = probeDue(readers, never = { return ProbeStep.Rested }, at = { it })
            if (now.value < due) return ProbeStep.Rested
            interval = minOf(interval * 2, cap)
            pause = minOf(spread.of(Span(interval), now).nanos, cap)
        }
        quietSince = now.value
        owe(now)
        return ProbeStep.Pinged
    }

    /** Offers the times the probe, the run's floor and an owed answer's verdict fall due. */
    fun offerWake(
        sink: WakeSink,
        readers: Int,
    ) {
        probeDue(readers, never = { Unit }, at = { sink.offer(Nanos(it)) })
        if (watch == Silence.Off) return
        val r = run
        if (r is Run.Declared || r is Run.Unreached || r is Run.SocketGone) return
        if (r is Run.Building) expiries.silentAt(threshold.floorTime).fold(notYet = {}, at = { sink.offer(Nanos(it.raw)) })
        val o = owed
        if (o !is Owed.Owing || progress !is Progress.Baselined) return
        sink.offer(Nanos(o.due))
        val data = o.data
        if (data is DataOwed.Unanswered && overdue() == Overdue.No) sink.offer(Nanos(data.due))
    }

    /** The news since it was last asked, taken once. */
    fun unrecorded(): Unrecorded {
        val now = news
        if (now === recorded) return Unrecorded.None
        return when (now) {
            // Neither stopped nor answered: the flight names the move that was made, or is asked for.
            is PathNews.Unheard, is PathNews.Late -> Unrecorded.None
            is PathNews.Silent -> Unrecorded.Silent.also { recorded = now }
            is PathNews.Answering -> Unrecorded.Answering.also { recorded = now }
        }
    }

    /**
     * When the awaiting-peer probe falls due with [readers] reads waiting: [never] unless the connection is established,
     * a read waits and nothing ack-eliciting is unanswered. [probe] and [offerWake] both ask this, so a wake is never
     * offered for a probe that would not be sent.
     */
    private inline fun <R> probeDue(
        readers: Int,
        never: () -> R,
        at: (Long) -> R,
    ): R =
        if (phase == WatchPhase.Established && readers > 0 && owed is Owed.None) {
            at((Nanos(quietSince) + pause).value)
        } else {
            never()
        }

    private fun firstPause() {
        interval = threshold.floor.nanos
        pause = interval
    }

    private fun owe(now: Nanos) {
        if (phase == WatchPhase.Handshaking) return
        if (watch == Silence.On) proof.asked(now)
        if (owed is Owed.Owing) {
            if (now.value - owing.tried < threshold.tryApart.nanos) return
            sends.asked(now.sansio())
            owing.tried = now.value
            return
        }
        val before = if (owed is Owed.Unattended) owing.data else DataOwed.PingsOnly
        owing.at = now.value
        owing.data = DataOwed.PingsOnly
        if (before is DataOwed.Unanswered) dataOwed(now)
        sends.forget()
        sends.asked(now.sansio(), times = 1L + expiries.unanswered)
        owing.tried = now.value
        owing.due = (now + threshold.floor.nanos).value
        owed = owing
    }

    /** One read of the active path: a run grows by the expiries since the last read of the same path, and is judged. */
    private fun fold(
        now: Nanos,
        index: Long,
        probes: Long,
    ) {
        val comparable =
            when (val was = progress) {
                is Progress.Unread -> false
                is Progress.Baselined -> was.index == index && probes >= was.probes
            }
        if (!comparable) {
            owed = Owed.None
            return rebase(index, probes)
        }
        val more = probes - read.probes
        read.probes = probes
        if (more == 0L) return
        when (run) {
            is Run.None -> {
                run = Run.Building
            }
            is Run.Building -> Unit
            is Run.Declared, is Run.Unreached, is Run.SocketGone -> return
        }
        proof.asked(now)
        expiries.asked(now.sansio(), more)
        if (owed is Owed.Owing) sends.asked(now.sansio(), more)
        if (expiries.silentAt(threshold.floorTime).isBy(now.sansio())) declare()
    }

    /** The path at [index], with [probes] expiries so far, is the one judged from here: no run. */
    private fun rebase(
        index: Long,
        probes: Long,
    ) {
        read.index = index
        read.probes = probes
        progress = read
        if (run is Run.SocketGone) return
        noRun()
        if (overdue() == Overdue.Told) tell(PathNews.Unheard)
    }

    private fun noRun() {
        run = Run.None
        expiries.forget()
    }

    private fun declare() {
        run = Run.Declared
        tell(PathNews.Silent)
    }

    private fun tell(
        now: PathNews,
        answers: Answer = Answer.Current,
    ) {
        val was = news
        news = now
        answer = answers
        when (now) {
            is PathNews.Late, is PathNews.Silent ->
                // Unheard was not stopped: it is a path not heard yet, and what its asks were is not read.
                if (was is PathNews.Answering || was is PathNews.Unheard) {
                    stoppedAt.next = facts.nextPacket()
                    stopped = stoppedAt
                }
            is PathNews.Answering -> if (answers == Answer.Current) stopped = Stopped.Not
            is PathNews.Unheard -> stopped = Stopped.Not
        }
        cell.tell(now, leave(now), answers)
    }

    /** Whether the path could be left as it is told [now]. One where nothing is overdue is not left, so nothing is read for it. */
    private fun leave(now: PathNews): Leave {
        val kept =
            when (now) {
                is PathNews.Answering, is PathNews.Unheard -> return Leave.Impossible
                is PathNews.Late -> Rebinds.RESERVED_IDS
                is PathNews.Silent -> 0L
            }
        return when (peer.moves) {
            is PeerMigrationPermission.Permitted -> if (facts.spareIds() > kept) Leave.Possible else Leave.Impossible
            is PeerMigrationPermission.Forbidden, is PeerMigrationPermission.NotYetNegotiated -> Leave.Impossible
        }
    }
}

/** Whether the carrying path stopped answering, and where its packet numbers stood when it did. */
private sealed interface Stopped {
    data object Not : Stopped

    /** The watch's own, filled in place: telling a stop allocates nothing. */
    class AtPacket : Stopped {
        var next = 0L
    }
}
