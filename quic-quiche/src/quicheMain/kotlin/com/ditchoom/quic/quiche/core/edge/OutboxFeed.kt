package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_DONE
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.Sender
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.stream.code
import com.ditchoom.quic.quiche.core.stream.peer
import com.ditchoom.quic.quiche.core.stream.senderOfWritten
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Inside: hands quiche what waits in [outbox], in order, then our FIN when it was asked for; parks as the stream's
 * writer when quiche can take nothing.
 */
@Confined
internal class OutboxFeed(
    private val outbox: SendOutbox,
    private val host: OutboxHost,
) : ConnWork(),
    Waiter,
    Bounded {
    private val stream: QuicStreamId get() = outbox.stream

    /** Inside only: the deadline of the sender's wait [leaseFor], while one is armed. */
    private var lease: Lease = Lease.None
    private var leaseFor: OutboxSender = OutboxSender.Free

    /**
     * Inside only: when quiche last took bytes of this queue while a bounded wait was parked, in [OutboxHost.nowRaw] units, and
     * what is left to arm when that wait's bound passes after bytes moved. One field written per drain; no timer is touched.
     */
    private var tookAt = 0L
    private var progress = Progress.None
    private var leftToArm = 0L
    private var leftFor: OutboxSender = OutboxSender.Free

    override fun run(inside: Inside) {
        outbox.fed()
        drainAndPark(inside.streams)
        reconcile { bound -> host.armWait(this, bound, inside) }
    }

    /**
     * Inside: drains, then leaves this feed parked as the stream's writer only while it still waits for quiche. A run that
     * settles clears a park an earlier run left (the FIN taken after a blocked write), as nothing wakes it after that: quiche
     * reports no writable event for a stream whose send side is over, and the entry would stay for good.
     */
    internal fun drainAndPark(table: StreamTable) {
        when (drain(table)) {
            Retry.Again, Retry.Held -> table.parkWriter(stream, this) { streamGone() }
            Retry.Settled -> {
                table.writerSettled(stream, this)
                settled(table)
            }
        }
    }

    /**
     * Inside: the stream was writable again for the feed parked on it. A drain that settles here leaves the queue exactly as
     * one that settled in [run] does ([settled]): a feed parked on the window, woken and finished with no sender left to run
     * it again, would otherwise leave its open chunk to nobody when the connection ends.
     */
    override fun retry(table: StreamTable): Retry =
        drain(table).also {
            if (it == Retry.Settled) settled(table)
            leaseSettled()
        }

    /**
     * Inside, after a drain that settled: while the queue is still open its last chunk stays out of the pool until the queue
     * closes, and a connection that ends first is the only thing left to close it, so the stream's entry is told to hold it.
     */
    private fun settled(table: StreamTable) {
        when (outbox.stateNow()) {
            is OutboxState.Going, is OutboxState.Closing -> table.holdQueue(stream, this) { streamGone() }
            is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> table.releaseQueue(stream, this)
        }
    }

    /**
     * The stream is spent with the queue still open, as only a peer that stopped it leaves one: its memory goes back, and who waits is told.
     * No order known today comes here, as quiche refuses a spent stream's bytes first: it is here so that one that does loses nobody.
     */
    private fun streamGone() = outbox.over(Gone.PeerStopped(QuicAppErrorCode(0L)))

    /** Inside, after a step that may have answered the sender's wait: the deadline of a wait that left is let go. */
    internal fun leaseSettled() {
        if (outbox.gate.now() !== leaseFor) letLeaseGo()
    }

    /**
     * Inside: holds a deadline for the wait the sender has now when it has a finite bound, and let go of the deadline of
     * any other. [arm] lends the deadline; a feed run from [retry] has no way to, and only lets go. A wait that parked
     * after the last run, or was answered off the loop, hands this to the loop ([SendOutbox.waitMoved]).
     */
    internal inline fun reconcile(arm: (Duration) -> Lease) {
        val now = outbox.gate.now()
        if (now === leaseFor) return
        letLeaseGo()
        if (now is OutboxSender.Waiting && now.bound.isFinite()) {
            lease = arm(if (leftFor === now && leftToArm > 0) leftToArm.nanoseconds else now.bound)
            leftToArm = 0
            leftFor = OutboxSender.Free
            leaseFor = now
        }
    }

    private fun letLeaseGo() {
        if (leaseFor === OutboxSender.Free) return
        lease = host.letWaitGo(lease)
        leaseFor = OutboxSender.Free
    }

    /** Inside: the bound of the wait that parked passed while it still waited. */
    fun expired() {
        val armedFor = leaseFor
        val now = outbox.gate.now()
        letLeaseGo()
        if (now !== armedFor || now !is OutboxSender.Waiting) return
        // The peer let bytes through since this wait parked: it has what is left of its bound from the last of them, once a part of its message is queued, which the next run arms.
        val left = if (progress === Progress.Made) now.afresh.inWholeNanoseconds - (host.nowRaw() - tookAt) else 0L
        progress = Progress.None
        if (left > 0) {
            leftToArm = left
            leftFor = now
            outbox.waitMoved()
        } else {
            outbox.gate.expired(now)
        }
    }

    override fun accepted(): Long =
        when (outbox.stateNow()) {
            is OutboxState.Going, is OutboxState.Closing -> outbox.queuedEver() - outbox.headAt()
            is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> 0L
        }

    override fun connectionEnded(end: ConnEnd) {
        if (leaseFor !== OutboxSender.Free) {
            lease = host.letWaitAbandon(lease)
            leaseFor = OutboxSender.Free
        }
        outbox.over(Gone.ConnectionEnded(publicEndOf(end)))
    }

    override fun stoppedByPeer(code: QuicAppErrorCode) = outbox.over(Gone.PeerStopped(code))

    override fun resetByUs() = outbox.resetHere()

    override fun gone(end: ConnEnd) = connectionEnded(end)

    private fun drain(table: StreamTable): Retry {
        when (outbox.loopEnters()) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return Retry.Settled
        }
        try {
            return drainInside(table)
        } finally {
            outbox.loopLeaves()
        }
    }

    private fun drainInside(table: StreamTable): Retry {
        when (outbox.stateNow()) {
            is OutboxState.ResetHere, is OutboxState.Over, is OutboxState.FinTaken -> return letGo()
            is OutboxState.Going, is OutboxState.Closing -> Unit
        }
        val send =
            when (val sender = table.senderOfWritten()) {
                is Streams.Open -> sender.send
                is Sender.Refused -> {
                    outbox.over(Gone.ConnectionEnded(publicEndOf(sender.why.end())))
                    return Retry.Settled
                }
            }
        when (val now = table.state) {
            is Streams.Closing -> outbox.closing(Gone.ConnectionEnded(publicEndOf(now.end)))
            is Streams.Open, is Streams.Ended -> Unit
        }
        if (outbox.headAt() > 0L) table.mayGo(stream)
        while (true) {
            val waiting = outbox.headPiece()
            val sent = outbox.headAt()
            val now = outbox.stateNow()
            if (waiting == 0) {
                if (stepEnd(now, sent, 0) == WriteEnd.More) return Retry.Settled
                val step = send.send(stream, 0L, 0, WriteEnd.Finish)
                val code = step.code()
                return when {
                    code >= 0 -> finTaken(table)
                    code == QUICHE_ERR_DONE -> blocked(table)
                    else -> refused(table, code, step.peer())
                }
            }
            val last = stepEnd(now, sent, waiting)
            val step = send.send(stream, outbox.headAddress(), waiting, last)
            val code = step.code()
            when {
                code > 0 -> {
                    outbox.handed(code)
                    if (outbox.gate.now().let { it is OutboxSender.Waiting && it.bound.isFinite() }) {
                        tookAt = host.nowRaw()
                        progress = Progress.Made
                    }
                    if (last == WriteEnd.Finish && code == waiting) return finTaken(table)
                    if (code < waiting) return blocked(table)
                }
                code == 0 || code == QUICHE_ERR_DONE -> return blocked(table)
                else -> return refused(table, code, step.peer())
            }
        }
    }

    private fun blocked(table: StreamTable): Retry {
        table.wantWritable(stream)
        return Retry.Again
    }

    /** The sender waiting for the FIN is woken once the drain left, so the queue's memory is back in the pool first. */
    private fun finTaken(table: StreamTable): Retry {
        outbox.finTaken()
        table.sendEnded(stream, Side.Finished)
        return letGo()
    }

    private fun refused(
        table: StreamTable,
        code: Int,
        peer: QuicAppErrorCode,
    ): Retry {
        // quiche answers a peer's STOP_SENDING as a stopped stream; any other refusal of an open stream's bytes is
        // the stream gone the same way, so both read as the peer stopping it.
        if (code == QUICHE_ERR_STREAM_STOPPED) table.stopped(stream) else table.book.cut(table.io, stream)
        outbox.over(Gone.PeerStopped(peer))
        return Retry.Settled
    }

    /** Nothing more goes: the queue's memory goes back to the pool. */
    private fun letGo(): Retry {
        outbox.letGo()
        return Retry.Settled
    }
}

/** Whether quiche took bytes of a queue while a bounded wait was parked on it, since the wait's bound last passed. */
private enum class Progress { None, Made }
