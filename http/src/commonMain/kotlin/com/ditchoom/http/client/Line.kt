@file:OptIn(com.ditchoom.sansio.InternalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Status
import com.ditchoom.http.UploadTap
import com.ditchoom.http.h1.Begun
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.io.letGo
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.LinkMoves
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.asEnd
import kotlin.coroutines.resume

/**
 * A connection's one way to the calls it carries: its session's operation, and its machine's response events and request
 * content. It belongs to the connection, not to a call, and holds the attempt it serves as a [Reception] and a [Turn],
 * from the place the attempt took to its end. What the connection says after that has no attempt to reach.
 */
internal class Line(
    private val conn: Conn,
    private val pool: Pool,
) : Op(),
    Placement,
    ResponseEvents<ReceivedResponse>,
    MessageContent,
    LinkMoves {
    // The attempt that has the connection's place: written by the lease's holder, before it reserves and submits.
    private var placed: Receiver = Receiver.Nobody
    private var placedTurn = Turn(0)
    private var placedLease = 0L
    private var placedSeq = Seq(0)

    // The attempt in exchange, from its run to its response's end. Lane only.
    private var serving: Receiver = Receiver.Nobody
    private var servingTurn = Turn(0)
    private var servingLease = 0L
    private var servingSeq = Seq(0)
    private val tap = UploadTap(conn.session, conn.hiding)

    // Lane only: how far the link was when it was last heard of, and whether the exchange's content was taken to its end.
    private var takenBefore = 0L
    private var sending: Sending = Sending.Idle

    /** Whether the pool's end cut the attempt this connection last served before any response head came (read after its pump ended). */
    fun owes(): Boolean = placed.let { it is Reception && it.owes }

    /** What [owes] says is owed. Only when [owes]. */
    fun owedRequest(): RequestUnfinished = (placed as Reception).owedRequest()

    /** The end that cut what [owes] says is owed. Only when [owes]. */
    fun endOfOwed(): End = (placed as Reception).end.asEnd()

    /** Takes the place for [reception]'s [turn] under [lease], the connection lent: false when the session has ended. */
    fun place(
        reception: Reception,
        turn: Turn,
        lease: Long,
    ): Boolean {
        placed = reception
        placedTurn = turn
        placedLease = lease
        return conn.session.reserve(this, full = { false }, ended = { false }) { seq ->
            placedSeq = seq
            reception.placed(this, seq)
            true
        }
    }

    override fun outlived() = conn.outlived()

    override fun submit(seq: Seq) = conn.session.submit(seq).let { }

    /** A caller that leaves ends its connection with it, a dial it started too (as OkHttp and curl do): nobody else waits for that one. */
    override fun left(
        seq: Seq,
        lease: Long,
    ) {
        conn.session.abandon(seq).let { }
        pool.retire(conn, lease).let { }
    }

    override fun cut(lease: Long) = pool.retire(conn, lease).let { }

    override fun letGo(lent: ReadBuffer) = conn.session.letGo(lent)

    override fun contentReady() = conn.session.laneWake.wake()

    override fun serversTime(now: Long): Long = conn.room.serversTime(now)

    override fun givesRoom(): Boolean = conn.room.isGiven()

    // ── Op ───────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Says what the attempt that has the place asks, as a recording keeps it: the request, so a replay sends it again. */
    override fun save(into: CallBuilder) {
        val r = placed
        if (r is Reception) HttpCalls.describe(into, Http1Protocol.SEND, r.head, r.hasContent, conn.hiding)
    }

    override fun run(now: Nanos) {
        val r = placed
        if (r !is Reception) return
        serving = r
        servingTurn = placedTurn
        servingLease = placedLease
        servingSeq = placedSeq
        sending = if (r.hasContent) Sending.Content else Sending.Idle
        r.started(servingTurn)
        val begun = conn.machine.send(r.head, if (r.hasContent) this else MessageContent.None, this)
        if (begun == Begun.Started) return
        // The connection is closing: nothing of this request was written.
        serving = Receiver.Nobody
        r.settle(servingTurn, Reception.O_NOT_PROCESSED, End.WeFinished)
        val caller = r.finish(servingTurn)
        conn.session.settle(servingSeq, DONE).let { }
        pool.retire(conn, servingLease).let { }
        caller.resume(Unit)
    }

    /**
     * The place is over, however it ended. An attempt its caller left while no link had run it is told nothing more ([left] abandoned
     * it, and no machine ever had it), so nothing else gives back what it held: it goes back here. One the machine ended, or whose
     * caller stayed, was handed over already and is left as it is: the hand-over's one compare-and-set decides who releases.
     */
    override fun released() {
        val r = placed
        if (r is Reception) r.placeOver(placedTurn)
    }

    /** Nothing: whoever settles the place resumes the caller, once the connection is back in the pool or retired. */
    override fun settled(outcome: OpResult) = Unit

    /** The session ended and the place was still held: its request was never sent, or its machine never ended it. */
    override fun ended(end: Failure) {
        val r = placed
        if (r !is Reception) return
        val sent = serving === r
        serving = Receiver.Nobody
        r.cutByEnd(placedTurn, sent && conn.machine.requestHeadSent(), if (sent) conn.machine.requestContentSent() else 0L)
        if (sent && conn.machine.responseBegan()) r.heardSomething(placedTurn)
        r.settle(placedTurn, if (sent) Reception.O_ENDED else Reception.O_NOT_PROCESSED, end)
        val begun = r.begun
        r.finish(placedTurn).resume(Unit)
        r.endDelivery(begun, end.asEnd())
    }

    // ── what the link moves: all of it is this exchange's, since the connection carries one at a time ────────────────────

    override fun arrived() {
        val r = serving
        if (r is Reception) r.moved(servingTurn)
    }

    override fun left(
        written: Long,
        taken: Long,
    ) {
        val r = serving
        val moved = taken > takenBefore
        takenBefore = taken
        if (r !is Reception) return
        if (moved) r.moved(servingTurn)
        if (sending === Sending.Ended && taken == written) {
            sending = Sending.Idle
            r.requestLeft(servingTurn)
        }
    }

    // ── the exchange ─────────────────────────────────────────────────────────────────────────────────────────────

    override fun head(response: ReceivedResponse) {
        val r = serving
        if (r is Reception) r.head(servingTurn, response) else pool.refuseLate()
    }

    override fun piece(content: ByteSegments) {
        val r = serving
        if (r is Reception) return r.piece(servingTurn, content)
        pool.refuseLate()
        content.close()
    }

    override fun writeTo(out: ContentOutlet) {
        val r = serving
        // While the session records, what the connection takes of the content is kept; otherwise the outlet is the connection's own.
        if (r !is Reception) return pool.refuseLate()
        r.writeContent(servingTurn, tap.over(out, servingSeq))
        if (sending === Sending.Content) sending = r.sending()
    }

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        val r = serving
        if (r !is Reception) return pool.refuseLate()
        serving = Receiver.Nobody
        val turn = servingTurn
        val lease = servingLease
        val complete = end == End.PeerFinished && r.status != 0
        if (!complete) r.cutByEnd(turn, conn.machine.requestHeadSent(), conn.machine.requestContentSent())
        if (!complete && conn.machine.responseBegan()) r.heardSomething(turn)
        r.trailers(turn, trailers)
        r.settle(turn, if (complete) Reception.O_ANSWERED else Reception.O_ENDED, end)
        // 421: the server does not serve this origin here, whatever is asked next.
        val isWelcome = r.status != Status.MisdirectedRequest.code
        val reusable = complete && isWelcome && r.tooLarge == 0 && conn.machine.readiness() == Begun.Started
        val keep = r.keepAlive
        val begun = r.begun
        pool.pause(Pool.BEFORE_SETTLE)
        val caller = r.finish(turn)
        // Free the place first, so the connection is lent only once it can take the next exchange.
        conn.session.settle(servingSeq, DONE).let { }
        // Then the pool, and the caller last: its next call finds this connection idle.
        pool.giveBack(conn, lease, reusable, keep, caller)
        r.endDelivery(begun, end)
    }

    override fun toString(): String = "Line($conn)"

    private companion object {
        val DONE = OpResult(0)
    }
}
