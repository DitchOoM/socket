package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Pushed
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Ending
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.LifeStep
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.life.ServerProof
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.life.endOf
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.path.PathOutcome
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.CarryingRoom
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.Runnable

/**
 * The order of one serve, and the connection-tier containment site: an exception thrown by work or by a step ends this
 * connection and no other; an `Error` is not contained. Holds no state: it asks each component and passes the answers on.
 */
internal class Turn(
    private val c: ConnParts,
    clock: LoopClock,
    port: LoopPort<LoopWork, ConnEnd>,
) {
    private val inside = Inside(c, clock, port, this)
    private val runWork: (ConnWork) -> Unit = { runOne(it) }
    private val paths: Paths = c.slots.paths

    fun push(work: ConnWork): Pushed<ConnEnd> = c.inbox.push(work)

    /** Makes the connection's deadline with [fire], before it is ever armed. */
    fun makeTimer(fire: Runnable) = c.timer.make(fire)

    fun requestRelease(then: Runnable) = c.release.request(then)

    /** Any thread: what the connection's writes were told is taken. */
    fun book(): SendBook = c.streams.book

    /** Any thread: whether the peer may send. */
    fun room(): ReceiveRoom = c.room

    /** Any thread: the connection's life as published. */
    fun life(): Life = c.life.view()

    /** Any thread: what is known of who the peer is. */
    fun proof(): ServerProof = c.life.proof

    fun releaseAsked(): ReleaseAsk = c.release.asked()

    /**
     * Inside: runs queued work, serves the connection and writes its output into [out]; while datagrams wait for [room] on the carrying socket only what
     * leaves from others, into [beside]. An `Error` propagates.
     */
    fun serve(
        now: Nanos,
        out: SendBatch,
        beside: SendBatch,
        room: CarryingRoom,
        fire: Runnable,
    ): Collected = traced(TraceSection.ConnWork) { serveInside(now, out, beside, room, fire) }

    private fun serveInside(
        now: Nanos,
        out: SendBatch,
        beside: SendBatch,
        room: CarryingRoom,
        fire: Runnable,
    ): Collected {
        try {
            c.endOwed { finish(now, it) }
            c.inbox.drain(runWork)
            when (c.life.view()) {
                is Life.Open -> Unit
                is Life.Over -> return over(now, out, fire)
            }
            val collected = step(now, out, beside, room)
            when (c.life.view()) {
                is Life.Open -> c.served(now, paths, collected, fire)
                is Life.Over -> return over(now, out, fire)
            }
            c.flight.toTrace()
            return collected
        } catch (failure: Exception) {
            fail(now, failure)
            return over(now, out, fire)
        }
    }

    /** [serve], for a caller's thread: a thrown object it cannot contain ends the connection and is reported here. */
    fun serveAsCaller(
        now: Nanos,
        out: SendBatch,
        room: CarryingRoom,
        fire: Runnable,
    ): Collected =
        try {
            serve(now, out, out, room, fire)
        } catch (thrown: Throwable) {
            abandon(now, thrown)
            Collected.Abandoned
        }

    /** Inside, as the loop, with nothing to send: runs the queued work only. */
    fun drain() {
        c.endOwed { finish(inside.now(), it) }
        c.inbox.drain(runWork)
    }

    /** Inside, as a caller with no lane: runs the queued work only; the loop writes what it leaves. */
    fun drainAsCaller(now: Nanos): Collected =
        try {
            c.inbox.drain(runWork)
            Collected.Everything
        } catch (thrown: Throwable) {
            abandon(now, thrown)
            Collected.Abandoned
        }

    /** Inside: quiche reads a datagram at [bytes]' start from [from] on socket [on]; one after the end is counted. */
    fun receive(
        bytes: NativeBytes,
        length: Int,
        from: PeerKey,
        now: Nanos,
        on: SocketTicket,
    ) {
        if (c.life.view() is Life.Over) {
            c.flight.datagramIn(now, bytes, 0, length)
            return c.life.linger.late(length)
        }
        traced(TraceSection.ConnReceive) {
            try {
                c.feed(bytes, length, from, now, on)
                c.heard(now)
                c.slots.keepAlive.touched(now)
                c.slots.datagrams.received(now)
                c.settleEarly(now).ifRefused { finish(now, it) }
            } catch (failure: Exception) {
                fail(now, failure)
            }
        }
    }

    /** The loop's way in for datagrams: whether one goes to quiche now or is copied into work, and the copy. */
    fun ingress(): Ingress = c.ingress

    /** Inside, at [now]: the deadline fell due (unconfirmed, the handshake counts PTO expiries); a replay uses [now]. */
    fun expire(now: Nanos) = if (c.life.view() is Life.Open) c.expired(now, paths) else Unit

    /** Inside: [event] happened to the connection's paths at [now]; one that no path outlives ends it. */
    fun path(
        now: Nanos,
        event: PathEvent,
    ) = when (val outcome = c.on(now, event)) {
        is PathOutcome.GoesOn -> Unit
        is PathOutcome.Ends -> finish(now, outcome.end)
    }

    /** Inside: a client's first flight, held for 0-RTT, may leave. */
    fun releaseFirstFlight() = c.releaseFirstFlight()

    /** Inside: the ids the loop routed to this server connection go to quiche. */
    fun issue(spare: List<SpareId>) = c.slots.paths.issue(spare)

    /** Any thread: how many new ids the loop should route to this connection, taken once. */
    fun idsWanted(): Int = c.slots.paths.idsWanted()

    /** Any thread: the ids this connection's peer retired, taken once. */
    fun idsRetired(): List<RetiredId> = c.slots.paths.idsRetired()

    /** Any thread: the connection's datagrams, for the queue a caller offers sends to. */
    fun datagrams(): Datagrams = c.slots.datagrams

    /** Once the loop is quiet: where the connection's close stands at [now]. */
    fun lingerView(now: Nanos) = LingerView(now, c.life.view(), c.life.linger.wire(), c.timer.armed(now))

    fun flight(): ConnFlight = c.flight

    fun role(): QuicRole = c.role

    /** Inside: whether a client's path is silent. */
    fun silent(): Boolean = c.silent()

    /** Inside: the connection ends with [end], once ([ending], then [ended]); what quiche held for reads goes with it. */
    fun finish(
        now: Nanos,
        end: ConnEnd,
    ) {
        val first =
            when (val ending = c.ending(now, end)) {
                is Ending.First -> ending
                is Ending.Already -> return
            }
        EndDelivery(c, end, first.outcome, now).around {
            try {
                c.heldAtEnd(HoldAtEnd.ReadOut, now)
            } catch (again: Exception) {
                c.heldAtEnd(HoldAtEnd.LiveOnly, now)
            }
        }
    }

    /**
     * Inside for good, nobody else can enter: what a caller left at its bound, an end among it, runs first, a linger still running is
     * cut, and quiche's memory is freed whatever those threw.
     */
    fun free(now: Nanos) =
        try {
            try {
                drain()
            } finally {
                finish(now, ConnEnd.Released)
                c.life.settle()
            }
        } finally {
            c.release.free(paths)
        }

    /** Serves an open connection: the handshake, quiche's own close, a flush that is over, paths, and output. */
    private fun step(
        now: Nanos,
        out: SendBatch,
        beside: SendBatch,
        found: CarryingRoom,
    ): Collected {
        when (val served = c.handshakeStep(now, paths)) {
            is HandshakeServe.Open -> Unit
            is HandshakeServe.Over -> {
                val end = c.handshakeEnd(served, now, paths)
                c.closeHandshake(end, now)
                if (c.writeClose(now, out, paths) === CloseSent.Yes) return Collected.CloseOut
                finish(now, end)
                return Collected.Everything
            }
        }
        when (val quiche = c.life.observe()) {
            LifeStep.Open -> Unit
            LifeStep.Draining, LifeStep.Closed -> {
                finish(now, c.quicheEnded(now, quiche))
                return Collected.Everything
            }
        }
        when (val paths = c.on(now, PathEvent.Served)) {
            is PathOutcome.GoesOn -> Unit
            is PathOutcome.Ends -> {
                finish(now, paths.end)
                return Collected.Everything
            }
        }
        if (c.firstFlight() === FlightGate.Held) return Collected.Everything
        c.room.look(now)
        if (!c.slots.waitsForAcks.isEmpty()) c.slots.waitsForAcks.due(now, c.streams)
        val room = c.roomToWrite(found)
        if (room != CarryingRoom.Open && c.overtaken()) return Collected.Overtaken
        c.ackStep(now).let { if (it !== AckStep.Write) return it.collected(room) }
        val wrote = c.writeInto(out, beside, room)
        c.wrote(now)
        if (c.flushStep(now, out, paths) === LifeStep.Closed) {
            finish(now, c.quicheEnded(now, LifeStep.Closed))
            return Collected.Everything
        }
        val close = if (c.life.linger.sending()) c.keepClose(now, out) else CloseSent.No
        // A clock mismatch or a refused datagram is our own failure: the peer is told with INTERNAL_ERROR, as for any processing failure.
        wrote.ends(c.egress, ours = { fail(now, it) }, refused = { finish(now, c.closeRefused(now)) })
        return if (close === CloseSent.Yes) Collected.CloseOut else c.leftBy(wrote, found, room)
    }

    /** [over], where quiche may fail again while the connection is already ending: then nothing more goes out. */
    private fun over(
        now: Nanos,
        out: SendBatch,
        fire: Runnable,
    ): Collected =
        try {
            c.over(now, out, paths, fire)
        } catch (late: Exception) {
            c.overFailed()
            Collected.Everything
        }

    private fun runOne(work: ConnWork) {
        when (val life = c.life.view()) {
            is Life.Over -> work.gone(endOf(life))
            is Life.Open ->
                try {
                    work.run(inside)
                } catch (failure: Exception) {
                    fail(inside.now(), failure)
                }
        }
    }

    /** Ends the connection because processing it threw [failure]; closes it on the wire where quiche still lets us. */
    internal fun fail(
        now: Nanos,
        failure: Throwable,
    ) {
        if (c.life.view() is Life.Over) return
        val end = ConnEnd.ProcessingFailed(Thrown(failure))
        try {
            c.close(CloseChoice.Immediate(QuicError.ProcessingFailed), end, now)
        } catch (late: Exception) {
            failure.addSuppressed(late)
        }
        finish(now, end)
    }
}
