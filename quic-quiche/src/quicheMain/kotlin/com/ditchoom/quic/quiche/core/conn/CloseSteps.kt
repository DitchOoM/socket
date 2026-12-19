package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.CloseAsked
import com.ditchoom.quic.CloseDatagramSent
import com.ditchoom.quic.CloseHow
import com.ditchoom.quic.CloseNotSent
import com.ditchoom.quic.CloseNotSentWhy
import com.ditchoom.quic.CloseReceived
import com.ditchoom.quic.CloseWent
import com.ditchoom.quic.ConnectionOver
import com.ditchoom.quic.PathLabel
import com.ditchoom.quic.PeerCloseKind
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.life.Ending
import com.ditchoom.quic.quiche.core.life.Flushed
import com.ditchoom.quic.quiche.core.life.Holding
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.LifeStep
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.Refusal
import com.ditchoom.quic.quiche.core.life.refusalOf
import com.ditchoom.quic.quiche.core.observe.info
import com.ditchoom.quic.quiche.core.observe.leveled
import com.ditchoom.quic.quiche.core.observe.warning
import com.ditchoom.quic.quiche.core.path.Outgoing
import com.ditchoom.quic.quiche.core.stream.Nobody
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.udp.Room
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.Foreign
import com.ditchoom.sansio.Level
import kotlinx.coroutines.Runnable

/** Retries the streams quiche lets go on, and hands up the ones the peer opened, as [arrival]. */
internal fun ConnParts.wakeStreams(arrival: Arrival) {
    streams.wake()
    streams.takeIncoming { sink.incoming(it, arrival) }
}

/**
 * The close point, at [now], in the connection's order of work: the close [choice] asks for begins, to end with [end],
 * and from here no stream accepts data. What was accepted before it is delivered as [choice] says.
 */
internal fun ConnParts.close(
    choice: CloseChoice,
    end: ConnEnd,
    now: Nanos,
    by: CloseAsker = CloseAsker.Library,
) {
    flight.facts.info {
        when (choice) {
            is CloseChoice.Graceful ->
                CloseAsked(
                    it,
                    QuicError.NoError,
                    CloseHow.Graceful,
                    by,
                    when (choice.waits) {
                        DrainUntil.Acknowledged -> CloseWaits.PeerAcks
                        DrainUntil.PeerDone -> CloseWaits.PeerClose
                    },
                )
            is CloseChoice.Immediate -> CloseAsked(it, choice.error, CloseHow.Immediate, by, CloseWaits.Immediate)
        }
    }
    handing(errorHanded(choice)) { life.close(choice, end, now, streams::closePoint) }
}

/** quiche refused what the peer sent and holds the CONNECTION_CLOSE that says why: the close point, and it leaves in the next write. */
internal fun ConnParts.quicheCloses() {
    slots.ack.mustWrite()
    life.quicheCloses(streams::closePoint)
}

internal fun ConnParts.refusal(): Refusal = refusalOf(life.view())

/**
 * The start of the end, inside: [end] is recorded once and the answer says how a close asked of the connection went.
 * A handshake that completed in the serve that ends the connection is reported first where it counts ([announceAtEnd]);
 * that report runs before the end is recorded, so a throw in it is contained like any work's and the end still follows.
 * The deadline goes, and the end goes into the flight recording.
 */
internal fun ConnParts.ending(
    now: Nanos,
    end: ConnEnd,
): Ending {
    if (life.view() is Life.Over) return Ending.Already
    announceAtEnd(now, slots.paths, end)
    val ending = handing(QuicError.NoError) { life.end(end) }
    when (ending) {
        is Ending.First -> {
            timer.disarm()
            tellPeerClose(end)
            recordEnd(now, end)
        }
        is Ending.Already -> Unit
    }
    return ending
}

