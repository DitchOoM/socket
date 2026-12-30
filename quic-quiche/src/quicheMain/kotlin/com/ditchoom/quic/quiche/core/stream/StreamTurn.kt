package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.core.life.ConnEnd

/**
 * One stream's user inside its connection. It is told what may be done and does it itself, through its [StreamTurn], then
 * or in a later step of the connection: nothing is pushed, no buffer is held for it, and it is never called on two
 * threads at once. What it leaves stays with quiche, so the stream's window stays shut. A call never opens, closes or
 * ends the connection.
 */
internal interface StreamSink {
    /** [StreamBytes.take] has bytes, the peer's end or its reset. Told again in every turn that finds some left. */
    fun readable()

    /** [StreamTurn.give] takes bytes again, after one that took fewer than it was offered. Told once for each such give. */
    fun room()

    /** The peer asked for no more, with [code]: our side is over. Told when no give is there to answer it. */
    fun stopped(code: QuicAppErrorCode)

    /**
     * The connection ended with [end], told last. What quiche held for the stream was read out first, and is had from the
     * connection's end instead of from a [StreamTurn].
     */
    fun ended(end: ConnEnd)
}

/**
 * Where a reader takes a stream's bytes: a [StreamTurn] while the connection lives, or what its end kept of the stream.
 * The one way to read: the caller says where the bytes go, and has them, or why there are none, when the call returns.
 */
internal interface StreamBytes {
    /**
     * At most [room] bytes, written at [address]; they are gone from the stream, as quiche cannot show a byte twice. So a
     * reader that stops inside a frame keeps the part it has, in its own memory or in a [StreamRemainder][com.ditchoom.quic.quiche.core.edge.StreamRemainder].
     */
    fun take(
        address: Long,
        room: Int,
    ): StreamRecvStep
}

/** Whether quiche took bytes of a turn's. */
private enum class Gave { Nothing, Some }

/** Whether a give waits for room. */
private enum class GiveWait { No, Yes }

/** Who uses a stream from inside its connection. */
internal sealed interface StreamUser {
    /** Nobody: the stream is its callers', through the [Waiter]s they park. */
    data object Nobody : StreamUser
}

/**
 * What [sink] may do with its stream, inside the connection: made by [StreamTable.seat], over at [leave] or with the
 * connection. Only here does a stream give bytes, and no give exists after the connection's end.
 */
