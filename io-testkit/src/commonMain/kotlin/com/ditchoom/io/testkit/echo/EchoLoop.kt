package com.ditchoom.io.testkit.echo

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What one bounded write did. */
public sealed interface EchoWrite {
    public data object Written : EchoWrite

    /** The deadline passed before the stream took any of the bytes: none of this echo is on the stream. */
    public data object TimedOut : EchoWrite

    /**
     * The deadline passed after the stream took [accepted] of the echo's bytes and before it took the
     * other [pending]: the stream now carries a partial record it can never realign past.
     */
    @Value
    public class Torn(
        val accepted: Int,
        val pending: Int,
    ) : EchoWrite
}

/** The stream an [EchoLoop] exchanges over: a bounded write and a bounded read, nothing else. */
public interface EchoStream {
    public suspend fun write(
        payload: String,
        deadline: Duration,
    ): EchoWrite

    /** The next chunk the stream delivers, or [StreamReply.StillOwed] once [deadline] passes without one. */
    public suspend fun read(deadline: Duration): StreamReply
}

/** What a failed exchange means for the connection under it. */
public sealed interface EchoFailure {
    /** The exchange failed; the connection may still carry the next one. */
    public data object Exchange : EchoFailure

    /** The connection closed under the stream; [reason] is the transport's own account of the close. */
    @Value
    public class ConnectionClosed(
        val reason: String,
    ) : EchoFailure
}

/** What the loop observed, for a probe's status display and silence watchdog. The log lines are the loop's own. */
public sealed interface EchoLoopEvent {
    /** Exchange [seq] is about to be written. */
    @Value
    public class Round(
        val seq: Int,
    ) : EchoLoopEvent

    @Value
    public class Read(
        val read: EchoRead.Consumed,
    ) : EchoLoopEvent

    /** The first divergence on this stream; later ones are logged only. */
    @Value
    public class IntegrityBroken(
        val atByte: Int,
    ) : EchoLoopEvent

    /** The session's [EchoSession.exchanges] after a read completed. */
    @Value
    public class Progress(
        val exchanges: Int,
    ) : EchoLoopEvent

    @Value
    public class WriteTimedOut(
        val owedBytes: ByteCount,
    ) : EchoLoopEvent

    @Value
    public class Overdue(
        val overdue: EchoOverdue,
    ) : EchoLoopEvent

    /** An exchange threw; [owedBytes] is what the stream still owes. */
    @Value
    public class Failed(
        val owedBytes: ByteCount,
    ) : EchoLoopEvent
}

/** Why [EchoLoop.run] returned. */
public sealed interface EchoLoopEnd {
    /** The walk's deadline passed with the stream still open. */
    public data object WalkOver : EchoLoopEnd

    /** The session ended the stream: [step] says how. */
    @Value
    public class Left(
        val step: EchoStep.Reconnect,
    ) : EchoLoopEnd

    /** The connection closed under the stream. */
    @Value
    public class ConnectionClosed(
        val reason: String,
    ) : EchoLoopEnd
}

/**
 * The walk probes' echo loop over one connection's stream: write `probe-N;` at the rate [pace] sets
 * round by round, judge each echo with [session], until the walk's deadline or the stream ends. Every
 * late, unanswered or failed exchange is reported to [pace], and a change of rate is logged as `PACE`.
 *
 * A read stays outstanding from each send until nothing is owed or the next send is due, so an echo
 * is judged the instant it becomes readable and its round trip is the path's, not the loop's. The
 * read wakes at each exchange's overdue crossing on the way, so `ECHO-OVERDUE` is reported when the
 * deadline passes and every `ECHO-LATE` follows its own `ECHO-OVERDUE`. The loop sleeps only while
 * nothing is owed. One coroutine owns the loop and [session], so neither needs a lock; the one
 * stretch with no read outstanding is the write itself, bounded by [writeDeadline].
 *
 * Every exchange is judged by [session] when its reply arrives: everything received must be an
 * in-order prefix of everything sent, and a missed deadline is where "late" begins, not where an
 * exchange fails. A FIN or RESET from the peer, or a run of writes it will not drain, ends the
 * session instead: the stream is no longer being echoed.
 *
 * [clock] is the time every exchange is stamped with, and [closedBy] decides whether a throw from
 * the stream means the connection is gone.
 */
