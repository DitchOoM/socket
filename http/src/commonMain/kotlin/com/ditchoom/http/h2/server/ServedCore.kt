@file:OptIn(
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.http.InternalHttpApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Responded
import com.ditchoom.http.h2.H2ReceivedRequest
import com.ditchoom.http.h2.H2Requests
import com.ditchoom.http.h2.H2Server
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.serving.Http2ServerOptions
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
import com.ditchoom.sansio.after
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong

/** How often in one idle wait a connection is looked at whose client has not taken the end of its last answer. */
private const val IDLE_LOOKS = 4

/**
 * One served HTTP/2 connection: the [ServingCore] of every version, and the [H2Requests] of its machine: each request the machine reads
 * becomes a [ServerLane] and a handler running on the workers.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedCore(
    transport: Transport,
    val options: Http2ServerOptions,
    writePolicy: Deadline,
    private val handler: suspend Http2ServerExchange.() -> Responded,
    onThrow: OnThrow,
    runner: HandlerRunner,
) : ServingCore<H2Server>(
        transport,
        ServingOptions(options.shared.waits, writePolicy, options.dispatcher),
        onThrow,
        runner,
        LinkNames.next("h2s"),
    ),
    H2Requests {
    override val session: Session = sessionOf(ServedMachines(this), Limits.Default)

    private val active = AtomicInt(0)

    /** Since when the connection carries no exchange, in the nanoseconds of [clock]; read only while [active] is 0. */
    private val quietSince = AtomicLong(clock.now().raw)

    override fun begins() = watchIdle()

    // ── requests, on the lane ────────────────────────────────────────────────────────────────────────────────────────

    override fun request(
        request: H2ReceivedRequest,
        stream: H2Stream,
    ): RequestEvents {
        val lane = ServerLane(this, stream, request.toHead(memory), request.kind)
        lanes.add(lane)
        start(lane)
        active.fetchAndAdd(1).let { }
        return lane
    }

    override suspend fun handle(lane: ServingLane<H2Server, *>): Responded = ServerExchangeHandle(lane as ServerLane).handler()

    override fun exchangeOver() {
        // Before the count: whoever reads 0 there reads this time, or a later one.
        quietSince.store(clock.now().raw)
        active.fetchAndAdd(-1).let { }
    }

    // A connection that carries no exchange for the whole idle wait says goodbye (a client that opened a connection and sent no request head). One whose
    // client has not taken the end of its last answer yet still carries it: then it is looked at four times in one wait, and is quiet from the last
    // look that saw bytes wait.
    private fun watchIdle() {
        val wait = options.shared.waits.idle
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
    ): Machine = ServedMachine(H2Server(core.options.http2, core.options.shared, core.memory, core.watch, core), core)

    override val unread: Unread get() = core.options.http2.unread(core.options.shared.limits)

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
        core.applyAsks(server)
        return server.onFlush(out, now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        server.onEnd(end, now)
        core.linkEnded()
    }
}
