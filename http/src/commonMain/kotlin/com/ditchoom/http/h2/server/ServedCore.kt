@file:OptIn(
    com.ditchoom.sansio.InternalSansIoApi::class,
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.http.InternalHttpApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.http.BodySent
import com.ditchoom.http.Expectation
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.client.OwnerPlace
import com.ditchoom.http.client.pumpOf
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2ReceivedRequest
import com.ditchoom.http.h2.H2Requests
import com.ditchoom.http.h2.H2Server
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.pipe.PipeMemory
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Unread
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.handled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/** How often in one idle wait a connection is looked at whose client has not taken the end of its last answer. */
private const val IDLE_LOOKS = 4

private sealed interface Over {
    object No : Over

    class Yes(
        val failure: Failure,
    ) : Over
}

/** Whether the client stopped taking what is written to it. */
internal sealed interface SendStall {
    object None : SendStall

    class Seen(
        val how: SendStalled,
    ) : SendStall
}

/**
 * What one served HTTP/2 connection is, as its owner holds it: the transport it runs on, the session that pumps it, the handler it
 * calls for each request, and its place in the owner. Every end may come twice or at once (the owner's graceful end, then its immediate
 * one, then the link's own): the first to finish reports, a later one answers [OwnedEnd.Clean].
 *
 * It is also the [H2Requests] of its machine: each request the machine reads becomes a [ServerLane] and a handler running on the
 * workers, never on the connection's thread.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedCore(
    private val transport: Transport,
    val options: Http2ServerOptions,
    private val handler: suspend Http2ServerExchange.() -> com.ditchoom.http.Responded,
    override val onThrow: OnThrow,
    workers: CoroutineDispatcher,
) : Owned,
    H2Requests {
    override val at: Where.Link = LinkNames.next("h2s")
    val memory = transport.memory
    val pipes = PipeMemory(memory)
    val clock = transport.clock
    val watch: HttpWatch = HttpWatch.of(transport.watch(), at)
    val session = Session(ServedMachines(this), Limits.Default, Reconnect.Never)

    /** Set by [serveOn]'s caller side ([close]) and read by the lane: the connection says its goodbye. */
    val closing = AtomicBoolean(false)

    /** Set once the client took nothing for the whole of [Http2ServerOptions.writeWait], and read by the lane, which ends the connection. */
    val sendStall = AtomicReference<SendStall>(SendStall.None)

    /** What the lane saw unanswered when the link ended. */
    val unfinished = AtomicReference<List<RequestUnfinished>>(emptyList())

    private val work = CoroutineScope(SupervisorJob() + workers)
    private val active = AtomicInt(0)

    /** Since when the connection carries no exchange, in the nanoseconds of [clock]; read only while [active] is 0. */
    private val quietSince = AtomicLong(clock.now().raw)
    private val over = AtomicReference<Over>(Over.No)
    private val ended = CompletableDeferred<Failure>()
    private val placed = OwnerPlace()

    private val sends = SendWatch(options.writeWait, clock, work, transport, ::sendStalled).also { session.watchMoves(it) }

    private fun sendStalled(how: SendStalled) {
        sendStall.store(SendStall.Seen(how))
        session.laneWake.wake()
    }

    // An end asked for (the owner's) reports what it cut itself; only a link that ended by itself reports from [serve].
    private val askers = AtomicInt(0)

    /** Whether this connection no longer has a place in its owner: it left when it ended (or was never placed). */
    fun leftItsOwner(): Boolean = !placed.isHeld()

    /**
     * Puts this connection on [owner] and runs it until its link ends: how it ended, or `ScopeEnded` when the owner began to end first, and
     * then nothing of it ran. One step, because the owner's end waits for what only the run tells: a connection with a place is always run.
     */
    suspend fun serveOn(owner: ConnectionScope): Outcome<ServedConnection, Failure> {
        val place = owner.admit(this) ?: return Outcome.failed(owner.refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
        placed.heldBy(owner, place)
        return Outcome.ok(serve())
    }

    /** Runs the session on the transport until its link ends, and answers how it ended. */
    private suspend fun serve(): ServedConnection {
        var end: Failure = End.WeFinished
        try {
            watchIdle()
            end = withContext(pumpOf(options.dispatcher)) { session.runOn(transport).last }
        } catch (e: CancellationException) {
            over.store(Over.Yes(End.Lost(LossKind.Other)))
            ended.complete(End.Lost(LossKind.Other))
            finish { UnfinishedWhy.Immediate }.let { }
            throw e
        } catch (t: Throwable) {
            end = End.Threw(t)
        }
        over.store(Over.Yes(end))
        ended.complete(end)
        val cut = unfinished.load().size
        if (askers.load() == 0) finish { UnfinishedWhy.PeerGone(end.asEnd()) }.let { }
        return ServedConnection(end, cut)
    }

    /** Why a response written now has no connection: the end it ended with. */
    fun endOfConnection(): Failure =
        when (val now = over.load()) {
            is Over.Yes -> now.failure
            Over.No -> End.Lost(LossKind.Other)
        }

    // ── requests, on the lane ────────────────────────────────────────────────────────────────────────────────────────

    override fun request(
        request: H2ReceivedRequest,
        stream: H2Stream,
    ): RequestEvents {
        val lane = ServerLane(this, stream, request.toHead(memory), request.kind)
        lanes.add(lane)
        work.startOwed(lane)
        active.fetchAndAdd(1).let { }
        return lane
    }

    // Lane only: the exchanges the machine handed out and that are not over.
    val lanes = ArrayList<ServerLane>()

    /** An exchange ended, on the lane. */
    fun exchangeOver() {
        // Before the count: whoever reads 0 there reads this time, or a later one.
        quietSince.store(clock.now().raw)
        active.fetchAndAdd(-1).let { }
    }

    // A connection that carries no exchange for a whole idleWait says goodbye (a client that opened a connection and sent no request head). One whose
    // client has not taken the end of its last answer yet still carries it: then it is looked at four times in idleWait, and is quiet from the last
    // look that saw bytes wait.
    private fun watchIdle() {
        val wait = options.idleWait
        if (wait !is Deadline.Within) return
        work.launch {
            var seenWaiting = quietSince.load()
            var due = clock.now().after(wait.duration)
            while (true) {
                clock.sleepUntil(due)
                val now = clock.now()
                if (active.load() != 0) {
                    due = now.after(wait.duration)
                    continue
                }
                if (sends.isWaiting()) {
                    seenWaiting = now.raw
                    due = now.after(wait.duration / IDLE_LOOKS)
                    continue
                }
                due = Nanos(maxOf(quietSince.load(), seenWaiting)).after(wait.duration)
                if (now.raw >= due.raw) {
                    sayGoodbye()
                    return@launch
                }
            }
        }
    }

    /** Serves the request of [lane], which releases itself when this is over, however it ended ([ServerLane.onEnd]). */
    suspend fun serve(lane: ServerLane) = if (lane.expectation === Expectation.Unknown) refuseExpectation(lane) else runHandler(lane)

    // RFC 9110 section 10.1.1: an expectation this server does not meet is answered 417 and the request is not run.
    private suspend fun refuseExpectation(lane: ServerLane) {
        val head = ResponseHead(Status.ExpectationFailed, HttpVersion.Http2, Fields.Empty)
        if (lane.answer(head, MessageContent.None)) lane.responded.await()
    }

    private suspend fun runHandler(lane: ServerLane) {
        val exchange = ServerExchangeHandle(lane)
        handled(threw = { lane.handlerThrew(it) }, cancelled = { lane.askReset(H2Code.Cancel) }) { exchange.handler().let { } }
    }

    // ── ending ───────────────────────────────────────────────────────────────────────────────────────────────────────

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd = graceful(within)

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd = immediate(why)

    /** The two-step GOAWAY alone: the streams in flight finish, however long they take, and the connection ends with the last of them. */
    fun sayGoodbye() {
        closing.store(true)
        session.laneWake.wake()
    }

    /** The two-step GOAWAY and the streams in flight finish; what is still running at [within] is cut. */
    suspend fun graceful(within: Duration): OwnedEnd {
        askers.addAndFetch(1).let { }
        sayGoodbye()
        session.close(within, EndCode.None)
        val end =
            try {
                ended.await()
            } catch (cancelled: CancellationException) {
                askedNoMore()
                throw cancelled
            }
        return finish { gracefulWhy(end) }
    }

    // The asker was cancelled while it waited for the link's end: while no other asks, nobody will report it, so [serve] does, as for a link that ended by
    // itself (or now, when it already ended).
    private fun askedNoMore() {
        if (askers.addAndFetch(-1) != 0) return
        val now = over.load()
        if (now is Over.Yes) finish { UnfinishedWhy.PeerGone(now.failure.asEnd()) }.let { }
    }

    private suspend fun immediate(why: UnfinishedWhy): OwnedEnd {
        askers.addAndFetch(1).let { }
        session.close(Duration.ZERO, EndCode.None)
        try {
            ended.await()
        } catch (cancelled: CancellationException) {
            askedNoMore()
            throw cancelled
        }
        return finish { why }
    }

    private fun gracefulWhy(end: Failure): UnfinishedWhy =
        if (end is End.ByPeer ||
            end is End.Lost
        ) {
            UnfinishedWhy.PeerGone(end)
        } else {
            UnfinishedWhy.LimitReached
        }

    /** Over: the connection leaves its owner and its coroutines end. [why] says what cut what the connection still owed. */
    private fun finish(why: (List<RequestUnfinished>) -> UnfinishedWhy): OwnedEnd = placed.over { endReport(why) }

    private fun endReport(why: (List<RequestUnfinished>) -> UnfinishedWhy): OwnedEnd {
        val owing = unfinished.load()
        work.cancel()
        pipes.ended()
        if (owing.isEmpty()) return OwnedEnd.Clean
        return OwnedEnd.of(HttpUnfinished(at, why(owing), owing))
    }

    override fun toString(): String = "ServedCore($at)"
}

/** Builds the lane's machine for each link of a served connection (it has one: no reconnect). */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedMachines(
    private val core: ServedCore,
) : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = ServedMachine(H2Server(core.options.settings, core.memory, core.watch, core), core)

    override val unread: Unread get() = core.options.settings.unread

    override fun verdict(end: Failure): Failure = end
}

