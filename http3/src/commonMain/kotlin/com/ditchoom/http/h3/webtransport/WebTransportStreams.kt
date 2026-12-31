@file:OptIn(
    InternalIoApi::class,
    InternalQuicApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.StreamResetByPeer
import com.ditchoom.http.h3.StreamResetByUs
import com.ditchoom.http.h3.StreamStoppedByPeer
import com.ditchoom.http.h3.StreamStoppedByUs
import com.ditchoom.io.Deadline
import com.ditchoom.io.FinishAsked
import com.ditchoom.io.InPlaceReads
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OneByOneSends
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.transferFailed
import com.ditchoom.io.within
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.Gone
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.end
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

// A WebTransport session's data streams (draft-ietf-webtrans-http3-17 sections 4.2 to 4.4), over the QUIC streams' own directions. A read
// lends the buffer the QUIC stream holds and a write goes into its queue. They turn codes between the application's 32 bits and HTTP/3's,
// and answer the session's end where the QUIC stream would answer that it was stopped or reset.

/** An application code mapped into WebTransport's slice of HTTP/3's code space (draft-17 section 4.4). */
internal fun WebTransportAppErrorCode.toQuic(): QuicAppErrorCode = QuicAppErrorCode(WebTransportWire.toHttp3ErrorCode(value.toLong()))

/** A bidirectional stream: its two halves, which the stream's own verbs reach. */
internal class SessionStream(
    override val send: SessionSendStream,
    override val receive: SessionReceiveStream,
) : WebTransportStream

/**
 * The sending half of a session's stream. A stream this side opened owes its header ([HeaderDue.Owed]) until its first write, which carries
 * it in front of the bytes, in one send: no call sends the header alone but a finish with nothing before it.
 */
internal class SessionSendStream(
    private val quic: QuicSendSeam,
    private val live: LiveStream,
    header: HeaderDue.Initial,
) : WebTransportSendStream {
    private val header = AtomicReference<HeaderDue>(header)
    private val direction = AtomicReference<Sending>(Sending.Open)

    /** The direction as its app has it. */
    private sealed interface Sending {
        data object Open : Sending

        /** Its finish was asked for and has not come back: what is owed still leaves in front of it. */
        data object Finishing : Sending

        /** Over as [end] says, which every later call answers. */
        class Over(
            val end: End,
        ) : Sending
    }

    override val writePolicy: Deadline get() = quic.writePolicy

    // Closed by the stream when its sending direction is over, however it ends.
    private val sends: OneByOneSends =
        ScopedSends(
            { live.session.table.link.bufferFactory },
            live.session.table.link.clock,
            cut = { reset(WebTransportAppErrorCode.None) },
            takeNow = { takeNow(it) },
        ) { bytes, wait -> take(bytes, wait) }
            .also { live.sendsBy(it) }

    override val scopedSends: ScopedSends get() = sends

    /** [take] when it needs no wait: the direction and its session go on, the header has left, and QUIC's queue has room for all of [bytes]. */
    private fun takeNow(bytes: ReadBuffer): Boolean {
        if (direction.load() !== Sending.Open || header.load() !== HeaderDue.Clear) return false
        live.session.ifEnded { return false }
        val length = bytes.remaining()
        val sent =
            try {
                quic.tryWriteValue(bytes, Bytes, SendEnd.More)
            } catch (_: QuicStreamClosedException) {
                return false // [take] says how the direction ended
            }
        if (sent !== StreamSend.Queued) return false
        // QUIC reads in place and never moves the cursor.
        bytes.position(bytes.position() + length)
        return true
    }

    /** Writes every remaining byte of [bytes] and moves past them, or none is moved. */
    private suspend fun take(
        bytes: ReadBuffer,
        wait: Duration,
    ): Outcome<Unit, Failure> {
        val length = bytes.remaining()
        val policy = if (wait.isInfinite()) Deadline.UntilClosed else Deadline.Within(wait)
        val taken =
            writing(WaitEnd.of(wait, live.session.table.link.clock)) {
                headed({ quic.write(bytes, SendEnd.More, policy) }) { firstWrite(it, bytes, policy) }
            }
        // QUIC reads in place and never moves the cursor.
        return taken.fold({ Outcome.ok(bytes.position(bytes.position() + length)) }, { Outcome.failed(it) })
    }

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
        // A call that is cancelled leaves it so: the stream's owner finishes what was asked for.
        val asked = direction.compareAndSet(Sending.Open, Sending.Finishing)
        if (asked) live.endBegins()
        val finished = sends.finishingTransfer { finish() }
        if (asked) finished.fold({ }, { if (direction.compareAndSet(Sending.Finishing, Sending.Open)) live.endRefused() })
        return finished
    }

    /** Ends the direction, after every write before it: the FIN alone, or with the header where nothing was sent. */
    private suspend fun finish(): Outcome<Unit, TransferFailed> =
        writing(WaitEnd.of(writePolicy.toDuration(), live.session.table.link.clock)) {
            headed({ quic.writeEnd() }) { quic.writeValue(it, HeaderOnly, SendEnd.Finish, writePolicy) }
        }.fold(
            { finished() },
            // Finished before is finished.
            { if (it === End.WeFinished) Outcome.Ok else Outcome.failed(transferFailed(it)) },
        )

    /** QUIC took the finish: the direction is finished, unless the session's end or its block's cut had it first and reset it. */
    private fun finished(): Outcome<Unit, TransferFailed> {
        if (live.left(LiveStream.SEND) || live.hasArrived()) {
            over(End.WeFinished)
            return Outcome.Ok
        }
        live.session.ifEnded { return Outcome.failed(over(it.end)) }
        val end = over(End.WeReset(WebTransportAppErrorCode.None.end))
        return if (end === End.WeFinished) Outcome.Ok else Outcome.failed(end)
    }

    override fun reset(code: WebTransportAppErrorCode) {
        val ours = End.WeReset(code.end)
        if (over(ours) !== ours) return
        if (live.isOpen(LiveStream.SEND)) live.tell { StreamResetByUs(it, code.toQuic(), ResetWhy.ByApplication) }
        quic.reset(code.toQuic())
        live.left(LiveStream.SEND)
    }

    /** Whether [closeWrite] was called, and was not told that it failed. */
    fun finishAsked(): FinishAsked =
        when (val now = direction.load()) {
            Sending.Open -> FinishAsked.No
            Sending.Finishing -> FinishAsked.Yes
            is Sending.Over -> if (now.end === End.WeFinished) FinishAsked.Yes else FinishAsked.No
        }

    /** What is queued leaves, however slow the peer, as [closeWrite] does; what cannot leave cuts the direction. The session's end ends the wait. */
    suspend fun flush(cutWith: Long) {
        if (sends.flushed(Deadline.UntilClosed) is Failure) live.cutSend(cutWith)
    }

    // Settles the direction as over with [end]; the first end stays.
    private fun over(end: End): End {
        while (true) {
            val now = direction.load()
            if (now is Sending.Over) return now.end
            if (direction.compareAndSet(now, Sending.Over(end))) return end
        }
    }

    /** Runs [write], whose wait ends at [until], while the direction and its session go on, and answers what came of it in the app's terms. */
    private suspend inline fun writing(
        until: WaitEnd,
        write: () -> StreamWrite,
    ): Outcome<Unit, Failure> {
        when (val now = direction.load()) {
            is Sending.Over -> return Outcome.failed(now.end)
            Sending.Open, Sending.Finishing -> Unit
        }
        // The session's end reset the direction: it is the answer, whether or not QUIC would still take bytes.
        live.session.ifEnded { return Outcome.failed(over(it.end)) }
        val written =
            try {
                write()
            } catch (closed: QuicStreamClosedException) {
                live.session.ifEnded { return Outcome.failed(over(it.end)) }
                when (val now = direction.load()) {
                    is Sending.Over -> return Outcome.failed(now.end)
                    Sending.Open, Sending.Finishing -> throw closed
                }
            }
        return when (written) {
            StreamWrite.Written -> Outcome.Ok
            is StreamWrite.NotWritten -> Outcome.failed(refused(written, until))
        }
    }

    // Why a write or a finish did not go. One refused for another call's write or as too large leaves the direction as it was.
    private suspend fun refused(
        written: StreamWrite.NotWritten,
        until: WaitEnd,
    ): Failure {
        when (written) {
            is NotNow, is NeverThis -> Unit
            is Gone -> {
                if (written is Gone.PeerStopped && live.isOpen(LiveStream.SEND)) live.tell { StreamStoppedByPeer(it, written.code) }
                live.left(LiveStream.SEND)
            }
        }
        if (written is Gone.PeerStopped && written.code.value == WebTransportWire.WT_SESSION_GONE) sessionEnds(until)
        live.session.ifEnded { return over(it.end) }
        return when (written) {
            Gone.Finished -> over(End.WeFinished)
            is Gone.PeerStopped -> over(End.PeerReset(WebTransportWire.decodeStreamCode(written.code.value).end))
            is Gone.ConnectionEnded -> over(live.session.awaitEnd())
            is Gone.DeadlinePassed -> DeadlinePassed(written.bytesTaken)
            NotNow.SenderBusy -> Busy(BusyKind.Sender)
            is NeverThis.TooLarge -> TooLarge(written.neededBytes.inWholeBytes, written.maxBytes.inWholeBytes)
        }
    }

    /** The peer stopped the stream with its session: waits for the session's end, or until [until] when it is not in time. */
    private suspend fun sessionEnds(until: WaitEnd) {
        val clock = live.session.table.link.clock
        clock.within<Unit>(until.left(clock), { }) { live.session.ended.await() }
    }

    /**
     * Runs [plain] once the header is clear; else claims the header for [first] and is clear after when it left with that write. A call made
     * while another holds the header is a second sender.
     */
    private inline fun headed(
        plain: () -> StreamWrite,
        first: (HeaderDue.Owed) -> StreamWrite,
    ): StreamWrite {
        while (true) {
            when (val now = header.load()) {
                HeaderDue.Clear -> return plain()
                HeaderDue.Placing -> return NotNow.SenderBusy
                is HeaderDue.Owed -> {
                    if (!header.compareAndSet(now, HeaderDue.Placing)) continue
                    try {
                        val answer = first(now)
                        if (answer === StreamWrite.Written) header.store(HeaderDue.Clear)
                        return answer
                    } finally {
                        header.compareAndSet(HeaderDue.Placing, now).let { }
                    }
                }
            }
        }
    }

    // The first write, as the header's holder: [bytes] whole behind the header when one value takes them, else the header
    // with the first piece one value takes, then the rest as a plain write. The header is clear once the first value left.
    private suspend fun firstWrite(
        owed: HeaderDue.Owed,
        bytes: ReadBuffer,
        policy: Deadline,
    ): StreamWrite {
        val whole = quic.writeValue(bytes, SizedHeaderFirst(owed, Bytes), SendEnd.More, policy)
        if (whole !is NeverThis.TooLarge) return whole
        val piece = whole.maxBytes.toIntOrThrow() - owed.bytes
        val first = quic.writeValue(bytes, SizedHeaderFirst(owed, BytesPiece(piece)), SendEnd.More, policy)
        if (first !== StreamWrite.Written) return first
        header.store(HeaderDue.Clear)
        // A view of the rest, so [bytes] stay where the caller left them.
        val rest = bytes.slice(bytes.position() + piece, bytes.remaining() - piece)
        try {
            return when (val written = quic.write(rest, SendEnd.More, policy)) {
                is Gone.DeadlinePassed -> Gone.DeadlinePassed(piece + written.bytesTaken)
                else -> written
            }
        } finally {
            // The view holds a share of the caller's run if it is pooled; the write only borrowed it.
            rest.freeIfNeeded()
        }
    }
}

