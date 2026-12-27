@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.io.Arrival
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.FinishAsked
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OneByOneSends
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.SendAfterBlock
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.sendAfter
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.TooLarge
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportCloseInfo
import com.ditchoom.webtransport.WebTransportException
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.end
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import com.ditchoom.http.h3.webtransport.WebTransportReceiveStream as RichReceive
import com.ditchoom.http.h3.webtransport.WebTransportSendStream as RichSend
import com.ditchoom.http.h3.webtransport.WebTransportSession as Http3Session
import com.ditchoom.http.h3.webtransport.WebTransportStream as RichBidi

/**
 * The neutral [WebTransportSession] over an http3 session: its streams are the io stream halves, opened and accepted through
 * [com.ditchoom.io.BidiStreams] and [com.ditchoom.io.UniStreams]. The peer's streams reach [acceptEach] and [acceptUniEach] through
 * one handler, which holds each stream open until the block that took it returns or the session ends.
 *
 * Reads lend the bytes QUIC holds in place, as the core's streams do ([NeutralReads]): a block is shown the stream's own buffer
 * and what it leaves unread stays there for the next read. Nothing is copied but at the end of a stream that holds fewer bytes
 * than a read asked for.
 */
@OptIn(InternalQuicApi::class, InternalSocketApi::class)
internal class NeutralWebTransportSession(
    private val session: Http3Session,
) : WebTransportSession {
    private class Held<S>(
        val stream: S,
        val done: CompletableDeferred<HoldEnd>,
    )

    /** Why a held stream is held no longer. */
    private sealed interface HoldEnd {
        /** Its block ended, as [how] says. */
        class Block(
            val how: WorkEnd,
        ) : HoldEnd

        /** The session ended, which reset the stream, whether a block has it or none ever took it. */
        data object Session : HoldEnd
    }

    /** What a held stream sends. */
    private sealed interface Sending {
        /** Whether its block asked for the end of it. */
        fun finishAsked(): FinishAsked

        /** What a codec write still owes leaves, however slow the peer, as closeWrite does; what cannot leave cuts the direction. The session's end ends the wait. */
        suspend fun flush()

        /** The peer opened it to send only. */
        data object Nothing : Sending {
            override fun finishAsked() = FinishAsked.No

            override suspend fun flush() = Unit
        }

        class By(
            private val send: NeutralSendStream,
            private val live: LiveStream,
        ) : Sending {
            override fun finishAsked() = send.finishAsked()

            override suspend fun flush() {
                if (send.scopedSends.flushed(Deadline.UntilClosed) is Failure) live.cutSend(Http3ErrorCode.INTERNAL_ERROR)
            }
        }
    }

    private val bidi = Unclaimed<Held<WebTransportStream>>()
    private val uni = Unclaimed<Held<WebTransportReceiveStream>>()

    // Hosts the one call that hands the peer's streams over; it ends with the session, which ends with its connection at the latest.
    private val scope = CoroutineScope(SupervisorJob())

    init {
        scope.startOwed(begins = Begins.Always, work = { session.handleStreams { hold(this) }.let { } }) {
            bidi.close()
            uni.close()
        }
    }

    private suspend fun hold(incoming: WebTransportIncomingStream) {
        val done = CompletableDeferred<HoldEnd>()
        val live =
            when (incoming) {
                is RichBidi -> incoming.send.live
                is RichReceive -> incoming.live
            }
        val sending: Sending =
            when (incoming) {
                is RichBidi -> {
                    val stream = NeutralStream(incoming, session)
                    bidi.offer(Held(stream, done))
                    Sending.By(stream.send, live)
                }
                is RichReceive -> {
                    uni.offer(Held(NeutralReceiveStream(incoming), done))
                    Sending.Nothing
                }
            }
        coroutineScope {
            val ended =
                launch {
                    session.awaitEnd()
                    done.complete(HoldEnd.Session)
                }
            // The stream ends as this returns, finished if its direction is still open.
            when (val end = done.await()) {
                HoldEnd.Session -> sending.flush()
                is HoldEnd.Block ->
                    when (end.how.sendAfter(sending.finishAsked())) {
                        SendAfterBlock.Finish -> {
                            // A block that returned has its peer's direction stopped as this returns, with no error.
                            when (end.how) {
                                WorkEnd.Returned -> Unit
                                is WorkEnd.Cancelled, WorkEnd.NeverRan -> live.stopUnread(Http3ErrorCode.REQUEST_CANCELLED)
                                is WorkEnd.Threw -> live.stopUnread(Http3ErrorCode.INTERNAL_ERROR)
                            }
                            sending.flush()
                        }
                        SendAfterBlock.Reset -> live.abandonUnfinished(Http3ErrorCode.REQUEST_CANCELLED)
                        SendAfterBlock.Cut -> live.cut(Http3ErrorCode.INTERNAL_ERROR)
                    }
            }
            ended.cancel()
        }
    }

    override val isClosed: Boolean get() = session.life() is WebTransportLife.Ended

    override val closeInfo: WebTransportCloseInfo?
        get() =
            when (val now = session.life()) {
                is WebTransportLife.Ended -> now.end.toCloseInfo()
                is WebTransportLife.Open, is WebTransportLife.Draining -> null
            }

    override suspend fun awaitClosed(): WebTransportCloseInfo = session.awaitEnd().toCloseInfo()

    override suspend fun awaitEnd(): End = session.awaitEnd().toEnd()

    override suspend fun open(wait: Deadline): StreamOpen<WebTransportStream> =
        when (val opened = session.openStream(wait)) {
            is WebTransportStreamOpen.Opened -> StreamOpen.Opened(NeutralStream(opened.stream, session))
            is WebTransportStreamOpen.NotOpened -> opened.toNeutral()
        }

    override suspend fun openUni(wait: Deadline): StreamOpen<WebTransportSendStream> =
        when (val opened = session.openSendStream(wait)) {
            is WebTransportStreamOpen.Opened -> StreamOpen.Opened(NeutralSendStream(opened.stream) { session.bufferFactory })
            is WebTransportStreamOpen.NotOpened -> opened.toNeutral()
        }

    override suspend fun acceptEach(each: suspend (Arrival<WebTransportStream>) -> Unit): End = accepting(bidi, each)

    override suspend fun acceptUniEach(each: suspend (Arrival<WebTransportReceiveStream>) -> Unit): End = accepting(uni, each)

    // Each stream's block runs on its own coroutine; the stream is released when it ends, and [hold] does it by how it ended. The loop ends with the session. A stream stays in
    // the queue until this takes it, and from then on its block begins, also when this is cancelled meanwhile: so it is always released.
    private suspend fun <S> accepting(
        from: Unclaimed<Held<S>>,
        each: suspend (Arrival<S>) -> Unit,
    ): End {
        coroutineScope {
            while (true) {
                val held = from.next(got = { it }, over = { return@coroutineScope })
                startOwed(begins = Begins.Always, work = { each(Arrival.Confirmed(held.stream)) }) { how ->
                    held.done.complete(HoldEnd.Block(how))
                }
            }
        }
        return session.awaitEnd().toEnd()
    }

    /** Always the endpoint: a connection whose peer lacks datagrams refuses the CONNECT ([WebTransportRefusal.PeerLacks]), so no session lacks them. */
    override val datagrams: Datagrams.OnePeer = session.datagrams

    override suspend fun close(
        code: UInt,
        reason: String,
    ) {
        when (val made = WebTransportClose.of(code, reason)) {
            is WebTransportCloseOf.Made -> session.close(made.close)
            is WebTransportCloseOf.ReasonTooLong -> throw WebTransportException(WebTransportFailure.CloseReasonTooLong(made.bytes))
        }
    }
}

