package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuichePathEventType
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.conn.PromotionIds.MOST_PASSES
import com.ditchoom.socket.quic.core.conn.PromotionIds.OTHER
import com.ditchoom.socket.quic.core.conn.PromotionIds.SPARE_IDS
import com.ditchoom.socket.quic.core.conn.PromotionIds.START
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.path.MoveWanted
import com.ditchoom.socket.quic.core.path.SocketAsk
import com.ditchoom.socket.quic.core.testing.ConnRig
import com.ditchoom.socket.quic.core.testing.FakeIo
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import com.ditchoom.socket.quic.core.udp.SocketTicket
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A client that a stub peer hands spare ids, whose new path validates when told ([validates]), and a sink of its
 * socket asks that records them and answers none.
 */
internal class PromotionFixture {
    val stub = StubQuicheApi().apply { availableDcids = SPARE_IDS }
    val events = ArrayDeque<QuichePathEventType>()
    val api = EventsOnEveryAddress(stub, events)
    val asks = ArrayList<SocketAsk>()
    val io = TicketsSent()
    val rig = ConnRig(api, io = io, ask = { asks += it })
    var now = START
    val migrations get() = api.migrations

    init {
        rig.pass(now)
    }

    /**
     * The move is wanted, the loop opens its socket, quiche probes the path from there and migrates once it
     * validates; answers the new socket's ticket.
     */
    fun migrate(): SocketTicket {
        work(MoveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED)))
        val ticket = asks.filterIsInstance<SocketAsk.OpenBeside>().single().ticket
        work(MovedWork(MoveTo(OTHER, RttPrior.CONFIGURED, ticket)))
        assertEquals(1, stub.probedSockAddrs.size, "precondition: the new path was probed")
        events.addLast(QuichePathEventType.Validated)
        work(TakeATurn())
        assertEquals(1, migrations, "precondition: quiche migrated to the validated path")
        return ticket
    }

    fun opens(): Int = asks.count { it is SocketAsk.OpenBeside }

    /** The application closes the connection: quiche holds the close. */
    fun close() =
        work(
            object : ConnWork() {
                override fun run(inside: Inside) = inside.close(QuicError.NoError)

                override fun gone(end: ConnEnd) = Unit
            },
        )

    /**
     * Passes the rig at each time it asks to be woken, for [span]. A connection that asks to be woken again at once,
     * pass after pass, spins its loop: that fails here within [MOST_PASSES], never as a hung run.
     */
    fun runFor(span: Duration) {
        val end = now + span.inWholeNanoseconds
        var passes = 0
        while (true) {
            work(TakeATurn())
            val due = rig.pass(now).fold({ Long.MAX_VALUE }, { it })
            if (due > end) break
            if (++passes > MOST_PASSES) throw AssertionError("the connection asked for $passes wakes in $span, the last at once")
            now = maxOf(due, now + 1)
        }
        now = end
    }

    /** The bytes this thread allocated over [turns] turns of the connection, each its own pass. */
    fun allocatedBy(turns: Int): Long {
        val turn = TakeATurn()
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val before = threads.currentThreadAllocatedBytes
        repeat(turns) { work(turn) }
        return threads.currentThreadAllocatedBytes - before
    }

    fun work(work: ConnWork) {
        rig.conn.submit(work)
        rig.pass(++now)
    }
}

/** Work that does nothing: the connection takes a turn. */
internal class TakeATurn : ConnWork() {
    override fun run(inside: Inside) = Unit

    override fun gone(end: ConnEnd) = Unit
}

/** A socket that records which socket the connection named for each datagram it sent. */
internal class TicketsSent : DatagramBatchIo by FakeIo() {
    val tickets = ArrayList<SocketTicket>()

    override fun send(batch: SendBatch): SendBatchResult {
        for (n in 0 until batch.pending) tickets += batch.socketOf(n)
        return SendBatchResult.AllTaken
    }
}

internal object PromotionIds {
    const val SPARE_IDS = 4L
    const val OTHER_ID = 7L
    const val DATAGRAM = 100

    /** The sockaddr the rig's connect names for the path it opens: none, as the stub decodes none. */
    const val CONNECT_SOCKADDR = 0L
    const val MOST_PASSES = 1_000
    const val TURNS = 200

    /** Rounds of [TURNS] turns an allocation window is measured in; a once-per-method allocation falls in one of them. */
    const val ROUNDS = 8
    val PAST_DARK = 10.seconds
    const val START = 1_000_000_000L

    /** The destination id the connection was opened on, and the one the stub's first probe links to the new path. */
    const val ORIGINAL_ID = 0L
    const val NEW_ID = 1L

    /** A quiche error a refused migration reports. */
    const val INVALID_STATE = -6
    val OTHER = PathKey(4, 0, 0L, 0x7F000002L)
    val ELSEWHERE = PathKey(4, 0, 0L, 0x7F000003L)
    val THIRD = PathKey(4, 0, 0L, 0x7F000004L)
}