/** The end of the end, inside: the sink publishes it first, so a resumed caller can read it; then work fails. */
internal fun ConnParts.ended(
    end: ConnEnd,
    held: HeldReads,
    outcome: CloseOutcome,
) {
    if (sink.wantsTotals()) {
        when (val read = slots.paths.stats()) {
            is QuicStatsRead.Read -> sink.totals(read.stats.bytesReceived, read.stats.bytesSent)
            is QuicStatsRead.Ended -> Unit
        }
    }
    flight.facts.info {
        val unread = held.unread()
        ConnectionOver(it, outcome.went(), unread.bytes.toInt().bytes, unread.streams, unsentStreams(), unread.messages)
    }
    sink.ended(end, held, outcome, handshake.fate())
    inbox.shut(end) { work ->
        if (work is CopiedWork) ingress.copyGone()
        work.gone(end)
    }
    streams.endAll(end)
    slots.datagrams.endAll(end)
    flight.toTrace()
}

/**
 * How the connection ended once quiche [said][LifeStep] it closed or drains. A drain, the peer's CONNECTION_CLOSE having
 * arrived, ends it for its callers now, while it keeps its ids until quiche's draining time.
 */
internal fun ConnParts.quicheEnded(
    now: Nanos,
    quiche: LifeStep,
    paths: Paths,
): ConnEnd {
    when (quiche) {
        LifeStep.Draining -> life.drains(timer.drainEnds(now))
        LifeStep.Open, LifeStep.Closed -> Unit
    }
    return paths.endOf(network.endOf(life.quicheEnd()))
}

/**
 * A flush is judged after the serve's write, so what the close point queued (a stream's reset) leaves before the
 * CONNECTION_CLOSE; a flush that is over writes the close into [out] at once. [LifeStep.Closed] when handing quiche the
 * close closed it with nothing to write.
 */
internal fun ConnParts.flushStep(
    now: Nanos,
    out: SendBatch,
    paths: Paths,
): LifeStep =
    when (handing(QuicError.NoError) { life.flushStep(now) }) {
        Flushed.Waiting -> LifeStep.Open
        Flushed.Handed -> LifeStep.Open.also { writeOut(out, paths) }
        Flushed.Closed -> LifeStep.Closed
    }

/** Whether the end reads out what quiche holds for the streams and datagrams, or only notes which streams were live. */
internal enum class HoldAtEnd { ReadOut, LiveOnly }

/**
 * At the end at [now], with quiche still alive: what it holds for every stream still being received, for the reads
 * after the end, a reader parked on one among them, and the datagrams no receive took, for the receives after it. A
 * handshake that never completed holds nothing, as what it received may be a 0-RTT replay. The datagrams are read out
 * last, so a stream's read-out that throws leaves none of them read. Allocates; once per connection.
 */
internal fun ConnParts.heldAtEnd(
    how: HoldAtEnd,
    now: Nanos,
): HeldReads {
    val held = HashMap<Long, HeldStream>()
    val live = HashMap<Long, HeldTake>()
    val readOut = how == HoldAtEnd.ReadOut && handshake.reached() == Progress.Established
    var readAll = false
    try {
        streams.forEachEntry { entry ->
            live[entry.id.id] = afterTheEnd(entry.received)
            if (readOut && entry.received is Side.Open) {
                val one = endHold.stream(entry.id)
                if (one.owed() == Owed.Yes) held[entry.id.id] = one
            }
        }
        readAll = true
    } finally {
        // The streams read out before the one that threw have no owner now.
        if (!readAll) held.values.forEach { it.free() }
    }
    val datagrams =
        when (how) {
            HoldAtEnd.LiveOnly -> HeldDatagrams.None
            HoldAtEnd.ReadOut ->
                keepingStreams(
                    held,
                ) { slots.datagrams.heldAtEnd(now, if (readOut) DatagramHold.ReadOut else DatagramHold.Drop) }
        }
    return HeldReads(held, live, datagrams, UndeliveredStreams.of(streams, streams.io))
}

/** What [read] answered; a read that throws frees what was [held] for the streams, which nobody else will. */
private inline fun keepingStreams(
    held: Map<Long, HeldStream>,
    read: () -> HeldDatagrams,
): HeldDatagrams {
    var kept = StreamsKept.No
    try {
        return read().also { kept = StreamsKept.Yes }
    } finally {
        when (kept) {
            StreamsKept.Yes -> Unit
            StreamsKept.No -> held.values.forEach { it.free() }
        }
    }
}

private enum class StreamsKept { Yes, No }

