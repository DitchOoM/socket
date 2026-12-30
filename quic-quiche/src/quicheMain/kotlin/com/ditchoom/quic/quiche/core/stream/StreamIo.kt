package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.AbortKind
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.Doer
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.quiche.StreamRecvResult
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnFacts
import com.ditchoom.quic.quiche.core.observe.DriverActions
import com.ditchoom.quic.quiche.core.observe.aborted
import com.ditchoom.quic.quiche.core.observe.received
import com.ditchoom.quic.quiche.core.observe.written
import kotlinx.coroutines.Runnable

/** Whether a write ends our side of the stream. */
internal enum class WriteEnd { More, Finish }

/** Which half a shutdown stops: the peer's sending (STOP_SENDING) or ours (RESET_STREAM). */
internal enum class ShutdownSide { Read, Write }

/**
 * A stream's bytes: with [StreamSend], the only file that sends, receives or shuts down stream data in quiche. Handing
 * quiche stream data is [StreamSend]'s alone, which only a [StreamTable] that is [Streams.Open] holds.
 */
@Confined
internal class StreamIo(
    private val q: QuicheConnRef,
    /** Where each write handed to quiche is recorded. */
    val actions: DriverActions,
    /** What the connection tells its observer of its streams; off, each place reads one flag. */
    val facts: ConnFacts = ConnFacts.Off,
) {
    /** Monotonic: sends that gave quiche bytes or a FIN, and shutdowns, each something the peer will be sent. */
    var output = 0L
        private set

    /** A send gave quiche bytes or a FIN. */
    fun counted() {
        output++
    }

    /**
     * What [stream] can take now, or a quiche error once it can take nothing more. Asking is also what lets quiche
     * let go of a stream the peer stopped once both directions are over.
     */
    fun capacity(stream: QuicStreamId): Long = q.api.connStreamCapacity(q.handle, stream)

    /** Whether any stream has bytes, or a FIN, that the peer has not acknowledged. */
    fun dataUnacknowledged(): Boolean = q.api.connStreamDataUnacknowledged(q.handle)

    /** One count of [stream]'s send side, as it stood before any reset of it: see [QuicheApi.connStreamSendCount][com.ditchoom.quic.quiche.QuicheApi.connStreamSendCount]. */
    fun sendCount(
        stream: QuicStreamId,
        which: Int,
    ): Long = q.api.connStreamSendCount(q.handle, stream.id, which)

    /**
     * Reads up to [length] bytes of [stream] to [address]. A read with no room finds nothing yet, and quiche is not asked: when it
     * finds a FIN alone, quiche lists the finished stream as readable for as long as the connection lives.
     */
    fun recv(
        stream: QuicStreamId,
        address: Long,
        length: Int,
    ): StreamRecvStep {
        if (length <= 0) return StreamRecvStep.of(StreamRecvResult.Done)
        val step = q.api.connStreamRecvStep(q.handle, stream, address, length)
        if (facts.info) {
            step.fold(
                more = { read -> if (read > 0) facts.received(stream.id, read, false) },
                last = { read -> facts.received(stream.id, read, true) },
                nothingYet = {},
                gone = {},
                reset = { code -> facts.aborted(stream.id, AbortKind.Reset, Doer.Peer, code, AbortWhy.PeerAsked) },
                error = {},
            )
        }
        return step
    }

    /** Sets how quiche schedules [stream]'s sends against the connection's other streams; the answer is quiche's, 0 or an error code. */
    fun prioritize(
        stream: QuicStreamId,
        priority: StreamPriority,
    ): Int =
        q.api.connStreamPriority(
            q.handle,
            stream,
            priority.urgency.level,
            when (priority.interleaving) {
                is Interleaving.Incremental -> true
                is Interleaving.WholeFirst -> false
            },
        )

    fun shutdown(
        stream: QuicStreamId,
        side: ShutdownSide,
        code: Long,
        why: AbortWhy,
    ): Int {
        output++
        facts.aborted(
            stream.id,
            when (side) {
                ShutdownSide.Read -> AbortKind.Stop
                ShutdownSide.Write -> AbortKind.Reset
            },
            Doer.Us,
            QuicAppErrorCode(code),
            why,
        )
        return q.api.connStreamShutdown(
            q.handle,
            stream,
            when (side) {
                ShutdownSide.Read -> 0
                ShutdownSide.Write -> 1
            },
            code,
        )
    }
}