/** One served connection's machine: the server, plus what its handlers asked, applied at each flush. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedMachine(
    private val server: H2Server,
    private val core: ServedCore,
) : Machine {
    private var said = false

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = server.onBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        when (val stall = core.sendStall.load()) {
            SendStall.None -> Unit
            is SendStall.Seen -> return server.sendStalled(stall.how.lasted, stall.how.limit)
        }
        if (!said && core.closing.load()) {
            said = true
            server.close()
        }
        val lanes = core.lanes
        var i = 0
        while (i < lanes.size) {
            val lane = lanes[i]
            lane.apply(server)
            if (lane.isFinished()) {
                // The last lane takes the freed place: order does not matter.
                lanes[i] = lanes[lanes.size - 1]
                lanes.removeAt(lanes.size - 1)
            } else {
                i++
            }
        }
        return server.onFlush(out, now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        server.onEnd(end, now)
        val owing = ArrayList<RequestUnfinished>()
        for (lane in core.lanes) {
            if (lane.wasSent()) continue
            val id = lane.id.id.toLong()
            owing.add(
                if (lane.taken()) RequestUnfinished.SentNoAck(id, BodySent.Counted(lane.sentBytes())) else RequestUnfinished.NotSent(id),
            )
        }
        core.unfinished.store(owing)
        core.lanes.clear()
    }
}
