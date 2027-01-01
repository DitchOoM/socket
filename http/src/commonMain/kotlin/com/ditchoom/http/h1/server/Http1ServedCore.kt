@file:OptIn(
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h1.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Responded
import com.ditchoom.http.h1.H1Exchange
import com.ditchoom.http.h1.H1Handlers
import com.ditchoom.http.h1.H1Server
import com.ditchoom.http.h1.H1Standing
import com.ditchoom.http.h1.ReceivedRequest
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.serving.SendStall
import com.ditchoom.http.serving.ServingCore
import com.ditchoom.http.serving.ServingLane
import com.ditchoom.http.serving.ServingOptions
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Unread
import com.ditchoom.sansio.Want
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow

/**
 * One served HTTP/1.1 connection: the [ServingCore] of every version, and the [H1Handlers] of its machine: each request the machine reads
 * becomes an [Http1Lane], and its handler runs once the one before it has returned.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http1ServedCore(
    transport: Transport,
    options: Http1ServedOptions,
    writePolicy: Deadline,
    private val handler: suspend ServerExchange.() -> Responded,
    onThrow: OnThrow,
    runner: HandlerRunner,
) : ServingCore<H1Server>(
        transport,
        ServingOptions(options.shared.waits, writePolicy, options.dispatcher),
        onThrow,
        runner,
        LinkNames.next("h1s"),
    ),
    H1Handlers,
    MachineFactory {
    private val server = H1Server(options.settings, options.shared, memory, this)

    override val session: Session = sessionOf(this, Limits.Default)

    /** Of one flow: bodies come one after the other, and none of them stops for another. */
    @com.ditchoom.sansio.InternalSansIoApi
    override val unread: Unread = Unread.AtMost(options.shared.limits.unreadBody, 1)

    override fun outputWaits(): Boolean = sends.isWaiting()

    // ── requests, on the lane ────────────────────────────────────────────────────────────────────────────────────────

    /** Whether a handler runs: one at a time. */
    private sealed interface Turn {
        object Free : Turn

        object Taken : Turn
    }

    // Lane only.
    private var turn: Turn = Turn.Free
    private val waiting = ArrayDeque<Http1Lane>()

    override fun request(
        request: ReceivedRequest,
        exchange: H1Exchange,
    ): RequestEvents {
        val lane = Http1Lane(this, exchange, request.toHead(memory))
        lanes.add(lane)
        if (turn == Turn.Free) begin(lane) else waiting.addLast(lane)
        return lane
    }

    private fun begin(lane: Http1Lane) {
        turn = Turn.Taken
        start(lane)
    }

    /** The handler that ran has returned: the next request's begins, unless the connection answers no more. */
    fun handlerReturned() {
        turn = Turn.Free
        if (server.standing === H1Standing.Answering && waiting.isNotEmpty()) begin(waiting.removeFirst())
    }

    override suspend fun handle(lane: ServingLane<H1Server, *>): Responded = Http1ServerExchange(lane as Http1Lane).handler()

    // ── the machine ──────────────────────────────────────────────────────────────────────────────────────────────────

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Http1ServedMachine(server, this)

    override fun verdict(end: Failure): Failure = server.verdict(end)

    /** The link ended: a request whose handler never began has nobody else to give back what it holds. */
    fun over() {
        linkEnded()
        while (waiting.isNotEmpty()) waiting.removeFirst().release()
    }

    override fun toString(): String = "Http1ServedCore($at)"
}

/** One served connection's machine: the server, plus what its handlers asked, applied at each flush. */
@ExperimentalHttpApi
@ExperimentalIoApi
private class Http1ServedMachine(
    private val server: H1Server,
    private val core: Http1ServedCore,
) : Machine {
    private sealed interface Goodbye {
        object NotYet : Goodbye

        object Said : Goodbye
    }

    private var goodbye: Goodbye = Goodbye.NotYet

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = server.onBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (core.sendStall.load() is SendStall.Seen) return server.sendStalled()
        if (goodbye == Goodbye.NotYet && core.closing.load()) {
            goodbye = Goodbye.Said
            server.close()
        }
        core.applyAsks(server)
        return server.onFlush(out, now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        server.onEnd(end, now)
        core.over()
    }
}