/**
 * How the session ended, in the library's own ends: a close keeps its code; a lost connection, a violation or a reset does not look like one.
 * A violation that is not HTTP/3 framing has no exact [End.Violated], so it answers [End.Lost].
 */
@OptIn(InternalQuicApi::class)
internal fun WebTransportSessionEnd.toEnd(): End =
    when (this) {
        is WebTransportSessionEnd.ByPeer -> End.PeerClosed(RawCode(close.code.toLong()), PeerReason.of(close.reason))
        is WebTransportSessionEnd.ByLocal -> End.WeClosed(RawCode(close.code.toLong()))
        is WebTransportSessionEnd.AbortedByPeer -> End.PeerReset(code)
        is WebTransportSessionEnd.AbortedByLocal ->
            when (val why = why) {
                is WebTransportAbort.HandlerFailed -> End.Threw(why.thrown)
                else -> End.WeReset(EndCode.None)
            }
        is WebTransportSessionEnd.PeerViolated ->
            when (val violation = violation) {
                is WebTransportViolation.Framing -> violation.violation
                else -> End.Lost(LossKind.Other)
            }
        is WebTransportSessionEnd.ConnectionEnded -> end.asEnd()
    }

private fun WebTransportSessionEnd.toCloseInfo(): WebTransportCloseInfo =
    when (this) {
        is WebTransportSessionEnd.ByPeer -> WebTransportCloseInfo(close.code, close.reason)
        is WebTransportSessionEnd.ByLocal -> WebTransportCloseInfo(close.code, close.reason)
        is WebTransportSessionEnd.AbortedByPeer,
        is WebTransportSessionEnd.AbortedByLocal,
        is WebTransportSessionEnd.PeerViolated,
        is WebTransportSessionEnd.ConnectionEnded,
        -> WebTransportCloseInfo()
    }

