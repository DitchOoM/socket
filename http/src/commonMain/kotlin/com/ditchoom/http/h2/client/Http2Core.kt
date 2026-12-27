@file:OptIn(
    com.ditchoom.sansio.InternalSansIoApi::class,
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    InternalOutcomeApi::class,
)

package com.ditchoom.http.h2.client

import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ExtendedConnectNotEnabled
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.LengthMismatch
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.UnreadableContentLength
import com.ditchoom.http.Unsupported
import com.ditchoom.http.client.pumpOf
import com.ditchoom.http.h2.ConnectNotSupported
import com.ditchoom.http.h2.ConnectionSpecificField
import com.ditchoom.http.h2.ExtendedConnect
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2TunnelOpen
import com.ditchoom.http.h2.pipe.PipeMemory
import com.ditchoom.io.Begins
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.anotherLinkMayDo
import com.ditchoom.sansio.EngineApi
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
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/** What the caller asks the connection's lane to do. */
internal sealed interface Ask {
    class Open(
        val stream: StreamLane,
    ) : Ask

    /** [Http2Connection.close]: GOAWAY, and no more streams. */
    object Shutdown : Ask
}

/** Whether the link came up, or why it never did. */
internal sealed interface Dialed {
    object Up : Dialed

    class Failed(
        val failure: Failure,
    ) : Dialed
}

private sealed interface Over {
    object No : Over

    class Yes(
        val failure: Failure,
    ) : Over
}

private sealed interface Placement {
    object Nowhere : Placement

    class Held(
        val owner: ConnectionScope,
        val place: Placed,
    ) : Placement
}