/**
 * The receiving half of a session's stream. A read is lent the buffer the QUIC stream holds and gives it back when its block ends, so nothing
 * is copied ([InPlaceReads]); what the block leaves unread stays there for the next read. After the session's end what QUIC holds already is
 * still read: the stream's bytes and its own end come before the session's.
 */
internal class SessionReceiveStream(
    private val quic: QuicReadSeam,
    private val live: LiveStream,
) : InPlaceReads<Any>(),
    WebTransportReceiveStream {
    override val readPolicy: Deadline get() = quic.readPolicy

    override val scopedReads: ScopedReads get() = this

    override val clock: Clock get() = live.session.table.link.clock

    override val mostBytes: ByteCount get() = ReadAtLeast.MAX_FRAME_BYTES

    /** How many bytes the read in flight asked for: an end found by one that asked for more may leave fewer than that held. */
    private var asking = 1

    /** The session had ended before the read asked, and the stream has no more than it was asked for: at most fewer bytes. */
    private object NothingMore

    // One frame, this one's, holds a read while it waits.
    override suspend fun ask(
        atLeast: Int,
        wait: Duration,
    ): Any {
        asking = atLeast
        val until = WaitEnd.of(wait, quic.clock)
        live.readBegan()
        val got =
            try {
                val over = live.session.state() is SessionState.Ended
                val answer =
                    quic.readNextKeeping(
                        if (over) WaitEnd.of(Duration.ZERO, quic.clock) else until,
                        ReadAtLeast.ofFrame(atLeast.bytes),
                    )
                if (over && answer === ScopedRead.DeadlinePassed) NothingMore else answer
            } catch (closed: QuicStreamClosedException) {
                closed
            } finally {
                live.readEnded()
            }
        return when (got) {
            is ScopedRead.End.PeerReset -> if (got.code.value == WebTransportWire.WT_SESSION_GONE) sessionEndOr(got, until) else got
            is ScopedRead.End.ConnectionEnded -> live.session.ended.await()
            else -> got
        }
    }

    /** The peer reset the stream with its session: the session's end, once it is here, or the reset itself when it is not in time. */
    private suspend fun sessionEndOr(
        reset: ScopedRead.End.PeerReset,
        until: WaitEnd,
    ): Any =
        live.session.table.link.clock
            .within<Any>(until.left(quic.clock), { reset }) { live.session.ended.await() }

    override fun settle(asked: Any): Any =
        when (asked) {
            is ReadBuffer -> asked
            ScopedRead.DeadlinePassed -> DEADLINE_PASSED
            NothingMore -> if (asking > 1) Short else sessionGone()
            // The peer sends no more, and the stream keeps bytes for a smaller read: the direction stays open, so that whoever is done with
            // it (a stop, its block's return, the session's end) stops the stream, which lets them go.
            is ScopedRead.EndedShort -> {
                metReset(asked.end)
                Short
            }
            is ScopedRead.End -> {
                metReset(asked)
                live.left(LiveStream.RECEIVE)
                when (asked) {
                    ScopedRead.End.PeerFinished -> End.PeerFinished
                    is ScopedRead.End.PeerReset -> End.PeerReset(WebTransportWire.decodeStreamCode(asked.code.value).end)
                    is ScopedRead.End.ConnectionEnded -> sessionEnd { asked.end.underSession() }
                }
            }
            is ScopedRead.Broken -> {
                live.left(LiveStream.RECEIVE)
                asked.failure.asEnd()
            }
            is SessionOver -> {
                live.left(LiveStream.RECEIVE)
                asked.end
            }
            is QuicStreamClosedException -> {
                live.left(LiveStream.RECEIVE)
                sessionEnd { endedByUs { throw asked } }
            }
            // A stream's read answers bytes or why there are none: nothing else is its answer.
            else -> End.Lost(LossKind.Other)
        }

    private inline fun sessionEnd(otherwise: () -> End): End {
        live.session.ifEnded { return it.end }
        return otherwise()
    }

    /** The session ended and the stream holds nothing more: it is stopped with `WT_SESSION_GONE`, and the read answers the end. */
    private fun sessionGone(): End {
        live.stopUnread(WebTransportWire.WT_SESSION_GONE)
        return sessionEnd { End.Lost(LossKind.Other) }
    }

    /** The peer's reset is told to the observer the first time it is met. */
    private fun metReset(end: ScopedRead.End) {
        if (end is ScopedRead.End.PeerReset && live.resetMet()) live.tell { StreamResetByPeer(it, end.code) }
    }

    override fun giveBack(
        bytes: ReadBuffer,
        need: Int,
    ) = quic.readKept(bytes)

    // The reads' end is told to the app; the bytes the stream still holds go with the stream when its block returns.
    override fun unreadable() = Unit

    override fun stop(code: WebTransportAppErrorCode) {
        val tells = live.asksPeerToStop()
        // An end the reads came to already stays theirs.
        if (!live.left(LiveStream.RECEIVE)) return
        weEnded(End.WeClosed(code.end))
        if (tells) live.tell { StreamStoppedByUs(it, code.toQuic(), ResetWhy.ByApplication) }
        quic.stop(code.toQuic())
    }

    private companion object {
        val DEADLINE_PASSED = DeadlinePassed(0)
    }
}
