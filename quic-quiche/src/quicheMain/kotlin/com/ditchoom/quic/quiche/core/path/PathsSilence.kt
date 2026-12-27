@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's path silence is judged here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.NO_RTT_NANOS
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.PeerTransportParams
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.migrationPermission

/** Whether a serve sent the awaiting-peer probe. */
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

/** The run of unanswered PTO expiries on the active path. [Building] and [Declared] are the watch's own, filled in place. */
private sealed interface Run {
    data object None : Run

    class Building : Run {
        var expiries = 0L
        var since = 0L
    }

    class Declared : Run {
        var since = 0L
    }

    /** The carrying socket is gone: silent whatever arrives or migrates, until another socket carries ([PathSilence.carried]). */
    data object SocketGone : Run
}

/** Whether the path owes an answer to ack-eliciting data handed to quiche since it last answered. */
private sealed interface Owed {
    data object None : Owed

    /** Since [at], with [tries] new sends after it, the last counted at [tried]; the watch wakes for it at [due]. */
    class Owing : Owed {
        var at = 0L
        var tries = 0L
        var tried = 0L
        var due = 0L
        var data: DataOwed = DataOwed.PingsOnly
    }
}

/** What the peer said in its handshake that the watch judges by: whether it allows a move, and how long it may hold an acknowledgement. */
private class PeerTerms(
    val moves: PeerMigrationPermission,
    val ackDelay: Span,
) {
    companion object {
        /** Nothing said yet: RFC 9000 §18.2's default of 25 ms. */
        val UNKNOWN = PeerTerms(PeerMigrationPermission.NotYetNegotiated, Span(25 * NANOS_PER_MILLI))
    }
}

private fun peerTermsOf(params: PeerTransportParams): PeerTerms =
    when (params) {
        is PeerTransportParams.NotYetNegotiated -> PeerTerms.UNKNOWN
        is PeerTransportParams.Negotiated -> PeerTerms(params.migrationPermission, Span(params.maxAckDelayMillis * NANOS_PER_MILLI))
    }