public class EchoLoop(
    private val stream: EchoStream,
    private val session: EchoSession,
    private val pace: EchoPace,
    private val clock: () -> Duration,
    private val emit: (String) -> Unit,
    private val closedBy: (Throwable) -> EchoFailure,
    private val writeDeadline: Duration = WRITE_DEADLINE,
    private val observe: (EchoLoopEvent) -> Unit,
) {
    private sealed interface Integrity {
        data object Intact : Integrity

        data object Broken : Integrity
    }

    /** What the round does after one step. */
    private sealed interface Next {
        data object KeepGoing : Next

        data class Leave(
            val end: EchoLoopEnd,
        ) : Next
    }

    private var integrity: Integrity = Integrity.Intact

    /** Exchanges that crossed their deadline since the last answer; a run of them is trouble, one is jitter. */
    private var overdueRun = 0

    /** Exchange until [until] on [clock], or until the stream or the connection ends. */
    public suspend fun run(until: Duration): EchoLoopEnd {
        emit("LOOP-SCHEDULE read=held-until-answered ${pace.schedule}")
        pace.connected(clock())
        var seq = 0
        while (clock() < until) {
            seq++
            observe(EchoLoopEvent.Round(seq))
            val sentAt = clock()
            val step = pace.next(sentAt)
            if (step is PaceStep.Changed) emit(step.line)
            val nextSendAt = sentAt + step.interval
            // Delimited so payload boundaries stay visible in a coalesced read.
            val payload = "probe-$seq;"
            try {
                when (val next = exchange(seq, payload, sentAt, nextSendAt)) {
                    Next.KeepGoing -> Unit
                    is Next.Leave -> return next.end
                }
            } catch (e: CancellationException) {
                // The loop's scope ending — a connection's close cancelling its block included — is not
                // a failed exchange; the caller reads why from what the scope throws.
                throw e
            } catch (e: Throwable) {
                emit("ECHO-FAIL seq=$seq after=${(clock() - sentAt).inWholeMilliseconds}ms err=${e::class.simpleName} msg=${e.message}")
                pace.troubled(clock())
                observe(EchoLoopEvent.Failed(session.owedBytes))
                // A dead connection makes "keep going" a loop spinning against a closed connection for
                // the rest of the walk. Leave, and let the caller reconnect: a reconnect is itself
                // data, being precisely what distinguishes "migrated" from "had to start over".
                when (val failure = closedBy(e)) {
                    EchoFailure.Exchange -> Unit
                    is EchoFailure.ConnectionClosed -> {
                        session.ended(SessionEnd.ConnectionDead, clock())
                        emit("CONNECTION-DEAD seq=$seq reason=${failure.reason} — leaving scope to reconnect")
                        return EchoLoopEnd.ConnectionClosed(failure.reason)
                    }
                }
            }
            reportOverdue()
            val rest = nextSendAt - clock()
            if (rest.isPositive()) delay(rest)
        }
        return EchoLoopEnd.WalkOver
    }

    /** One exchange: the write, then reads until nothing is owed or [nextSendAt] comes. */
    private suspend fun exchange(
        seq: Int,
        payload: String,
        sentAt: Duration,
        nextSendAt: Duration,
    ): Next {
        when (val write = stream.write(payload, writeDeadline)) {
            EchoWrite.TimedOut -> return handle(seq, session.writeTimedOut(seq, waited = clock() - sentAt, at = clock()))
            is EchoWrite.Torn -> return handle(seq, session.writeTorn(seq, write, clock()))
            EchoWrite.Written -> session.sent(seq, payload, clock())
        }
        while (session.owedBytes > ByteCount.ZERO) {
            reportOverdue()
            val wakeAt =
                when (val crossing = session.nextOverdue()) {
                    NextOverdue.None -> nextSendAt
                    is NextOverdue.At -> minOf(crossing.at, nextSendAt)
                }
            val wait = wakeAt - clock()
            if (!wait.isPositive()) return Next.KeepGoing
            when (val next = handle(seq, session.reply(seq, stream.read(wait), clock()))) {
                Next.KeepGoing -> Unit
                is Next.Leave -> return next
            }
        }
        return Next.KeepGoing
    }

    private fun handle(
        seq: Int,
        step: EchoStep,
    ): Next =
        when (step) {
            is EchoStep.Exchanged -> {
                when (step) {
                    is EchoStep.Exchanged.Judged ->
                        when (val read = step.read) {
                            is EchoRead.Consumed -> {
                                read.outcomes.forEach { emit(it.line(read.owedBytes)) }
                                if (read.outcomes.isNotEmpty()) overdueRun = 0
                                if (read.outcomes.any { it is EchoOutcome.Late && it.roundTrip - it.deadline >= TROUBLE_LATENESS }) {
                                    pace.troubled(clock())
                                }
                                observe(EchoLoopEvent.Read(read))
                            }
                            is EchoRead.Diverged ->
                                when (integrity) {
                                    Integrity.Broken -> emit("ECHO-DIVERGED seq=$seq atByte=${read.atByte}")
                                    Integrity.Intact -> {
                                        integrity = Integrity.Broken
                                        observe(EchoLoopEvent.IntegrityBroken(read.atByte))
                                        emit("STREAM-INTEGRITY-BROKEN seq=$seq ${read.detail}")
                                    }
                                }
                        }
                    EchoStep.Exchanged.StillOwed -> Unit
                }
                // Progress is a completed read: a write the peer never drained is not one, so the
                // silence watchdog sees it.
                observe(EchoLoopEvent.Progress(session.exchanges))
                Next.KeepGoing
            }
            is EchoStep.WriteTimedOut -> {
                emit(step.line)
                pace.troubled(clock())
                observe(EchoLoopEvent.WriteTimedOut(session.owedBytes))
                Next.KeepGoing
            }
            // The peer stopped echoing this stream: leave, exactly as a dead connection does, and say
            // which of the two it was, because they are different events.
            is EchoStep.Reconnect -> {
                emit(step.line)
                Next.Leave(EchoLoopEnd.Left(step))
            }
        }

    private fun reportOverdue() {
        session.overdue(clock()).forEach {
            emit(it.line)
            if (++overdueRun >= TROUBLE_OVERDUE_RUN) pace.troubled(clock())
            observe(EchoLoopEvent.Overdue(it))
        }
    }

    public companion object {
        /** Bounds one write; [EchoSession.WRITE_TIMEOUT_STREAK_LIMIT] of these in a row ends the session. */
        public val WRITE_DEADLINE: Duration = 5.seconds

        /**
         * What [pace] counts as trouble among echoes that missed their deadline. That deadline tracks
         * the round trip closely, so ordinary Wi-Fi jitter crosses it by a few milliseconds about once a
         * minute — counting that held a still phone at the fast rate for good. An echo this late is
         * trouble, and so is this long a run of misses with no answer between them.
         */
        public val TROUBLE_LATENESS: Duration = 500.milliseconds
        public const val TROUBLE_OVERDUE_RUN: Int = 3
    }
}