/**
 * What a read of a live stream with nothing held takes after the end, by how its receiving side stood: a FIN or a reset
 * the stream's last read already took the bytes before, as before the end; the close otherwise.
 */
private fun afterTheEnd(received: Side): HeldTake =
    when (received) {
        is Side.Finished -> HeldTake.Finished
        is Side.Reset -> HeldTake.Reset(received.code)
        is Side.Open, is Side.Stopped, is Side.Refused, is Side.Abandoned, is Side.NotPart -> HeldTake.Closed
    }

/** At the end: a client's unused ticket goes back, and the end goes into the flight recording. */
internal fun ConnParts.recordEnd(
    now: Nanos,
    end: ConnEnd,
) {
    ticketAtEnd()
    flight.ended(now, end)
    recordOwedAtEnd()
    flight.keepEnded(role, end)
}

/** Whether a write carried the close's CONNECTION_CLOSE. */
internal enum class CloseSent { Yes, No }

/**
 * After a write while the close is with quiche: once quiche drains, that write's last datagram carried the
 * CONNECTION_CLOSE, which is kept to answer late datagrams until quiche's draining time.
 */
internal fun ConnParts.keepClose(
    now: Nanos,
    out: SendBatch,
): CloseSent {
    if (!life.closeSent()) return CloseSent.No
    val until = timer.drainEnds(now)
    if (egress.last() == LastOut.Dropped) {
        when (val to = slots.paths.closeRedirect()) {
            is Outgoing.To -> egress.sendDroppedTo(out, to, flight)
            is Outgoing.Dropped -> Unit
        }
    }
    when (egress.last()) {
        LastOut.Kept -> {
            flight.facts.info { CloseDatagramSent(it, egress.lastSize().bytes, pathLabelOf(flight)) }
            val confirmation = handshake.confirmation()
            val address =
                when (confirmation) {
                    // Before confirmation the peer's address may not be validated (RFC 9000 §8.1): no unprompted sends.
                    Confirmation.Pending -> PeerAddress.Unvalidated
                    Confirmation.Confirmed -> slots.paths.address()
                }
            life.linger.closeOut(out, egress.closeDatagrams(out, confirmation), now, until, address)
        }
        LastOut.Dropped, LastOut.None -> {
            flight.facts.warning { CloseNotSent(it, notSentWhy()) }
            life.linger.silent(until)
        }
    }
    return CloseSent.Yes
}

/**
 * Serves a connection that has ended: sends the close it still owes, answers late datagrams with it, repeats it as its
 * linger says, and lets go once the linger is over. Once the close is out quiche is freed: the linger answers from its
 * own copy. Only its own deadline brings it back; quiche's timers no longer drive it.
 */
internal fun ConnParts.over(
    now: Nanos,
    out: SendBatch,
    paths: Paths,
    fire: Runnable,
): Collected {
    val linger = life.linger
    writeClose(now, out, paths)
    val before = out.pending
    linger.repeatDue(now)
    val room = linger.answer(out, now)
    for (n in before until out.pending) flight.datagramOut(now, out.storage, out.offsetOf(n), out.lengthOf(n))
    if (linger.due(now)) life.settle()
    when (linger.holds()) {
        Holding.Quiche -> rearmEnded(now, fire)
        Holding.Ids -> {
            linger.offerWake(timer.sink)
            timer.armOffered(fire)
            release.quicheDone()
        }
        Holding.Nothing -> {
            life.settle()
            timer.disarm()
            release.quicheDone()
        }
    }
    flight.toTrace()
    return if (room == Room.Full) Collected.MoreWaiting else Collected.Everything
}

/** Serving an ended connection threw: nothing more goes out, and quiche is freed. */
internal fun ConnParts.overFailed() {
    life.settle()
    timer.disarm()
    release.quicheDone()
}