private fun WebTransportStreamOpen.NotOpened.toNeutral(): StreamOpen.NotOpened =
    when (this) {
        is WebTransportStreamOpen.SessionEnded -> StreamOpen.NotOpened.ConnectionEnded(end.toEnd())
        WebTransportStreamOpen.DeadlinePassed -> StreamOpen.NotOpened.DeadlinePassed
    }

internal fun policyOf(wait: Duration): Deadline = if (wait.isInfinite()) Deadline.UntilClosed else Deadline.Within(wait)

/** One direction of a stream: open, or over as [end] says, which every later call answers. */
internal sealed interface Direction {
    data object Open : Direction

    class Over(
        val end: End,
    ) : Direction
}

/** The sending direction of a stream. */
private sealed interface SendDirection {
    data object Open : SendDirection

    /** Its finish was asked for and has not come back: what is owed still leaves in front of it. */
    data object Finishing : SendDirection

    /** Over as [end] says, which every later call answers. */
    class Over(
        val end: End,
    ) : SendDirection
}

/** The sending half of a stream: its direction's state beside the rich stream's own. */
@OptIn(InternalSocketApi::class)
internal class NeutralSendStream(
    private val rich: RichSend,
    memoryOf: () -> BufferFactory,
) : WebTransportSendStream {
    private val direction = AtomicReference<SendDirection>(SendDirection.Open)

    override val writePolicy: Deadline get() = rich.writePolicy

    // Closed by the stream when its sending direction is over, however it ends.
    private val sends: OneByOneSends =
        ScopedSends(
            memoryOf,
            rich.live.session.table.link.clock,
            cut = { reset(CUT) },
        ) { buffer, wait -> write(buffer, wait) }
            .also { rich.live.sendsBy(it) }

    override val scopedSends: ScopedSends get() = sends

    // Settles the direction as over with [end]; the first end stays.
    private fun over(end: End): End {
        while (true) {
            val now = direction.load()
            if (now is SendDirection.Over) return now.end
            if (direction.compareAndSet(now, SendDirection.Over(end))) return end
        }
    }

    private suspend fun write(
        buffer: ReadBuffer,
        wait: Duration,
    ): Outcome<Unit> {
        when (val now = direction.load()) {
            is SendDirection.Over -> return Outcome.failed(now.end)
            SendDirection.Open, SendDirection.Finishing -> Unit
        }
        val length = buffer.remaining()
        return when (val written = rich.writePart(buffer, SendEnd.More, policyOf(wait))) {
            // The rich write reads in place and never moves the cursor; a scoped send takes the bytes, so it moves past them.
            WebTransportWrite.Written -> {
                buffer.position(buffer.position() + length)
                Outcome.ok(Unit)
            }
            is WebTransportWrite.NotWritten -> Outcome.failed(refused(written))
        }
    }

    // The failure a refused write or finish answers; a gone direction stays gone.
    private fun refused(written: WebTransportWrite.NotWritten): com.ditchoom.outcome.Failure =
        when (written) {
            WebTransportGone.Finished -> over(End.WeFinished)
            is WebTransportGone.PeerStopped -> over(End.PeerReset(written.code.end))
            is WebTransportGone.SessionEnded -> over(written.end.toEnd())
            is WebTransportGone.DeadlinePassed -> DeadlinePassed(written.bytesTaken)
            WebTransportNotNow.SenderBusy -> Busy(BusyKind.Sender)
            is WebTransportNeverThis.TooLarge ->
                TooLarge(
                    written.neededBytes.toIntOrThrow().toLong(),
                    written.maxBytes.toIntOrThrow().toLong(),
                )
        }

    /** Whether [closeWrite] was called, and was not told that it failed. */
    fun finishAsked(): FinishAsked =
        when (val now = direction.load()) {
            SendDirection.Open -> FinishAsked.No
            SendDirection.Finishing -> FinishAsked.Yes
            is SendDirection.Over -> if (now.end === End.WeFinished) FinishAsked.Yes else FinishAsked.No
        }

    override suspend fun closeWrite(): Outcome<Unit> {
        // A call that is cancelled leaves it so: the stream's owner finishes what was asked for.
        val asked = direction.compareAndSet(SendDirection.Open, SendDirection.Finishing)
        val finished = sends.finishing { finished() }
        if (asked) finished.fold({ }, { direction.compareAndSet(SendDirection.Finishing, SendDirection.Open) })
        return finished
    }

    /** Ends our direction, after every write before it. */
    private suspend fun finished(): Outcome<Unit> {
        when (val now = direction.load()) {
            is SendDirection.Over -> return if (now.end === End.WeFinished) Outcome.Ok else Outcome.failed(now.end)
            SendDirection.Open, SendDirection.Finishing -> Unit
        }
        return when (val written = rich.finish()) {
            WebTransportWrite.Written -> {
                over(End.WeFinished)
                Outcome.Ok
            }
            is WebTransportWrite.NotWritten -> {
                val why = refused(written)
                if (why === End.WeFinished) Outcome.Ok else Outcome.failed(why)
            }
        }
    }

    override fun reset(code: WebTransportAppErrorCode) {
        if (over(End.WeReset(code.end)) is End.WeReset) rich.reset(code)
    }

    private companion object {
        /** A message whose rest never leaves: the code that says the stream has no clean end. */
        val CUT = WebTransportAppErrorCode(0u)
    }
}

/** The receiving half of a stream: its reads are [NeutralReads], the stream's own bytes lent in place. */
@OptIn(InternalSocketApi::class)
private class NeutralReceiveStream(
    private val rich: RichReceive,
) : WebTransportReceiveStream {
    private val reads = NeutralReads(rich)

    override val readPolicy: Deadline get() = rich.readPolicy

    override val scopedReads: ScopedReads get() = reads

    override fun stop(code: WebTransportAppErrorCode) {
        if (reads.stopped(code)) rich.stop(code)
    }
}

/** A bidirectional stream: its two halves, which the stream's own verbs reach. */
@OptIn(InternalSocketApi::class)
private class NeutralStream(
    rich: RichBidi,
    session: Http3Session,
) : WebTransportStream {
    override val send: NeutralSendStream = NeutralSendStream(rich.send) { session.bufferFactory }
    override val receive: WebTransportReceiveStream = NeutralReceiveStream(rich.receive)
}

/** The session as the neutral [WebTransportSession], for code that holds the rich one (a server's offer handler). */
fun Http3Session.neutral(): WebTransportSession = NeutralWebTransportSession(this)
