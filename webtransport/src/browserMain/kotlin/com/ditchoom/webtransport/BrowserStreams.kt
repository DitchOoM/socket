@file:OptIn(InternalIoApi::class, EngineApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.FinishAsked
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.OneByOneSends
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.SendAfterBlock
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.sendAfter
import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * The browser WebTransport streams: the page's readers and writers as the WebTransport stream halves
 * ([WebTransportSendStream], [WebTransportReceiveStream], [WebTransportStream]), the one set of types the native streams answer too.
 *
 * Liveness is the QUIC idle timeout (inside the browser), so reads and writes default to [Deadline.UntilClosed]; a call
 * that must end names its own [Deadline.Within]. JavaScript has one thread, so the plain state below is never shared.
 */
private val DEFAULT_WRITE_POLICY = Deadline.UntilClosed

/** Where the sending half of a stream stands. */
private sealed interface SendState {
    data object Open : SendState

    /** Its end was asked for: what is owed still leaves in front of it. */
    data object Finishing : SendState

    /** The page was told to close it: nothing more is written. */
    data object Closing : SendState

    /** Over as [end] says, which every later call answers. */
    class Over(
        val end: End,
    ) : SendState
}

/** Outgoing unidirectional WebTransport stream (draft section 4.1): a [WebTransportSendStream]. */
@OptIn(InternalSocketApi::class, EngineApi::class) // the browser streams implement the closed WebTransport interfaces
internal class BrowserSendStream(
    private val writer: BrowserWriter,
    private val sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
    memory: BufferFactory = BufferFactory.Default,
    private val finishes: BrowserFinishes = BrowserFinishes(),
) : WebTransportSendStream {
    private var state: SendState = SendState.Open

    override val writePolicy: Deadline get() = DEFAULT_WRITE_POLICY

    private val sends: OneByOneSends =
        ScopedSends({ memory }, clock = MonotonicClock, cut = { abort(CUT) }) { buffer, deadline -> write(buffer, deadline) }

    override val scopedSends: ScopedSends get() = sends

    private val kept = BrowserSendMemory(scopedSends, sessionEnd)

    /** Writes [buffer] within [deadline]: nothing left of it on success, the end the write found on failure. */
    private suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): Outcome<Unit, TransferFailed> {
        when (val now = state) {
            is SendState.Over -> return Outcome.failed(now.end)
            SendState.Closing -> return Outcome.failed(End.WeFinished)
            SendState.Open, SendState.Finishing -> Unit
        }
        if (!buffer.hasRemaining()) return Outcome.Ok
        try {
            if (withTimeoutOrNull(deadline) { writer.write(buffer) } == null) {
                // The bytes may still go out: the direction is reset so the peer never reads a part as the whole.
                abort(CUT)
                return Outcome.failed(DeadlinePassed(0))
            }
        } catch (rejected: BrowserRejected) {
            return Outcome.failed(over(rejected.why.toReadEnd(sessionEnd, deadline)))
        }
        buffer.position(buffer.limit())
        return Outcome.Ok
    }

    /** Whether [closeWrite] was called, and was not told that it failed. */
    fun finishAsked(): FinishAsked =
        when (val now = state) {
            SendState.Open -> FinishAsked.No
            SendState.Finishing, SendState.Closing -> FinishAsked.Yes
            is SendState.Over -> if (now.end === End.WeFinished) FinishAsked.Yes else FinishAsked.No
        }

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = finishes.counted { closeInOrder() }

    private suspend fun closeInOrder(): Outcome<Unit, TransferFailed> {
        if (state === SendState.Open) state = SendState.Finishing
        // What is queued leaves before our direction ends, as every stream's closeWrite does. A call that is cancelled leaves
        // the direction finishing: the block's end goes on with it.
        val owed = sends.flushed(Deadline.UntilClosed)
        if (owed is Failure && state === SendState.Finishing) {
            state = SendState.Open
            return Outcome.failed(transferFailed(owed))
        }
        return sends.finishingTransfer { finished() }
    }

    /** Ends our direction, after every write before it. */
    private suspend fun finished(): Outcome<Unit, TransferFailed> {
        when (val now = state) {
            is SendState.Over -> return if (now.end === End.WeFinished) Outcome.Ok else Outcome.failed(now.end)
            SendState.Closing -> return Outcome.Ok
            SendState.Open, SendState.Finishing -> Unit
        }
        state = SendState.Closing
        kept.over()
        try {
            writer.close()
        } catch (rejected: BrowserRejected) {
            return Outcome.failed(over(rejected.why.toReadEnd(sessionEnd, DEFAULT_WRITE_POLICY.toDuration())))
        }
        over(End.WeFinished)
        return Outcome.Ok
    }

    /** Abort the send side (`RESET_STREAM`) carrying [code]. */
    override fun reset(code: WebTransportAppErrorCode) {
        if (state !is SendState.Over) abort(code)
    }

    /** The block that had the stream is over, as [how] says ([com.ditchoom.io.BidiStreams.acceptEach]). */
    suspend fun leave(how: WorkEnd) {
        when (how.sendAfter(finishAsked())) {
            SendAfterBlock.Finish -> closeWrite().fold({ }, { reset(CUT) })
            // The page cannot tell when what it wrote is acknowledged: its reset drops what the browser has not sent.
            SendAfterBlock.Reset, SendAfterBlock.Cut -> reset(CUT)
        }
    }

    /** Its opener left before the page made it. */
    fun unwanted() = reset(CUT)

    private fun abort(code: WebTransportAppErrorCode) {
        over(End.WeReset(code.end))
        writer.abort(code.value)
    }

    /** The first end stays. */
    private fun over(end: End): End {
        val now = state
        if (now is SendState.Over) return now.end
        state = SendState.Over(end)
        kept.over()
        return end
    }

    private companion object {
        /** A page's code is WebTransport's own space, where no number has a meaning of its own. */
        val CUT = WebTransportAppErrorCode(0u)
    }
}