/** The close quiche still holds: written into [out] now, or quiche closed without one; [CloseSent.No] when it holds none. */
internal fun ConnParts.writeClose(
    now: Nanos,
    out: SendBatch,
    paths: Paths,
): CloseSent {
    if (!life.linger.sending()) return CloseSent.No
    timer.expire()
    // Nothing more is served: a refused write leaves no close to keep, which is all a refusal changes here.
    egress.write(out, paths, flight, Datagrams.Off)
    return keepClose(now, out).also {
        if (it == CloseSent.No) {
            // The close quiche holds never left, and never will: told, with why, before the linger lets go of it.
            if (closeCannotLeave()) {
                flight.facts.warning { CloseNotSent(it, CloseNotSentWhy.AmplificationLimit) }
                life.linger.done()
            } else if (life.quicheClosed()) {
                flight.facts.warning { CloseNotSent(it, CloseNotSentWhy.AlreadyClosed) }
                life.linger.done()
            }
        }
    }
}

/**
 * Whether the close quiche holds can never leave: a server's handshake that is not confirmed may send only three times what
 * its peer's address sent it (RFC 9000 section 8.1), quiche wrote nothing, and a connection that has ended reads no more.
 */
private fun ConnParts.closeCannotLeave(): Boolean =
    when (role) {
        QuicRole.Server ->
            when (handshake.confirmation()) {
                Confirmation.Pending -> egress.last() == LastOut.None
                Confirmation.Confirmed -> false
            }
        QuicRole.Client -> false
    }

/**
 * Delivers the end of one connection once: [around] delivers what its read-out answered. A read-out that cannot allocate
 * and throws an Error does not leave the end undelivered: the end goes out typed to every waiter without the held bytes,
 * and the Error then goes on to the loop tier, which reports it.
 */
@Confined
internal class EndDelivery(
    private val parts: ConnParts,
    private val end: ConnEnd,
    private val outcome: CloseOutcome,
    private val now: Nanos,
) {
    private var read = ReadOut.Pending

    fun around(readOut: () -> HeldReads) {
        try {
            val held = readOut()
            read = ReadOut.Done
            parts.ended(end, held, outcome)
        } finally {
            if (read == ReadOut.Pending) parts.ended(end, parts.heldAtEnd(HoldAtEnd.LiveOnly, now), outcome)
        }
    }
}

private enum class ReadOut { Pending, Done }

/** How a close asked of the connection went, as its fact names it. */
private fun CloseOutcome.went(): CloseWent =
    when (this) {
        is CloseOutcome.Drained -> CloseWent.Drained
        is CloseOutcome.LimitReached -> CloseWent.LimitReached
        is CloseOutcome.Immediate -> CloseWent.Immediate
        is CloseOutcome.EndedFirst -> CloseWent.EndedFirst
        is CloseOutcome.NotAsked -> CloseWent.NotAsked
    }

/** How many streams still had a writer parked for room or an open send side with bytes owed, when the connection ended: told once. */
private fun ConnParts.unsentStreams(): Long {
    var count = 0L
    streams.forEachEntry { entry -> if (entry.sent is Side.Open && entry.writer !== Nobody) count++ }
    return count
}

/** Why the close quiche holds did not leave: where the write ended up decides it. */
private fun ConnParts.notSentWhy(): CloseNotSentWhy =
    when (egress.last()) {
        LastOut.Dropped -> CloseNotSentWhy.NoSocketForPath
        LastOut.Kept -> CloseNotSentWhy.AlreadyClosed
        LastOut.None ->
            if (role == QuicRole.Server && handshake.confirmation() == Confirmation.Pending) {
                CloseNotSentWhy.AmplificationLimit
            } else {
                CloseNotSentWhy.NothingWritten
            }
    }

private fun pathLabelOf(flight: ConnFlight): PathLabel = flight.peerLabel()

/** The close the peer sent, when the end is one: a clean code is Info, any other a Warning. */
private fun ConnParts.tellPeerClose(end: ConnEnd) {
    if (end is ConnEnd.ByPeerTransport) {
        flight.facts.leveled(
            levelOfCode(end.error.code),
        ) { CloseReceived(it, PeerCloseKind.Transport, end.error.code, Foreign(end.reason)) }
    } else if (end is ConnEnd.ByPeerApplication) {
        flight.facts.leveled(
            levelOfCode(end.code.value),
        ) { CloseReceived(it, PeerCloseKind.Application, end.code.value, Foreign(end.reason)) }
    }
}

private fun levelOfCode(code: Long): Level = if (code == 0L) Level.Info else Level.Warning
