@file:OptIn(
    EngineApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.http.InternalHttpApi::class,
)

package com.ditchoom.http.serving

import com.ditchoom.http.BodySent
import com.ditchoom.http.Expectation
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.client.OwnerPlace
import com.ditchoom.http.client.pumpOf
import com.ditchoom.http.client.whyCut
import com.ditchoom.http.pipe.PipeMemory
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.http.server.ServerWaits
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
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.handled
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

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

/** What a served connection is told whatever its HTTP version: its waits, and where it is pumped. */
internal class ServingOptions(
    val waits: ServerWaits,
    /** How long one write of a handler's may wait in all: the connection's `TransportConfig` says it. */
    val writePolicy: Deadline,
    /** Where the connection is pumped, and where its lane runs. */
    val dispatcher: CoroutineDispatcher,
)

/**
 * What one served connection is, as its owner holds it, whatever its HTTP version: the transport it runs on, the session that pumps it, the
 * handlers it runs as the server's [HandlerRunner] says, and its place in the owner. Every end may come twice or at once (the
 * owner's graceful end, then its immediate one, then the link's own): the first to finish reports, and a later one answers what nobody
 * heard yet ([OwnerPlace]).
 *
 * A version's own core makes the machine [S] of the connection and a [ServingLane] for each request it reads.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal abstract class ServingCore<S>(
    private val transport: Transport,
    val told: ServingOptions,
    override val onThrow: OnThrow,
    runner: HandlerRunner,
    final override val at: Where.Link,
) : ServedLink,
    Owned {
    val memory = transport.memory
    val pipes = PipeMemory(memory)
    val clock = transport.clock
    val watch: HttpWatch = HttpWatch.of(transport.watch(), at)
    abstract val session: Session

    /** Set by [serveOn]'s caller side ([graceful]) and read by the lane: the connection says its goodbye. */
    val closing = AtomicBoolean(false)

    /** Set once the client took nothing for the whole of [ServerWaits.write], and read by the lane, which ends the connection. */
    val sendStall = AtomicReference<SendStall>(SendStall.None)

    /** How many answers the lane handed to the link: what the connection may have written, and nobody saw arrive. Lane only, read after it ends. */
    private val answersWritten = AtomicInt(0)

    /** What the lane saw unanswered when the link ended. */
    val unfinished = AtomicReference<List<RequestUnfinished>>(emptyList())

    protected val work = CoroutineScope(SupervisorJob() + runner.workers)
    private val over = AtomicReference<Over>(Over.No)
    private val ended = CompletableDeferred<Failure>()
    private val placed = OwnerPlace()

    protected val sends = SendWatch(told.waits.write, clock, work, transport, ::sendStalled)

    /** The session of the connection, whose machine [machines] makes: it has one link and never dials again. */
    protected fun sessionOf(
        machines: MachineFactory,
        limits: Limits,
    ): Session = Session(machines, limits, Reconnect.Never).also { it.watchMoves(sends) }

    private fun sendStalled(how: SendStalled) {
        sendStall.store(SendStall.Seen(how))
        session.laneWake.wake()
    }

    /** The session is about to run on its transport. */
    protected open fun begins() = Unit

    // An end asked for (the owner's) reports what it cut itself; only a link that ended by itself reports from [serve].
    private val askers = AtomicInt(0)

    /** Whether this connection no longer has a place in its owner: it left when it ended (or was never placed). */
    fun leftItsOwner(): Boolean = !placed.isHeld()

    /**
     * Puts this connection on [owner] and runs it until its link ends: how it ended, or `ScopeEnded` when the owner began to end first, and
     * then nothing of it ran. One step, because the owner's end waits for what only the run tells: a connection with a place is always run.
     */
    final override suspend fun serveOn(owner: ConnectionScope): Outcome<ServedConnection, Failure> {
        val place = owner.admit(this) ?: return Outcome.failed(owner.refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
        return Outcome.ok(serveAt(owner, place))
    }

    /** [serveOn] for a connection that has its [place] on [owner] already, and hands every end of it to this. */
    suspend fun serveAt(
        owner: ConnectionScope,
        place: Placed,
    ): ServedConnection {
        placed.heldBy(owner, place)
        return serve()
    }

    /** Runs the session on the transport until its link ends, and answers how it ended. */
    private suspend fun serve(): ServedConnection {
        var end: Failure = End.WeFinished
        try {
            begins()
            end = withContext(pumpOf(told.dispatcher)) { session.runOn(transport).last }
        } catch (e: CancellationException) {
            over.store(Over.Yes(End.Lost(LossKind.Other)))
            ended.complete(End.Lost(LossKind.Other))
            placed.overAlone { endReport(UnfinishedWhy.Immediate) }
            throw e
        } catch (t: Throwable) {
            end = End.Threw(t)
        }
        over.store(Over.Yes(end))
        ended.complete(end)
        val cut = unfinished.load().size
        if (askers.load() == 0) placed.overAlone { endReport(whyCut(end)) }
        return ServedConnection(end, cut)
    }

    /** Why a response written now has no connection: the end it ended with. */
    fun endOfConnection(): Failure =
        when (val now = over.load()) {
            is Over.Yes -> now.failure
            Over.No -> End.Lost(LossKind.Other)
        }

    // ── requests, on the lane ────────────────────────────────────────────────────────────────────────────────────────

    // Lane only: the exchanges the machine handed out and that are not over.
    val lanes = ArrayList<ServingLane<S, *>>()

    /** An exchange ended, on the lane. */
    open fun exchangeOver() = Unit

    /** Runs the handler of [lane]'s request, on the workers. */
    protected fun start(lane: ServingLane<S, *>) = work.startOwed(lane)

    /** Applies to [server] what the handlers asked since the last flush. */
    fun applyAsks(server: S) {
        var i = 0
        while (i < lanes.size) {
            val lane = lanes[i]
            lane.apply(server)
            if (lane.isFinished()) {
                if (lane.taken()) answersWritten.addAndFetch(1).let { }
                // The last lane takes the freed place: order does not matter.
                lanes[i] = lanes[lanes.size - 1]
                lanes.removeAt(lanes.size - 1)
            } else {
                i++
            }
        }
    }

    /** The link ended, and the machine told every exchange: what had no whole answer is what the connection leaves. */
    fun linkEnded() {
        val owing = ArrayList<RequestUnfinished>()
        for (lane in lanes) {
            if (lane.taken()) answersWritten.addAndFetch(1).let { }
            if (lane.wasSent()) continue
            owing.add(
                if (lane.taken()) {
                    RequestUnfinished.SentNoAck(lane.number, BodySent.Counted(lane.sentBytes()))
                } else {
                    RequestUnfinished.NotSent(lane.number)
                },
            )
        }
        unfinished.store(owing)
        lanes.clear()
    }

    /** Serves the request of [lane], which releases itself when this is over, however it ended ([ServingLane.onEnd]). */
    suspend fun serve(lane: ServingLane<S, *>) = if (lane.expectation === Expectation.Unknown) refuseExpectation(lane) else runHandler(lane)

    // RFC 9110 section 10.1.1: an expectation this server does not meet is answered 417 and the request is not run.
    private suspend fun refuseExpectation(lane: ServingLane<S, *>) {
        val head = ResponseHead(Status.ExpectationFailed, lane.head.version, Fields.Empty)
        if (lane.answer(head, MessageContent.None)) lane.responded.await()
    }

    /** The app's handler, called for [lane]'s request: the last call of an implementation, so that it is no continuation of its own. */
    protected abstract suspend fun handle(lane: ServingLane<S, *>): Responded

    private suspend fun runHandler(lane: ServingLane<S, *>) {
        handled(threw = { lane.handlerThrew(it) }, cancelled = { lane.handlerCancelled() }) { handle(lane).let { } }
    }

    // ── ending ───────────────────────────────────────────────────────────────────────────────────────────────────────

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport = graceful(within)

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport = immediate(why)

    final override fun sayGoodbye() {
        closing.store(true)
        session.laneWake.wake()
    }

    /** The connection says goodbye and the requests in flight finish; what is still running at [within] is cut. */
    suspend fun graceful(within: Duration): ShutdownReport {
        askers.addAndFetch(1).let { }
        sayGoodbye()
        session.close(within, EndCode.None)
        return askedEnd { whyCut(it) }
    }

    private suspend fun immediate(why: UnfinishedWhy): ShutdownReport {
        askers.addAndFetch(1).let { }
        session.close(Duration.ZERO, EndCode.None)
        return askedEnd { why }
    }

    /** Waits for the link's end, which was asked for, and answers what it left, cut by [why]. */
    private suspend fun askedEnd(why: (Failure) -> UnfinishedWhy): ShutdownReport {
        val end =
            try {
                ended.await()
            } catch (cancelled: CancellationException) {
                askedNoMore(why)
                throw cancelled
            }
        return placed.over { endReport(why(end)) }
    }

    // The asker was cancelled while it waited for the link's end: while no other asks, nobody will report it, so [serve] does, as for a link that ended by
    // itself (or now, when it already ended).
    private fun askedNoMore(why: (Failure) -> UnfinishedWhy) {
        if (askers.addAndFetch(-1) != 0) return
        val now = over.load()
        if (now is Over.Yes) placed.overAlone { endReport(why(now.failure)) }
    }

    /**
     * Over: the connection's coroutines end, and this is what it still owed, cut by [why]. Safe to call again. May it say Confirmed? Only when it wrote
     * no answer at all: an answer it wrote is bytes handed to the link, and nothing here sees them arrive, so that is `HandedOver` of one (an answer
     * owed is an `Incomplete` entry).
     */
    private fun endReport(why: UnfinishedWhy): ShutdownReport {
        val owing = unfinished.load()
        work.cancel()
        pipes.ended()
        if (owing.isEmpty()) return if (answersWritten.load() == 0) ShutdownReport.Clean.Confirmed else handedOver()
        return shutdownReportOf(HttpUnfinished(at, why, owing))
    }

    override fun toString(): String = "ServingCore($at)"
}
