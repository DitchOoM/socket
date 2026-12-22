package com.ditchoom.quic.quiche.tape

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** The numbers of the calls on the io and the clock, after the api's. */
internal object TapeIoOp {
    const val BASE = 200
    const val SEND = BASE
    const val RECEIVE = BASE + 1
    const val RECEIVE_SECOND = BASE + 2
    const val PLACED = BASE + 3
    const val PROBE = BASE + 4
    const val OPEN_BESIDE = BASE + 5
    const val SETTLE_BESIDE = BASE + 6
    const val PROMOTE = BASE + 7
    const val CLOSE_SECOND = BASE + 8
    const val CLOSE = BASE + 9
    const val CLOCK_NOW = BASE + 10

    /** A choice of what runs next, made by an order the test named (`SimTurns`): of how many, and which. */
    const val TURN = BASE + 11

    val NAMES =
        mapOf(
            SEND to "io.send",
            RECEIVE to "io.receive",
            RECEIVE_SECOND to "io.receiveSecond",
            PLACED to "io.placed",
            PROBE to "io.probe",
            OPEN_BESIDE to "io.openBeside",
            SETTLE_BESIDE to "io.settleBeside",
            PROMOTE to "io.promote",
            CLOSE_SECOND to "io.closeSecond",
            CLOSE to "io.close",
            CLOCK_NOW to "clock.now",
            TURN to "turn",
        )

    /** What each call's words are called, for the dump and for the words of a difference. */
    val SLOTS =
        mapOf(
            SEND to "pending:1",
            OPEN_BESIDE to "ticket:1",
            CLOCK_NOW to "",
            TURN to "of:1",
        )

    val ANSWERS =
        mapOf(
            SEND to "SendBatchResult",
            RECEIVE to "ReceiveBatchResult+count",
            RECEIVE_SECOND to "ReceiveBatchResult+count",
            PROBE to "SocketProbe",
            OPEN_BESIDE to "Beside",
            SETTLE_BESIDE to "Beside",
            CLOCK_NOW to "Nanos",
            TURN to "Int",
        )
}

/** What a tape's wrappers call to tell one call of the io or the clock: a [Tape] records it, a replay's checker compares it. */
internal interface CallSink {
    fun open(op: Int)

    fun arg(v: Long)

    fun segment(
        kind: Int,
        param: Int,
        addr: Long,
        len: Int,
        limit: Int = Int.MAX_VALUE,
    )

    fun answer(v: Long)

    fun close(threw: Boolean)
}

/** [io] told to [sink]: each call and its answer, as the tape of the core's calls holds them. */
internal class TapedDatagramIo(
    private val io: DatagramBatchIo,
    private val sink: CallSink,
) : DatagramBatchIo {
    override val capability: BatchCapability get() = io.capability

    override fun send(batch: SendBatch): SendBatchResult {
        sink.open(TapeIoOp.SEND)
        sink.arg(batch.pending.toLong())
        if (batch.pending > 0) {
            sink.segment(SegmentKind.HEAD, 0, batch.storage.address + batch.offsetOf(0), batch.lengthOf(0), DATAGRAM_HEAD_BYTES)
        }
        var threw = true
        try {
            val r = io.send(batch)
            sink.answer(
                when (r) {
                    is SendBatchResult.AllTaken -> 0L
                    is SendBatchResult.Partial -> 1L + r.taken
                },
            )
            threw = false
            return r
        } finally {
            sink.close(threw)
        }
    }

    override fun receive(into: ReceiveBatch): ReceiveBatchResult = received(TapeIoOp.RECEIVE, into) { io.receive(into) }

    override fun receiveSecond(into: ReceiveBatch): ReceiveBatchResult = received(TapeIoOp.RECEIVE_SECOND, into) { io.receiveSecond(into) }

    private inline fun received(
        op: Int,
        into: ReceiveBatch,
        read: () -> ReceiveBatchResult,
    ): ReceiveBatchResult {
        sink.open(op)
        var threw = true
        try {
            val r = read()
            sink.answer(
                when (r) {
                    is ReceiveBatchResult.Got -> 0L
                    is ReceiveBatchResult.GotWithBacklog -> 1L
                    is ReceiveBatchResult.GotLast -> 2L
                    is ReceiveBatchResult.Nothing -> 3L
                    is ReceiveBatchResult.Failed -> 4L
                },
            )
            sink.answer(into.count.toLong())
            threw = false
            return r
        } finally {
            sink.close(threw)
        }
    }

    override fun placed() {
        sink.open(TapeIoOp.PLACED)
        try {
            io.placed()
        } finally {
            sink.close(false)
        }
    }

    override fun probe(): SocketProbe {
        sink.open(TapeIoOp.PROBE)
        try {
            val r = io.probe()
            sink.answer(r.ordinal.toLong())
            return r
        } finally {
            sink.close(false)
        }
    }

    override fun openBeside(
        bind: PathKey,
        ticket: SocketTicket,
        pin: SocketPin,
    ): Beside {
        sink.open(TapeIoOp.OPEN_BESIDE)
        sink.arg(ticket.value.toLong())
        try {
            val r = io.openBeside(bind, ticket, pin)
            sink.answer(besideCode(r))
            return r
        } finally {
            sink.close(false)
        }
    }

    override fun settleBeside(): Beside {
        sink.open(TapeIoOp.SETTLE_BESIDE)
        try {
            val r = io.settleBeside()
            sink.answer(besideCode(r))
            return r
        } finally {
            sink.close(false)
        }
    }

    override fun promote() {
        sink.open(TapeIoOp.PROMOTE)
        try {
            io.promote()
        } finally {
            sink.close(false)
        }
    }

    override fun closeSecond() {
        sink.open(TapeIoOp.CLOSE_SECOND)
        try {
            io.closeSecond()
        } finally {
            sink.close(false)
        }
    }

    override fun close(): SocketClosed {
        sink.open(TapeIoOp.CLOSE)
        try {
            return io.close()
        } finally {
            sink.close(false)
        }
    }

    private fun besideCode(r: Beside): Long =
        when (r) {
            is Beside.Opened -> 1L
            is Beside.Refused -> 2L
            Beside.Arriving -> 3L
            Beside.Unsupported -> 4L
            Beside.Unpinnable -> 5L
        }
}