/** Incoming unidirectional WebTransport stream (draft section 4.1): a [WebTransportReceiveStream]. */
@OptIn(InternalSocketApi::class, EngineApi::class) // the browser streams implement the closed WebTransport interfaces
internal class BrowserReceiveStream(
    private val reader: BrowserReader,
    private val sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) : WebTransportReceiveStream {
    private var state: BrowserReadState = BrowserReadState.Reading

    override val readPolicy: Deadline get() = Deadline.UntilClosed

    private val chunks =
        object : ChunkReads {
            override suspend fun next(deadline: Duration): Any {
                when (val now = state) {
                    is BrowserReadState.Ended -> return now.end
                    BrowserReadState.Reading -> Unit
                }
                return try {
                    when (val chunk = withTimeoutOrNull(deadline) { reader.read() }) {
                        null -> DeadlinePassed(0)
                        is BrowserChunk.Bytes -> chunk.bytes
                        BrowserChunk.Done -> over(End.PeerFinished)
                    }
                } catch (rejected: BrowserRejected) {
                    over(rejected.why.toReadEnd(sessionEnd, deadline))
                }
            }
        }

    override val scopedReads: ScopedReads = ChunkedReads(chunks, clock = MonotonicClock)

    /** Cancel the receive side (`STOP_SENDING`) carrying [code]: our reads end `WeClosed(code)` from now on. */
    override fun stop(code: WebTransportAppErrorCode) {
        if (state is BrowserReadState.Ended) return
        state = BrowserReadState.Ended(End.WeClosed(code.end))
        reader.cancel(code.value)
    }

    /** The block that had the stream is over: what it did not read to its end is stopped. */
    fun leave() = stop(WebTransportAppErrorCode(0u))

    private fun over(end: End): End =
        when (val now = state) {
            is BrowserReadState.Ended -> now.end
            BrowserReadState.Reading -> end.also { state = BrowserReadState.Ended(it) }
        }
}

/** Bidirectional WebTransport stream (draft section 4.2): a [WebTransportStream]. */
@OptIn(InternalSocketApi::class, EngineApi::class) // the browser streams implement the closed WebTransport interfaces
internal class BrowserBidiStream(
    stream: BrowserBidi,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
    finishes: BrowserFinishes = BrowserFinishes(),
) : WebTransportStream {
    override val send = BrowserSendStream(stream.writer, sessionEnd, finishes = finishes)
    override val receive = BrowserReceiveStream(stream.reader, sessionEnd)

    /** Its opener left before the page made it: both directions end. */
    fun unwanted() {
        receive.leave()
        send.unwanted()
    }

    /** The block that had the stream is over, as [how] says. Its receiving direction first: the sending one may have to wait. */
    suspend fun leave(how: WorkEnd) {
        receive.leave()
        send.leave(how)
    }
}
