package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicAccessDenial
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.Refusal
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.sched.SendRecord
import kotlinx.coroutines.Runnable

/** Whether a serve's handshake leaves the connection open, and why it ends it if not: the end uses this verdict alone. */
internal sealed interface HandshakeServe {
    data object Open : HandshakeServe

    /** The handshake is over; [handshakeEnd] makes its end from this alone. */
    sealed interface Over : HandshakeServe

    /** The system refused every send of it as it refuses an app the access it lacks. */
    class Denied(
        val denial: QuicAccessDenial,
    ) : Over

    /** Its deadline passed. */
    data object DeadlinePassed : Over
}

/**
 * Serves the handshake. Before it completes, a server that accepted 0-RTT announces it once and hands up the streams
 * that arrived in it as [Arrival.Early]; once complete, streams are woken and a client's first session ticket goes up.
 * The report of its completion goes up in [served], after the serve's output.
 */
internal fun ConnParts.handshakeStep(
    now: Nanos,
    paths: Paths,
): HandshakeServe =
    when (handshake.step(now)) {
        HandshakeStep.Handshaking -> {
            early()
            when (val verdict = accessStep()) {
                is AccessVerdict.NotDenied -> HandshakeServe.Open
                is AccessVerdict.Denied -> HandshakeServe.Denied(verdict.denial)
            }
        }
        HandshakeStep.JustEstablished -> {
            on(now, PathEvent.Established)
            checkOnCompletion()
            established(now, TicketTaken.AtReport)
            HandshakeServe.Open
        }
        HandshakeStep.Established -> {
            established(now, TicketTaken.Now)
            HandshakeServe.Open
        }
        HandshakeStep.DeadlinePassed -> HandshakeServe.DeadlinePassed
    }

/**
 * What a handshake still under way whose every datagram the network refused says about the app's access to its peer,
 * from what the setup lane settled: nothing is read here. A handshake that completed was sent to, so a refusal after it
 * never denies the connect.
 */
internal fun ConnParts.accessStep(): AccessVerdict =
    when (handshake.reached()) {
        Progress.Handshaking -> access.judge(sends.view())
        Progress.Established -> AccessVerdict.NotDenied
    }

/**
 * The end of a serve after which the connection is open. A handshake that completed in it is reported now, after its
 * output: quiche sizes the first packets it sends after the handshake to its path MTU probe and those during it to the
 * current MTU, and the datagram room is read first, because a caller may read it the moment it resumes. The timer is
 * armed when the serve collected everything there is room for.
 */
internal fun ConnParts.served(
    now: Nanos,
    paths: Paths,
    collected: Collected,
    fire: Runnable,
) {
    announce(now, paths)
    slots.qlog.served()
    timer.served()
    when (collected) {
        Collected.Everything -> rearm(now, fire)
        Collected.HeldBack ->
            when (handshake.confirmation()) {
                Confirmation.Confirmed -> rearm(now, fire)
                // quiche bounds a handshake's probe timeouts: one it cannot write would be due again at once.
                Confirmation.Pending -> Unit
            }
        Collected.MoreWaiting, Collected.Abandoned, Collected.CloseOut, Collected.Overtaken -> Unit
    }
}

/** A handshake that completed in this serve, and was not reported yet, is reported now, unless quiche refused it ([announceAtEnd]). */
private fun ConnParts.announce(
    now: Nanos,
    paths: Paths,
) {
    when (handshake.announcement()) {
        Announcement.Due -> if (refusal() == Refusal.None) report(now, paths)
        Announcement.None -> Unit
    }
}

/**
 * Before [end] is recorded: a handshake that completed, in this serve or in a pass whose serve never reached its step, is
 * always reported on a server, which then offers the connection ended. On a client it is reported only when its server
 * closed it, so the connect hands over a connection already ended; a client whose own quiche closed it as it completed
 * (a peer transport parameter it refused, say) failed its handshake.
 */
internal fun ConnParts.announceAtEnd(
    now: Nanos,
    paths: Paths,
    end: ConnEnd,
) {
    handshake.noticeCompletion()
    when (handshake.announcement()) {
        Announcement.Due ->
            when (completionAtEnd(end)) {
                CompletionAtEnd.Reported -> report(now, paths)
                CompletionAtEnd.Dropped -> Unit
            }
        Announcement.None -> Unit
    }
}

private fun ConnParts.report(
    now: Nanos,
    paths: Paths,
) {
    life.proof.handshakeCompleted()
    slots.datagrams.wake(now)
    slots.qlog.established()
    val report = handshake.report(now, paths.read(), outcome(), slots.datagrams)
    sink.established(report)
    handshake.reported(report.facts)
    slots.datagrams.opened(now)
    takeTicket()
}

/** Whether a handshake that completed in the serve that ends its connection is reported before the end. */
private enum class CompletionAtEnd { Reported, Dropped }

private fun ConnParts.completionAtEnd(end: ConnEnd): CompletionAtEnd =
    when (slots.resumption) {
        // A server's handshake completed when its client's Finished was read: whatever ended the connection in that serve,
        // the application is offered it, and reads what arrived before the end.
        is Resumption.Server -> CompletionAtEnd.Reported
        is Resumption.Client -> if (end is ConnEnd.ByPeer) CompletionAtEnd.Reported else CompletionAtEnd.Dropped
    }

/**
 * The end of a handshake that is [over]: denied the access it needs, as its serve found; else past its deadline, sent
 * to and never answered, or never sent for the network refused each datagram.
 */