/**
 * What one HTTP/2 client connection is, as its owner holds it: the transport it runs on, the session that pumps it, the asks its
 * callers made of its lane, and its place in the owner. Every end may come twice or at once (the owner's, then [Http2Connection.close]):
 * the first to finish reports, a later one answers [OwnedEnd.Clean].
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http2Core(
    private val transport: Transport,
    val origin: Origin,
    val options: Http2Options,
    override val onThrow: OnThrow,
) : Owned {
    override val at: Where.Link = LinkNames.next("h2")
    val memory = transport.memory
    val pipes = PipeMemory(memory)
    val clock = transport.clock
    val watch: HttpWatch = HttpWatch.of(transport.watch(), at)
    val asks = Channel<Ask>(Channel.UNLIMITED)
    val session = Session(Http2Machines(this), Limits.Default, Reconnect.Never)

    /** Completed when the link is up (the first flush) or the connection ended before it was. */
    val dialed = CompletableDeferred<Dialed>()

    /** What the lane saw unanswered when the link ended, for the report. */
    val unfinished = AtomicReference<List<RequestUnfinished>>(emptyList())

    // Private, and ended only once the pump is over: no job but the pump's own ever ends it first, so a pump that does not begin cannot be
    // forced in a test. A scope handed in from outside would need one.
    private val scope = CoroutineScope(SupervisorJob() + pumpOf(options.dispatcher))
    private val over = AtomicReference<Over>(Over.No)
    private val held = AtomicReference<Placement>(Placement.Nowhere)
    private val finished = AtomicBoolean(false)

    // An end asked for (the owner's, or close) reports what it cut itself; only a link that ended by itself reports from its own pump.
    private val asked = AtomicBoolean(false)
    private val pump = AtomicReference<Job>(Job().also { it.complete() })

    /** Runs the session on the transport until its link ends. The run always begins: it is what ends the requests that wait on it. */
    fun start() {
        var last: Failure = End.WeFinished
        pump.store(
            scope.startOwed(begins = Begins.Always, work = {
                try {
                    last = session.runOn(transport).last
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    last = End.Threw(t)
                }
            }) { ended(last) },
        )
    }

    private fun ended(end: Failure) {
        over.store(Over.Yes(end))
        dialed.complete(Dialed.Failed(end))
        asks.close()
        while (true) {
            val taken = asks.tryReceive()
            if (!taken.isSuccess) break
            val ask = taken.getOrThrow()
            if (ask is Ask.Open) ask.stream.refuse(unprocessed(end))
        }
        if (!asked.load()) finish { UnfinishedWhy.PeerGone(end.asEnd()) }.let { }
    }

    /** Whether this connection no longer has a place in its owner: it left when it ended (or was never placed). */
    fun leftItsOwner(): Boolean = held.load() === Placement.Nowhere

    /** Puts this connection on [owner]: false when the owner began ending, which closed it at once. */
    fun takenOnto(owner: ConnectionScope): Boolean {
        val place = owner.admit(this) ?: return false
        held.store(Placement.Held(owner, place))
        return true
    }

    /** Why a request made now has no connection: the end it ended with. */
    fun endOfConnection(): Failure =
        when (val now = over.load()) {
            is Over.Yes -> unprocessed(now.failure)
            Over.No -> End.Lost(LossKind.Other)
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

    private suspend fun graceful(within: Duration): OwnedEnd {
        asked.store(true)
        if (asks.trySend(Ask.Shutdown).isSuccess) session.laneWake.wake()
        // GOAWAY says no new streams and the link ends when the last one does; what is still running at the limit is cut.
        session.close(within, EndCode.None)
        try {
            pump.load().join()
        } catch (cancelled: CancellationException) {
            askedNoMore()
            throw cancelled
        }
        return finish { gracefulWhy(it) }
    }

    // The asker was cancelled while it waited for the link's end: nobody will report it, so the link's own end does, as a link that ended
    // by itself would (or now, when it already ended).
    private fun askedNoMore() {
        asked.store(false)
        val now = over.load()
        if (now is Over.Yes) finish { UnfinishedWhy.PeerGone(now.failure.asEnd()) }.let { }
    }

    private suspend fun immediate(why: UnfinishedWhy): OwnedEnd {
        asked.store(true)
        session.close(Duration.ZERO, EndCode.None)
        try {
            pump.load().join()
        } catch (cancelled: CancellationException) {
            askedNoMore()
            throw cancelled
        }
        return finish { why }
    }

    /** [Http2Connection.close]: this connection ending alone, [how]. */
    suspend fun closeAlone(how: Shutdown): ShutdownReport =
        when (how) {
            Shutdown.Immediate -> report(immediate(UnfinishedWhy.Immediate))
            is Shutdown.Graceful -> report(graceful(how.within))
        }

    private fun report(end: OwnedEnd): ShutdownReport = shutdownReportOf(end.unfinished, end.unseen)

    /** Over: the connection leaves its owner and its coroutines end. [why] says what cut what the connection still owed. */
    private fun finish(why: (List<RequestUnfinished>) -> UnfinishedWhy): OwnedEnd {
        val was = held.exchange(Placement.Nowhere)
        val end = endReport(why)
        if (was is Placement.Held) was.owner.leave(was.place, end)
        return end
    }

    private fun endReport(why: (List<RequestUnfinished>) -> UnfinishedWhy): OwnedEnd {
        if (!finished.compareAndSet(expectedValue = false, newValue = true)) return OwnedEnd.Clean
        val owing = unfinished.load()
        scope.cancel()
        pipes.ended()
        if (owing.isEmpty()) return OwnedEnd.Clean
        return OwnedEnd.of(HttpUnfinished(at, why(owing), owing))
    }

    // A graceful end that left requests unanswered was cut at its limit, unless the peer or the network ended the link first.
    private fun gracefulWhy(owing: List<RequestUnfinished>): UnfinishedWhy =
        when (val now = over.load()) {
            is Over.Yes -> {
                val end = now.failure
                if (end is End.ByPeer || end is End.Lost) UnfinishedWhy.PeerGone(end) else UnfinishedWhy.LimitReached
            }
            Over.No -> UnfinishedWhy.LimitReached
        }.also { owing.size }

    override fun toString(): String = "Http2Core($at, ${origin.authority})"

    companion object {
        /**
         * What a request that never got a stream is told when the connection ended: nothing of it was sent, so a GOAWAY ([End.PeerClosed],
         * with its code), the peer's end or a lost link all leave it unprocessed (safe to send again, whatever the method). An end of ours
         * or a violation is told as it is.
         */
        fun unprocessed(end: Failure): Failure =
            when {
                end is End.PeerClosed -> NotProcessed(end.code)
                // A peer that refused us for good refuses the next connection too: told as it is, so the request is not sent again.
                end is End.Lost && !end.anotherLinkMayDo -> end
                end === End.PeerFinished || end is End.Lost -> NotProcessed(EndCode.None)
                else -> end
            }
    }
}

/** Builds the lane's machine for each link of a connection (it has one: no reconnect). */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http2Machines(
    private val core: Http2Core,
) : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Http2LaneMachine(H2Client(core.options.settings, core.origin.scheme, core.memory, core.watch), core)

    override val unread: Unread get() = core.options.settings.unreadOfClient

    override fun verdict(end: Failure): Failure = end
}

