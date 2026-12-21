package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.OpenWaitEnd
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamDirection
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.observe.openSettled
import com.ditchoom.quic.quiche.core.observe.openWaits
import com.ditchoom.quic.quiche.core.stream.Opened
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.SendRefusal
import com.ditchoom.quic.quiche.core.stream.Sender
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.core.stream.sender
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/** What an open came to, for a caller that reports a refused open as a value. */
internal sealed interface OpenSettled {
    class Stream(
        val id: QuicStreamId,
    ) : OpenSettled

    class NotOpened(
        val answer: OpenAnswer.Failed,
    ) : OpenSettled
}

/**
 * Opens the next stream of [kind]. At the peer's stream limit of that kind it waits, behind any open of the kind already
 * waiting, until the peer grants another stream, the connection ends, or [bound] passes; a bound that passes fails it
 * as a write's passed deadline fails, and no id is spent.
 *
 * The connection lands the answer in the open's [Hand], so answering allocates nothing; the caller wraps the stream on
 * its own thread. A cancellation that comes first resumes the caller at once and hands the open back to the connection.
 *
 * Inside the connection only, except [answer] (the caller) and the job watch.
 */
@Confined
internal class OpenOp(
    private val kind: StreamKind,
    private val bound: Duration,
    private val deadlines: OpDeadlines,
    private val conn: Conn,
) : ConnWork(),
    Waiter,
    Bounded {
    internal val hand = Hand<OpenAnswer>()
    private val id = conn.ops.id()

    /** This operation's mark in its connection's trail. */
    internal val mark: OpMark get() = id.of(OpKind.Open)

    private var lease: Lease = Lease.None

    private val direction =
        when (kind) {
            StreamKind.Bidirectional -> QuicStreamDirection.Bidirectional
            StreamKind.Unidirectional -> QuicStreamDirection.Unidirectional
        }

    /** Whether the open waited for the peer's limit: told once, when the wait ends. */
    private var wait: OpenWait = OpenWait.Never

    /** The id of the stream opened, written before [OpenAnswer.Opened] lands and read by the caller after. */
    private var opened = 0L

    // ---- the caller's side ----

    /** The id of the opened stream once the connection answered; an open answered while it ran in place does not suspend. */
    suspend fun answer(): Long {
        val context = currentCoroutineContext()
        return when (val answer = noted(hand.await(context) { cancelled() })) {
            is OpenAnswer.Opened -> if (context.isActive) opened else unclaimed(context)
            is OpenAnswer.Failed -> raiseFailure(answer.failure, answer.during)
            is OpenAnswer.Cancelled -> raiseCancelled(context)
        }
    }

    /** [answer] with a refused open as a value; a cancelled caller raises as [answer] does. */
    suspend fun settled(): OpenSettled = settled({ OpenSettled.Stream(it) }, { OpenSettled.NotOpened(it) })

    /**
     * [settled] as [opened] of the stream's id or [notOpened] of the refusal, with no answer object between. Inline, so
     * it runs in its caller's suspend frame and makes none of its own.
     */
    suspend inline fun <T> settled(
        opened: (QuicStreamId) -> T,
        notOpened: (OpenAnswer.Failed) -> T,
    ): T {
        val context = currentCoroutineContext()
        return when (val answer = noted(hand.await(context) { cancelled() })) {
            is OpenAnswer.Opened -> opened(openedFor(context))
            is OpenAnswer.Failed -> notOpened(answer)
            is OpenAnswer.Cancelled -> raiseCancelled(context)
        }
    }

    /** The caller, resumed with [answer]: the open's trail records it. */
    internal fun noted(answer: OpenAnswer): OpenAnswer = answer.also { conn.ops.took(mark, it, opened) }

    /** The id opened, for a caller still active in [context]; a caller cancelled meanwhile gives the stream back and raises. */
    internal fun openedFor(context: CoroutineContext): QuicStreamId = if (context.isActive) QuicStreamId(opened) else unclaimed(context)

    /** A stream was opened for a caller cancelled meanwhile: the connection gives it back, and the caller is cancelled. */
    private fun unclaimed(context: CoroutineContext): Nothing {
        conn.submit(ResetWork(QuicStreamId(opened), UNCLAIMED), CallerPlace.HandToLoop)
        raiseCancelled(context)
    }

    /**
     * The cancelling thread: an open not answered yet is answered Cancelled and handed back to the connection,
     * ahead of anything its caller does once it resumes.
     */
    internal fun cancelled() {
        hand.answer(OpenAnswer.Cancelled, conn.ops, mark, 0L) { conn.submit(Withdraw(), CallerPlace.HandToLoop) }
    }

    // ---- the connection's side, inside ----

    override fun run(inside: Inside): Unit =
        guarded(::failed) {
            when (val sender = inside.streams.sender()) {
                is Sender.Refused -> return refused(sender.why)
                is Streams.Open -> Unit
            }
            val lane = inside.streams.opens.lane(kind)
            if (lane.waits() > 0 || retry(inside.streams) == Retry.Again) {
                wait = OpenWait.Waiting
                conn.counts.facts.openWaits(direction)
                lane.wait(this)
                lease = deadlines.arm(this, bound, inside)
                conn.ops.parked(mark, 0L, bound)
            }
        }

    override fun retry(table: StreamTable): Retry {
        if (hand.landed(OpenAnswer.Cancelled)) return Retry.Settled
        val send =
            when (val sender = table.sender()) {
                is Streams.Open -> sender.send
                is Sender.Refused -> {
                    refused(sender.why)
                    return Retry.Settled
                }
            }
        return when (table.tryOpen(kind, send)) {
            Opened.AtLimit -> Retry.Again
            Opened.Opened -> {
                opened = table.lastOpened().id
                lease = deadlines.disarm(lease)
                if (wait == OpenWait.Waiting) conn.counts.facts.openSettled(direction, OpenWaitEnd.Granted)
                when (hand.answer(OpenAnswer.Opened, conn.ops, mark, opened)) {
                    Landed.First -> Unit
                    // Cancelled first: nobody will take the stream, so it goes back now.
                    Landed.Late -> table.resetBothWays(QuicStreamId(opened), UNCLAIMED)
                }
                Retry.Settled
            }
        }
    }

    override fun connectionEnded(end: ConnEnd) {
        lease = deadlines.abandon(lease)
        settle(OpenAnswer.Failed(Raised.ConnEnded(end), QuicCloseCircumstance.Ended))
    }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    /** Inside: the bound passed while the open still waited for the peer's credit. */
    fun expired(inside: Inside) {
        if (!hand.isOpen()) return
        inside.streams.opens
            .lane(kind)
            .withdraw(this)
        settle(OpenAnswer.Failed(OpFailure.DeadlinePassed(bound), QuicCloseCircumstance.Ended))
    }

    /** The open came after the close point, or after the end: [why]. */
    private fun refused(why: SendRefusal) = settle(OpenAnswer.Failed(why.raised(), QuicCloseCircumstance.Ended))

    private fun failed(failure: Exception) = settle(OpenAnswer.Failed(Raised.Thrown(failure), QuicCloseCircumstance.Ended))

    /** Lands [answer], first one only, with the deadline given back. */
    private fun settle(answer: OpenAnswer) {
        lease = deadlines.disarm(lease)
        if (wait == OpenWait.Waiting && answer is OpenAnswer.Failed && hand.isOpen()) {
            val failure = answer.failure
            val how =
                if (failure is OpFailure.DeadlinePassed) {
                    OpenWaitEnd.Withdrawn
                } else if (failure is Raised.ConnEnded) {
                    OpenWaitEnd.ConnectionEnded
                } else {
                    OpenWaitEnd.RefusedAtClose
                }
            conn.counts.facts.openSettled(direction, how)
        }
        hand.answer(answer, conn.ops, mark, 0L)
    }

    private companion object {
        /** The code a stream opened for nobody is given back with: it carries no application meaning. */
        val UNCLAIMED = QuicAppErrorCode(0L)
    }

    private inner class Withdraw : ConnWork() {
        override fun run(inside: Inside) {
            inside.streams.opens
                .lane(kind)
                .withdraw(this@OpenOp)
            lease = deadlines.disarm(lease)
            if (wait == OpenWait.Waiting) conn.counts.facts.openSettled(direction, OpenWaitEnd.Withdrawn)
        }

        override fun gone(end: ConnEnd) = Unit
    }
}

/** Whether an open waited for the peer's stream limit. */
private enum class OpenWait { Never, Waiting }