/**
 * Hands quiche stream data: what accepting it is. Held only by a [StreamTable] before its connection's close point. A
 * client's sends before its server settled 0-RTT are also handed to [copy]; after a rejected 0-RTT the kept sends are
 * replayed ([replay]) ahead of anything its callers send on the same streams.
 */
@Confined
internal class StreamSend(
    private val q: QuicheConnRef,
    private val io: StreamIo,
    private var copy: EarlyCopy,
) {
    private val early = EarlyReplay()
    private val raw: (Long, Long, Int, WriteEnd) -> StreamSendStep = { stream, address, length, end ->
        handed(QuicStreamId(stream), address, length, end)
    }

    /**
     * Sends on [stream], allocating nothing. quiche answers Done both when it can take nothing now and when it already
     * let the stream go: a stream our side has not ended is let go only once the peer stopped it, so that answer is
     * [STOPPED]. A stream still replaying takes nothing but a FIN alone, which follows the replay.
     */
    fun send(
        stream: QuicStreamId,
        address: Long,
        length: Int,
        end: WriteEnd,
    ): StreamSendStep {
        if (early.holds(stream.id)) {
            if (length > 0 || end == WriteEnd.More) return FULL
            early.finAfter(stream.id)
            return StreamSendStep.taken(0)
        }
        val sent = handed(stream, address, length, end)
        when (val to = copy) {
            is EarlyCopy.Off -> Unit
            is EarlyCopy.To ->
                sent.fold(
                    took = { took ->
                        if (took > 0 ||
                            length == 0
                        ) {
                            to.keep(stream.id, address, took, if (took == length) end else WriteEnd.More)
                        }
                    },
                    full = {},
                    refused = { _, _ -> },
                )
        }
        return sent
    }

    /** The server settled 0-RTT: nothing more is copied. */
    fun stopCopying() {
        copy = EarlyCopy.Off
    }

    /**
     * Replays [pieces], in order, ahead of later sends on their streams, from [start]; [done] runs once quiche took all
     * of them.
     */
    fun replay(
        pieces: List<Replayed>,
        done: Runnable,
        start: ReplayStart,
    ) = early.start(pieces, done, start, raw)

    /** A replay held for the server's check goes now. */
    fun releaseReplay() = early.release(raw)

    /** [stream] can take bytes: what it still has to replay goes first. */
    fun resume(stream: QuicStreamId): Replaying = early.resume(stream.id, raw)

    /** Whether a replay has bytes quiche did not take yet. */
    fun replaying(): Replaying = early.now()

    /** Past the close point nothing more is replayed: what is left goes into [book]. */
    fun dropReplay(book: SendBook) = early.drop(book)

    private fun handed(
        stream: QuicStreamId,
        address: Long,
        length: Int,
        end: WriteEnd,
    ): StreamSendStep {
        val sent = q.api.connStreamSendStep(q.handle, stream, address, length, end == WriteEnd.Finish)
        io.actions.streamWrite(
            stream.id,
            length,
            sent.fold(took = { it }, full = { StreamSendStep.QUICHE_ERR_DONE_CODE }, refused = {
                code,
                _,
                ->
                code
            }),
            end.ordinal,
        )
        return sent.fold(
            took = { took ->
                if (took > 0 || end == WriteEnd.Finish) {
                    io.counted()
                    io.facts.written(stream.id, length, took, end == WriteEnd.Finish && took == length)
                }
                sent
            },
            full = {
                when (io.capacity(stream)) {
                    QUICHE_ERR_STREAM_STOPPED.toLong(), QUICHE_ERR_INVALID_STREAM_STATE.toLong() -> STOPPED
                    else -> sent
                }
            },
            refused = { _, _ -> sent },
        )
    }

    private companion object {
        /** A send refused because the peer stopped the stream; quiche no longer says with which code. */
        val STOPPED = StreamSendStep.stopped(QuicAppErrorCode(0L))

        /** quiche can take nothing now. */
        val FULL = StreamSendStep.of(StreamSendStep.QUICHE_ERR_DONE_CODE) { QuicAppErrorCode(0L) }
    }
}

/** quiche's raw answer: the bytes it took, or a negative quiche error code. */
internal fun StreamSendStep.code(): Int = fold(took = { it }, full = { QUICHE_ERR_DONE }, refused = { code, _ -> code })

/** The peer's application error code of a refused send; 0 when the peer sent none. */
internal fun StreamSendStep.peer(): QuicAppErrorCode = fold(took = { NO_PEER_CODE }, full = { NO_PEER_CODE }, refused = { _, peer -> peer })

private val NO_PEER_CODE = QuicAppErrorCode(0L)