internal fun ConnParts.handshakeEnd(
    over: HandshakeServe.Over,
    now: Nanos,
    paths: Paths,
): ConnEnd =
    when (over) {
        is HandshakeServe.Denied -> ConnEnd.AccessDenied(over.denial)
        is HandshakeServe.DeadlinePassed -> {
            val progress = handshake.progress(now, paths.read())
            when (val record = sends.view()) {
                is SendRecord.Refused -> ConnEnd.HandshakeSendRefused(progress, record.last)
                is SendRecord.Quiet, is SendRecord.Taking -> ConnEnd.HandshakeTimedOut(progress)
            }
        }
    }

/** The close point of a handshake that ended with [end]: immediate, with no error. The one place a handshake's end closes. */
internal fun ConnParts.closeHandshake(
    end: ConnEnd,
    now: Nanos,
) = close(CloseChoice.Immediate(QuicError.NoError), end, now)

/**
 * Whether a client's output may leave. A flight held for 0-RTT is released once an operation inside waits on the peer,
 * or the connection is closing: neither can go on without the network. Output held for the server's check
 * ([ClientSession.checkGate]) leaves once the check passed, or with the close.
 */
internal fun ConnParts.firstFlight(): FlightGate =
    when (val r = slots.resumption) {
        is Resumption.Server -> FlightGate.Open
        is Resumption.Client ->
            when (r.session.gate()) {
                FlightGate.Open -> r.session.checkGate(life.view())
                FlightGate.Held -> {
                    if (streams.waitsOnPeer() || life.view() !is Life.Running) r.session.release()
                    r.session.gate()
                }
            }
    }

/** A client is done with its check of the server: output held for it leaves. */
internal fun ConnParts.serverPassed() =
    when (val r = slots.resumption) {
        is Resumption.Server -> Unit
        is Resumption.Client -> {
            r.session.checked()
            when (val early = r.early) {
                is EarlyPlan.None -> Unit
                is EarlyPlan.Keeping -> early.record.checked(streams)
            }
        }
    }

private fun ConnParts.checkOnCompletion() =
    when (val r = slots.resumption) {
        is Resumption.Server -> Unit
        is Resumption.Client -> r.session.completed()
    }

internal fun ConnParts.releaseFirstFlight() =
    when (val r = slots.resumption) {
        is Resumption.Server -> Unit
        is Resumption.Client -> r.session.release()
    }

/**
 * At the end: a client's kept ticket goes back to its store if no datagram of the connection was ever written, and the
 * bytes it kept of its 0-RTT are freed.
 */
internal fun ConnParts.ticketAtEnd() =
    when (val r = slots.resumption) {
        is Resumption.Server -> Unit
        is Resumption.Client -> {
            r.session.ended(egress.firstOut())
            when (val early = r.early) {
                is EarlyPlan.None -> Unit
                is EarlyPlan.Keeping -> early.record.ended(streams)
            }
        }
    }

/**
 * After each datagram quiche read, before any work runs: a client whose server just settled its 0-RTT frees the bytes
 * it kept, replays them, or ends because the server changed what they relied on.
 */
internal fun ConnParts.settleEarly(now: Nanos): EarlySettle {
    val settled =
        when (val r = slots.resumption) {
            is Resumption.Server -> EarlySettle.Open
            is Resumption.Client ->
                when (val early = r.early) {
                    is EarlyPlan.None -> EarlySettle.Open
                    is EarlyPlan.Keeping -> early.record.settle(r.session, streams, handshake)
                }
        }
    when (settled) {
        is EarlySettle.Open -> Unit
        is EarlySettle.Refused -> close(CloseChoice.Immediate(QuicError.NoError), settled.end, now)
    }
    return settled
}

/** Runs [then] with the end of a refused 0-RTT; the connection is past its close point already. */
internal inline fun EarlySettle.ifRefused(then: (ConnEnd) -> Unit) =
    when (this) {
        is EarlySettle.Open -> Unit
        is EarlySettle.Refused -> then(end)
    }

private fun ConnParts.early() =
    when (val r = slots.resumption) {
        is Resumption.Client -> Unit
        is Resumption.Server ->
            when (r.session.step()) {
                EarlyStep.None -> Unit
                EarlyStep.JustAccepted -> {
                    slots.datagrams.readRoom()
                    sink.earlyData(
                        EarlyReport(
                            handshake.alpn(),
                            r.session.outcome(),
                            handshake.earlyLeaf(),
                            handshake.peerDatagrams(slots.datagrams),
                            handshake.peerMoves(),
                        ),
                    )
                    wakeStreams(Arrival.Early)
                }
                EarlyStep.Accepted -> wakeStreams(Arrival.Early)
            }
    }

/** When a client takes its server's ticket: in the serve that completed the handshake, once its completion is reported. */
private enum class TicketTaken { Now, AtReport }

private fun ConnParts.established(
    now: Nanos,
    ticket: TicketTaken,
) {
    wakeStreams(Arrival.Confirmed)
    slots.datagrams.wake(now)
    slots.keepAlive.step(now)
    when (ticket) {
        TicketTaken.Now -> takeTicket()
        TicketTaken.AtReport -> Unit
    }
}

/** A client's first session ticket, and its server's first NEW_TOKEN token, go up once quiche holds them. */
private fun ConnParts.takeTicket() =
    when (val r = slots.resumption) {
        is Resumption.Server -> Unit
        is Resumption.Client -> {
            r.session.takeTicket(sink)
            r.session.takeToken()
        }
    }

private fun ConnParts.outcome(): QuicResumptionOutcome =
    when (val r = slots.resumption) {
        is Resumption.Client -> r.session.outcome()
        is Resumption.Server -> r.session.outcome()
    }.also { flight.resumption(it) }
