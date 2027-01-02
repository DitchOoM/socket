package com.ditchoom.quic.quiche.tape

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.Besides
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReadRoom
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** The numbers of the calls on the io and the clock, after the api's. */
internal object TapeIoOp {
    const val BASE = 200
    const val SEND = BASE
    const val RECEIVE = BASE + 1
    const val SEND_BESIDES = BASE + 2
    const val PLACED = BASE + 3
    const val PROBE = BASE + 4
    const val OPEN = BASE + 5
    const val SETTLE = BASE + 6
    const val CARRY = BASE + 7
    const val CLOSE_ONE = BASE + 8
    const val CLOSE = BASE + 9
    const val CLOCK_NOW = BASE + 10

    /** A choice of what runs next, made by an order the test named (`SimTurns`): of how many, and which. */
    const val TURN = BASE + 11

    val NAMES =
        mapOf(
            SEND to "io.send",
            RECEIVE to "io.receive",
            SEND_BESIDES to "io.sendBesides",
            PLACED to "io.placed",
            PROBE to "io.probe",
            OPEN to "io.open",
            SETTLE to "io.settle",
            CARRY to "io.carry",
            CLOSE_ONE to "io.close(ticket)",
            CLOSE to "io.close",
            CLOCK_NOW to "clock.now",
            TURN to "turn",
        )

    /** What each call's words are called, for the dump and for the words of a difference. */
    val SLOTS =
        mapOf(
            SEND to "pending:1",
            RECEIVE to "ticket:1",
            SEND_BESIDES to "pending:1",
            OPEN to "ticket:1",
            SETTLE to "ticket:1",
            CARRY to "ticket:1",
            CLOSE_ONE to "ticket:1",
            CLOCK_NOW to "",
            TURN to "of:1",
        )

    val ANSWERS =
        mapOf(
            SEND to "BatchSent",
            RECEIVE to "ReceiveResult+count",
            SEND_BESIDES to "Besides",
            PROBE to "SocketProbe",
            OPEN to "Beside",
            SETTLE to "Beside",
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
    private val io: EndpointLinks,
    private val sink: CallSink,
) : EndpointLinks {
    override fun send(batch: SendBatch): BatchSent {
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
                    is BatchSent.All -> 0L
                    is BatchSent.UpTo -> 1L + r.taken
                    is BatchSent.Replaced -> 1L + r.taken
                },
            )
            threw = false
            return r
        } finally {
            sink.close(threw)
        }
    }

    override fun sendBesides(batch: SendBatch): Besides {
        sink.open(TapeIoOp.SEND_BESIDES)
        sink.arg(batch.pending.toLong())
        var threw = true
        try {
            val r = io.sendBesides(batch)
            r.fold(oneSocket = { sink.answer(0L) }, sentAllBut = { sink.answer(1L + it.value) })
            threw = false
            return r
        } finally {
            sink.close(threw)
        }
    }

    override fun receive(
        ticket: SocketTicket,
        into: ReceiveBatch,
    ): ReceiveResult {
        sink.open(TapeIoOp.RECEIVE)
        sink.arg(ticket.value.toLong())
        var threw = true
        try {
            val r = io.receive(ticket, into)
            sink.answer(
                when (r) {
                    is ReceiveResult.Got -> if (into.room() == ReadRoom.Used) 0L else 2L
                    is ReceiveResult.Backlog -> 1L
                    is ReceiveResult.Empty -> 3L
                    is ReceiveResult.Refused, is ReceiveResult.PeerRefused -> 4L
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
        told(TapeIoOp.PLACED)
        io.placed()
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

    override fun open(
        ticket: SocketTicket,
        bind: PeerKey,
        pin: SocketPin,
    ): Beside {
        sink.open(TapeIoOp.OPEN)
        sink.arg(ticket.value.toLong())
        try {
            val r = io.open(ticket, bind, pin)
            sink.answer(besideCode(r))
            return r
        } finally {
            sink.close(false)
        }
    }

    override fun settle(ticket: SocketTicket): Beside {
        sink.open(TapeIoOp.SETTLE)
        sink.arg(ticket.value.toLong())
        try {
            val r = io.settle(ticket)
            sink.answer(besideCode(r))
            return r
        } finally {
            sink.close(false)
        }
    }

    override fun carry(
        ticket: SocketTicket,
        left: LeftWrites,
    ) {
        told(TapeIoOp.CARRY, ticket)
        io.carry(ticket, left)
    }

    override fun close(ticket: SocketTicket) {
        told(TapeIoOp.CLOSE_ONE, ticket)
        io.close(ticket)
    }

    override fun close(): SocketClosed {
        sink.open(TapeIoOp.CLOSE)
        try {
            return io.close()
        } finally {
            sink.close(false)
        }
    }

    /** A call with no answer: its record ends before [io] does anything, so what a test's io asks quiche meanwhile has records of its own. */
    private fun told(op: Int) {
        sink.open(op)
        sink.close(false)
    }

    /** As [told], of the socket [ticket] names. */
    private fun told(
        op: Int,
        ticket: SocketTicket,
    ) {
        sink.open(op)
        sink.arg(ticket.value.toLong())
        sink.close(false)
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