/**
 * One HTTP/2 connection's machine: the client, plus the requests callers asked for, opened on the lane as the SETTINGS and the
 * stream limits allow. A request that finds no free stream waits here, in order, and is opened at the flush after one ends; its
 * caller gives up waiting on its own clock.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http2LaneMachine(
    private val client: H2Client,
    private val core: Http2Core,
) : Machine {
    private val waiting = ArrayList<StreamLane>()
    private val live = ArrayList<StreamLane>()
    private var shutdown = false

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = client.onBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        core.dialed.complete(Dialed.Up)
        takeAsks()
        openWaiting()
        resets()
        return client.onFlush(out, now)
    }

    private fun takeAsks() {
        while (true) {
            val taken = core.asks.tryReceive()
            if (!taken.isSuccess) return
            when (val ask = taken.getOrThrow()) {
                is Ask.Open -> waiting.add(ask.stream)
                Ask.Shutdown -> {
                    shutdown = true
                    client.close()
                }
            }
        }
    }

    private fun openWaiting() {
        var i = 0
        while (i < waiting.size) {
            val stream = waiting[i]
            if (stream.isAbandoned()) {
                waiting.removeAt(i)
                continue
            }
            when (open(stream)) {
                Opening.Busy -> return // Still no free stream: it keeps its place, and its caller's own wait decides how long.
                Opening.Opened -> {
                    waiting.removeAt(i)
                    live.add(stream)
                }
                Opening.Refused -> waiting.removeAt(i)
                Opening.NotYet -> i++ // A tunnel waiting for the server's SETTINGS: the requests behind it are not held up.
            }
        }
    }

    private fun open(stream: StreamLane): Opening =
        when (val start = stream.start) {
            is Start.Plain -> openRequest(stream, start)
            is Start.Tunnel -> openTunnel(stream, start.connect)
        }

    // Extended CONNECT (RFC 8441 section 3): nothing is sent for a tunnel before the server's SETTINGS were read, so one asked for
    // earlier keeps its place and is opened (or refused) at the flush after they are.
    private fun openTunnel(
        stream: StreamLane,
        connect: ExtendedConnect,
    ): Opening {
        val answer =
            try {
                client.tunnel(connect, stream.content, stream)
            } catch (e: ConnectionSpecificField) {
                return refused(stream, FieldNotAllowed(e.name))
            }
        return when (answer) {
            is H2TunnelOpen.Opened -> opened(stream, answer.stream)
            H2TunnelOpen.NotYetKnown -> if (shutdown) refused(stream, End.WeClosed(EndCode.None)) else Opening.NotYet
            H2TunnelOpen.NotEnabled -> refused(stream, ExtendedConnectNotEnabled)
            H2TunnelOpen.Busy -> Opening.Busy
            H2TunnelOpen.Closed -> refused(stream, closedWhy())
        }
    }

    private fun closedWhy(): Failure = if (shutdown) End.WeClosed(EndCode.None) else Http2Core.unprocessed(client.verdict(End.PeerFinished))

    private fun opened(
        stream: StreamLane,
        id: H2Stream,
    ): Opening {
        stream.id = id
        return if (stream.claim()) {
            stream.opened.complete(OpenResult.Opened)
            Opening.Opened
        } else {
            // Its caller gave up while it was being opened: nothing was written for it, and nothing will be.
            client.cancel(id)
            Opening.Refused
        }
    }

    private fun openRequest(
        stream: StreamLane,
        start: Start.Plain,
    ): Opening {
        val answer =
            try {
                client.send(start.request, stream.content, stream)
            } catch (e: ConnectionSpecificField) {
                return refused(stream, FieldNotAllowed(e.name))
            } catch (_: ConnectNotSupported) {
                return refused(stream, Unsupported(HttpVersion.Http2))
            } catch (e: ContentLengthMismatch) {
                return refused(
                    stream,
                    when (e) {
                        is ContentLengthMismatch.Counted -> LengthMismatch(e.declared, e.offered)
                        is ContentLengthMismatch.Unreadable -> UnreadableContentLength
                    },
                )
            }
        return answer.fold(
            { id -> opened(stream, id) },
            { Opening.Busy },
            { refused(stream, closedWhy()) },
        )
    }

    private fun refused(
        stream: StreamLane,
        why: Failure,
    ): Opening {
        stream.refuse(why)
        return Opening.Refused
    }

    // Resets the callers asked for (a response closed early, a reset with a code, a cancelled scope): RST_STREAM is the lane's to write.
    private fun resets() {
        var i = 0
        while (i < live.size) {
            val stream = live[i]
            if (stream.isOver()) {
                live.removeAt(i)
                continue
            }
            val asked = stream.resetAsked()
            if (asked is ResetAsk.Asked) client.reset(stream.id, asked.code)
            i++
        }
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        core.unfinished.store(client.unfinished())
        client.onEnd(end, now)
        val why = Http2Core.unprocessed(client.verdict(end))
        for (stream in waiting) stream.refuse(why)
        waiting.clear()
        live.clear()
    }

    private sealed interface Opening {
        object Opened : Opening

        object Busy : Opening

        object NotYet : Opening

        object Refused : Opening
    }
}