private const val NANOS_PER_MILLI = 1_000_000L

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
    private val q: QuicheConnRef,
    rule: SilenceRule,
    private val threshold: SilenceThreshold = SilenceThreshold.SHIPPED,
) {
    private val watch = rule.watch
    private val cap = rule.probeCap.nanos
    private val cell = rule.news
    private val read = Progress.Baselined()
    private var progress: Progress = Progress.Unread
    private val building = Run.Building()
    private val declared = Run.Declared()
    private var run: Run = Run.None
    private val owing = Owed.Owing()
    private var owed: Owed = Owed.None
    private var phase = WatchPhase.Handshaking
    private var peer = PeerTerms.UNKNOWN
    private val dataSince = DataOwed.Unanswered()
    private var handedSeen = 0L
    private var dataSeen = 0L
    private var handedUpSeen = 0L
    private var quietSince = 0L
    private var interval = threshold.floor.nanos
    private var news: PathNews = PathNews.Answering
    private var recorded: PathNews = PathNews.Answering

    /** The handshake completed, so the path is known good: the baseline is read. */
    fun baseline() {
        phase = WatchPhase.Established
        owed = Owed.None
        if (run is Run.SocketGone) return
        when (watch) {
            Silence.Off -> Unit
            Silence.On -> {
                run = Run.None
                peer = peerTermsOf(q.api.connPeerTransportParams(q.handle))
                ActiveProbes(q.api.connActivePathProbes(q.handle)).fold(none = { progress = Progress.Unread }, read = { index, probes ->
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
        interval = threshold.floor.nanos
        if (watch == Silence.Off || run is Run.SocketGone) return
        run = Run.None
        progress = Progress.Unread
        ActiveProbes(q.api.connActivePathProbes(q.handle)).fold(none = { Unit }, read = { index, probes -> rebase(index, probes) })
        if (news !is PathNews.Unheard) tell(PathNews.Unheard)
    }

    /**
     * The carrying socket failed for good: nothing is left to judge, so the path is silent from now, whatever [Silence] says, until
     * another socket carries.
     */
    fun socketGone() {
        if (run is Run.SocketGone) return
        run = Run.SocketGone
        tell(PathNews.Silent)
    }

    /** The loop has another socket carry at [now]: a path that was silent for want of one is judged afresh. */
    fun carried(now: Nanos) {
        if (run !is Run.SocketGone) return
        run = Run.None
        newPath(now)
        if (news !is PathNews.Unheard) tell(PathNews.Unheard)
    }

    /** What the watch says of the active path now. */
    fun now(): PathNews = news

    /** A datagram arrived at [now]: the path answered. */
    fun answered(now: Nanos) {
        quietSince = now.value
        owed = Owed.None
        if (run is Run.SocketGone) return
        run = Run.None
        if (news !is PathNews.Answering) tell(PathNews.Answering)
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
        if (owing.data is DataOwed.Unanswered) return
        dataSince.at = now.value
        dataSince.due = (now + SilenceThreshold.LATE_FLOOR.nanos).value
        owing.data = dataSince
    }

    /** quiche's timer fired at [now]: the active path's expiries are read and the run grows, or is declared. */
    fun sample(now: Nanos) {
        if (watch == Silence.Off) return
        ActiveProbes(q.api.connActivePathProbes(q.handle)).fold(none = { Unit }, read = { index, probes -> fold(now, index, probes) })
    }

    /** At [now], a run past the count is declared at its floor, and an owed answer that is overdue is declared. */
    fun verdict(now: Nanos) {
        if (watch == Silence.Off) return
        when (val r = run) {
            is Run.Declared, is Run.SocketGone -> return
            is Run.Building ->
                if (r.expiries >= threshold.expiries && threshold.isMetBy(r.expiries, Span(now.value - r.since))) return declare(r.since)
            is Run.None -> Unit
        }
        if (progress !is Progress.Baselined) return
        val o = owed
        if (o is Owed.Owing) late(now, o)
        // Nothing is read before the floor, so a path that answers costs no call.
        if (o !is Owed.Owing || now.value - o.at < threshold.floor.nanos) return
        val age = Span(now.value - o.at)
        val roundTrip = roundTrip()
        if (threshold.isMetByUnansweredSends(age, o.tries + expired(), roundTrip)) return declare(o.at)
        val overdue = threshold.overdue(roundTrip)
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

    /** The active path's round trip; none reads as one so long that only the patience decides. */
    private fun roundTrip(): Span {
        val nanos = q.api.connActivePathRttNanos(q.handle)
        return if (nanos == NO_RTT_NANOS) threshold.patience else Span(nanos)
    }

    /** The expiries of the run standing now. */
    private fun expired(): Long =
        when (val r = run) {
            is Run.Building -> r.expiries
            is Run.None, is Run.Declared, is Run.SocketGone -> 0L
        }

    /**
     * The awaiting-peer probe at [now], with [readers] reads waiting and [handedUp] arrivals handed up in all: one PING
     * once the wait passed, the next wait doubled.
     */
    fun probe(
        now: Nanos,
        readers: Int,
        handedUp: Long,
    ): ProbeStep {
        if (handedUp != handedUpSeen) {
            handedUpSeen = handedUp
            interval = threshold.floor.nanos
        }
        val due = probeDue(readers, never = { return ProbeStep.Rested }, at = { it })
        if (now.value < due) return ProbeStep.Rested
        q.api.connSendAckEliciting(q.handle)
        quietSince = now.value
        interval = minOf(interval * 2, cap)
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
        if (r is Run.Declared || r is Run.SocketGone) return
        if (r is Run.Building && r.expiries >= threshold.expiries) sink.offer(Nanos(r.since) + threshold.floor.nanos)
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
            at((Nanos(quietSince) + interval).value)
        } else {
            never()
        }

    private fun owe(now: Nanos) {
        if (phase == WatchPhase.Handshaking) return
        if (owed is Owed.Owing) {
            if (now.value - owing.tried < threshold.tryApart.nanos) return
            owing.tries++
            owing.tried = now.value
            return
        }
        owing.at = now.value
        owing.data = DataOwed.PingsOnly
        owing.tries = 0L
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
        val expired = probes - read.probes
        read.probes = probes
        if (expired == 0L) return
        when (val r = run) {
            is Run.None -> {
                building.expiries = expired
                building.since = now.value
                run = building
            }
            is Run.Building -> r.expiries += expired
            is Run.Declared, is Run.SocketGone -> return
        }
        if (threshold.isMetBy(building.expiries, Span(now.value - building.since))) declare(building.since)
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
        run = Run.None
        if (overdue() == Overdue.Told) tell(PathNews.Unheard)
    }

    private fun declare(at: Long) {
        declared.since = at
        run = declared
        tell(PathNews.Silent)
    }

    private fun tell(now: PathNews) {
        news = now
        cell.tell(now, leave(now))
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
            is PeerMigrationPermission.Permitted -> if (q.api.connAvailableDcids(q.handle) > kept) Leave.Possible else Leave.Impossible
            is PeerMigrationPermission.Forbidden, is PeerMigrationPermission.NotYetNegotiated -> Leave.Impossible
        }
    }
}