@Confined
internal class StreamTurn(
    private val table: StreamTable,
    val stream: QuicStreamId,
    val sink: StreamSink,
) : StreamBytes,
    StreamUser {
    private val reading = Reading()
    private val writing = Writing()
    private var give = GiveWait.No
    private var reads = Awaits.Nothing
    private var gave = Gave.Nothing

    /** The entry is the reader's from here until the peer's side ends or this [leave]s. */
    fun sit() {
        val entry = table.entry(stream)
        entry.usedBy(this)
        if (entry.received is Side.Open) entry.park(reading, reads)
    }

    /** The sink's reads wait for [awaits] from here: its reader stays the stream's whichever it is. */
    fun awaits(awaits: Awaits) {
        // The connection's end took every reader away.
        if (reads == awaits || table.state is Streams.Ended) return
        reads = awaits
        val entry = table.entryOf(stream)
        if (entry.reader === reading) entry.park(reading, awaits)
    }

    override fun take(
        address: Long,
        room: Int,
    ): StreamRecvStep {
        val step = table.io.recv(stream, address, room)
        step.fold(
            more = {},
            last = { receiveOver(Side.Finished) },
            nothingYet = {},
            gone = { receiveOver(Side.Refused) },
            reset = { code -> receiveOver(Side.Reset(code)) },
            error = { receiveOver(Side.Refused) },
        )
        return step
    }

    /**
     * Hands quiche [length] bytes at [address], and with [end] our FIN after the last of them. The memory is the caller's again
     * when this returns. [took] is told how many went, fewer than [length] when quiche had no more room; then, and for
     * [full], [StreamSink.room] says when to go on. [stopped] and [over] end our side for good.
     */
    inline fun <R> give(
        address: Long,
        length: Int,
        end: WriteEnd,
        took: (Int) -> R,
        full: () -> R,
        stopped: (QuicAppErrorCode) -> R,
        over: (ConnEnd) -> R,
    ): R =
        when (val sender = table.sender()) {
            is Sender.Refused -> over(sender.why.how())
            is Streams.Open -> {
                beforeGive()
                sender.send.send(stream, address, length, end).fold(
                    took = { taken ->
                        if (taken > 0) gaveSome()
                        if (taken < length) {
                            waitForRoom()
                        } else if (end == WriteEnd.Finish) {
                            sendOver(Side.Finished)
                        }
                        took(taken)
                    },
                    full = {
                        waitForRoom()
                        full()
                    },
                    // quiche says "stopped" for a peer's STOP_SENDING, and refuses a stream it let go for the same reason.
                    refused = { quiche, code ->
                        sendOver(if (quiche == QUICHE_ERR_STREAM_STOPPED) Side.Stopped else Side.Refused)
                        stopped(code)
                    },
                )
            }
        }

    /** Reads no more: what arrived is dropped, and the peer, unless its side ended, is told to stop with [code]. */
    fun stop(code: QuicAppErrorCode) {
        table.unpark(stream, reading)
        table.stopReading(stream, code)
    }

    /** Ends our side with a reset that carries [code]; an ended side stays as it ended. */
    fun reset(code: QuicAppErrorCode) {
        if (table.entryOf(stream).sent !is Side.Open) return
        table.resetSend(stream, code, AbortWhy.AppAsked)
        table.writerSettled(stream, writing)
    }

    /**
     * The peer asked for no more while no give was out to answer it. quiche says with which code when it is sent to once more,
     * or 0 once it let the stream go.
     */
    fun stoppedByPeer() {
        if (table.entryOf(stream).sent !is Side.Open) return
        val code =
            when (val sender = table.sender()) {
                is Sender.Refused -> QuicAppErrorCode(0L)
                is Streams.Open -> sender.send.send(stream, 0L, 0, WriteEnd.More).peer()
            }
        sendOver(Side.Stopped)
        sink.stopped(code)
    }

    /** The sink is done with the stream: it is told nothing more. Sides it left open stay open. */
    fun leave() {
        table.leave(this)
    }

    fun beforeGive() {
        if (gave == Gave.Some) table.mayGo(stream)
    }

    fun gaveSome() {
        gave = Gave.Some
    }

    fun waitForRoom() {
        give = GiveWait.Yes
        table.entry(stream).parkWriter(writing)
        table.wantWritable(stream)
    }

    private fun receiveOver(how: Side.Ended) {
        table.receiveEnded(stream, how)
        table.unpark(stream, reading)
    }

    fun sendOver(how: Side.Ended) {
        when (how) {
            is Side.Stopped -> table.stopped(stream)
            is Side.Finished, is Side.Reset, is Side.Refused, is Side.NotPart -> table.sendEnded(stream, how)
        }
        table.writerSettled(stream, writing)
    }

    /** The table's reader of the stream while the peer's side is open: it stays parked, so every turn that finds bytes tells the sink. */
    private inner class Reading : Waiter {
        override fun isOf(turn: StreamTurn): Boolean = turn === this@StreamTurn

        override fun retry(table: StreamTable): Retry {
            sink.readable()
            return when (reads) {
                Awaits.Reply -> Retry.Again
                Awaits.Nothing -> Retry.Held
            }
        }

        // The seat tells the sink once, whichever sides it had parked.
        override fun connectionEnded(end: ConnEnd) = Unit
    }

    /** The table's writer of the stream while a give waits for room. */
    private inner class Writing : Waiter {
        override fun isOf(turn: StreamTurn): Boolean = turn === this@StreamTurn

        override fun retry(table: StreamTable): Retry {
            give = GiveWait.No
            sink.room()
            // A sink that gave in this very call may wait again.
            return if (give == GiveWait.Yes) Retry.Again else Retry.Settled
        }

        override fun connectionEnded(end: ConnEnd) = Unit
    }
}

/** Why a send is refused, as the end it is refused with. */
private fun SendRefusal.how(): ConnEnd =
    when (this) {
        is SendRefusal.PastClose -> end
        is SendRefusal.Ended -> end
    }

/** Inside: [sink] is [stream]'s one user from here on, with the turn this answers. */
internal fun StreamTable.seat(
    stream: QuicStreamId,
    sink: StreamSink,
): StreamTurn = StreamTurn(this, stream, sink).also { it.sit() }
