@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)
@file:MustUseReturnValues

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.CallFailed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.client.HttpBusy
import com.ditchoom.http.h2.ExtendedConnect
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.nameIs
import com.ditchoom.http.requestNotSent
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.within
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs the HTTP/2 client role (RFC 9113) on [transport], which is dialled here (TLS with ALPN `h2`, or cleartext with prior knowledge,
 * RFC 9113 section 3.3: how the protocol was chosen is the transport's), and answers the connection once its link is up and its preface
 * sent, or why there is none: what the transport answered when it never made a link (a server that picked no `h2` is its
 * `NoCommonProtocol`), or the end the link came to first. The connection belongs to this owner: its shutdown, graceful or not, ends it,
 * and a connection that ended by itself leaves the owner. [onThrow] is what a throw out of an exchange block cuts of the connection:
 * nothing, since only that stream is reset.
 *
 * Main-thread safe: nothing blocks, and the connection is pumped on [Http2Options.dispatcher].
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.connectHttp2(
    transport: Transport,
    origin: Origin,
    options: Http2Options = Http2Options.Default,
): Outcome<Http2Connection, Http2NotOpened> {
    val core = Http2Core(transport, origin, options, onThrow)
    if (!core.takenOnto(this)) return Outcome.failed(Http2NotOpened.OwnerEnded(refuse(core).by))
    // At once, with nothing between that could leave: from here an end of the owner waits for the pump.
    core.start()
    // Its caller's until it is answered: one that leaves during the dial, or as it is answered, ends it.
    return heldUntilReturned<Http2Core, Outcome<Http2Connection, Http2NotOpened>>({ it.closeAlone(Shutdown.Immediate).let { } }) { hold ->
        hold(core)
        when (val answer = core.dialed.await()) {
            Dialed.Up -> Outcome.ok(Http2Connection(core))
            is Dialed.Failed -> Outcome.failed(http2NotOpened(answer.failure))
        }
    }
}

/**
 * [connectHttp2] on this owner, then [block] with the connection as its receiver. The connection ends when [block] does: gracefully
 * after a return or a cancellation, as [onThrow] says after a throw (which goes on to the caller). The failure is only the connect's;
 * [block] did not run then.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.connectHttp2(
    transport: Transport,
    origin: Origin,
    options: Http2Options = Http2Options.Default,
    block: @IoDsl suspend Http2Connection.() -> R,
): Outcome<R, Http2NotOpened> {
    val connection = connectHttp2(transport, origin, options).orReturn { return Outcome.failed(it) }
    return Outcome.ok(connection.ran(onThrow, block))
}

/** [connectHttp2] with an owner of its own for [block]: the connection ends when [block] does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> connectHttp2(
    transport: Transport,
    origin: Origin,
    options: Http2Options = Http2Options.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend Http2Connection.() -> R,
): Outcome<R, Http2NotOpened> = connectionScope(config, onThrow) { connectHttp2(transport, origin, options, block) }

private suspend fun <R> Http2Connection.ran(
    onThrow: OnThrow,
    block: @IoDsl suspend Http2Connection.() -> R,
): R {
    var cut = false
    try {
        return block()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        cut = onThrow === OnThrow.Cut
        throw t
    } finally {
        withContext(NonCancellable) {
            close(if (cut) Shutdown.Immediate else Shutdown.Graceful()).let { }
        }
    }
}

/**
 * One HTTP/2 client connection to an origin: many requests at once, each one stream with its own flow control, so one stream's end
 * or reset never touches another. A handle: it belongs to the [ConnectionScope] that made it ([connectHttp2]), and its owner's end, or
 * [close], ends it. Main-thread safe.
 *
 * A request waits for a free stream (the peer's SETTINGS_MAX_CONCURRENT_STREAMS and ours) at most [Http2Options.slotWait], then fails
 * `Busy(HttpBusy.Streams)`. A request the server did not act on (a GOAWAY below its stream, REFUSED_STREAM) fails [com.ditchoom.http.NotProcessed]:
 * safe to send again whatever the method (RFC 9113 section 8.7).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http2Connection internal constructor(
    internal val core: Http2Core,
) {
    /** The origin this connection reaches. A request with no `Host` is sent with this origin's authority. */
    public val origin: Origin get() = core.origin

    /** The factory this connection copies the heads and trailers it hands out into. */
    public val memory: BufferFactory get() = core.memory

    /** A request with no content: its HEADERS carries END_STREAM (GET, HEAD, DELETE without content). */
    public suspend fun send(request: RequestHead): Outcome<Http2Call, RequestNotSent> {
        val lane = start(request, withBody = false).orReturn { return Outcome.failed(it) }
        return Outcome.ok(CallHandle(lane))
    }

    /** A request whose content is written through [Http2Exchange.body], full duplex with the response. */
    public suspend fun open(request: RequestHead): Outcome<Http2Exchange, RequestNotSent> {
        val lane = start(request, withBody = true).orReturn { return Outcome.failed(it) }
        return Outcome.ok(ExchangeHandle(lane))
    }

    /**
     * [open], then [block] with the exchange as its receiver, then the stream is released however [block] ended: what it left unread is
     * closed and a stream still running is reset with CANCEL. [block] runs once. A throw out of it resets THIS stream
     * (RST_STREAM INTERNAL_ERROR) and goes on to the caller; the connection goes on. A cancellation resets it with CANCEL.
     */
    public suspend fun <R> exchange(
        request: RequestHead,
        block: @IoDsl suspend Http2Exchange.() -> R,
    ): Outcome<R, RequestNotSent> {
        val lane = start(request, withBody = true).orReturn { return Outcome.failed(it) }
        try {
            val result = ExchangeHandle(lane).block()
            lane.release()
            return Outcome.ok(result)
        } catch (e: CancellationException) {
            lane.resetBoth(H2Code.Cancel)
            lane.release()
            throw e
        } catch (t: Throwable) {
            lane.resetBoth(H2Code.InternalError)
            lane.release()
            throw t
        }
    }

    /**
     * Ends this connection alone and leaves its owner. [Shutdown.Graceful] sends GOAWAY (no new stream), lets the streams in flight
     * finish and closes the link, within its limit; what is left at the limit ends as with [Shutdown.Immediate], which cuts the link now.
     * The answer is [ShutdownReport.Clean], or an `HttpUnfinished` naming each request the end cut before its response came:
     * `RequestUnfinished.NotSent` is safe to send again, `SentNoAck` may have been acted on. Safe to call twice: the first call reports.
     */
    public suspend fun close(how: Shutdown = Shutdown.Graceful()): ShutdownReport = core.closeAlone(how)

    override fun toString(): String = "Http2Connection($core)"

    /**
     * An extended CONNECT tunnel (RFC 8441) on this connection, next to its requests: the stream is opened once the server's SETTINGS
     * enabled the method, and waits for a free stream as a request does, at most [Http2Options.slotWait]. Answers the tunnel, whose
     * [Http2Call.response] is the server's answer (a 2xx opened it), or why none: [com.ditchoom.http.ExtendedConnectNotEnabled] (nothing
     * was sent), `Busy(HttpBusy.Streams)`, [com.ditchoom.http.FieldNotAllowed], or the end the connection came to.
     */
    public suspend fun tunnel(connect: ExtendedConnect): Outcome<Http2Tunnel, RequestNotSent> {
        val lane = ask(StreamLane(core, Start.Tunnel(connect), withBody = true)).orReturn { return Outcome.failed(it) }
        return Outcome.ok(TunnelHandle(lane))
    }

    /**
     * The server's answer to [tunnel], for an opener of tunnels: at most [wait] in all, which nothing the server sends before the answer starts
     * again. The connection's own read policy has no part in it.
     */
    @InternalHttpApi
    public suspend fun answerTo(
        tunnel: Http2Tunnel,
        wait: Deadline,
    ): Outcome<Http2Response, CallFailed> =
        when (tunnel) {
            is TunnelHandle -> tunnel.answer(wait)
        }

    private suspend fun start(
        request: RequestHead,
        withBody: Boolean,
    ): Outcome<StreamLane, RequestNotSent> {
        val built = hosted(request)
        val sent = if (built is Built.Hosted) request.withFields(built.fields) else request
        return ask(StreamLane(core, Start.Plain(sent, built), withBody))
    }

    // Asks the lane for a stream and waits for the answer, at most the slot wait.
    private suspend fun ask(lane: StreamLane): Outcome<StreamLane, RequestNotSent> {
        if (core.asks.trySend(Ask.Open(lane)).isFailure) {
            val why = core.endOfConnection()
            lane.refuse(why)
            return Outcome.failed(requestNotSent(why))
        }
        core.session.laneWake.wake()
        val answer =
            try {
                awaited(lane)
            } catch (e: CancellationException) {
                // Cancelled while it waited: a stream the lane meanwhile opened is reset (nothing was written for one still waiting).
                if (!lane.abandon()) lane.resetBoth(H2Code.Cancel)
                lane.release()
                throw e
            }
        return when (answer) {
            OpenResult.Opened -> Outcome.ok(lane)
            is OpenResult.Refused -> Outcome.failed(requestNotSent(answer.failure))
        }
    }

    private suspend fun awaited(lane: StreamLane): OpenResult {
        // The option is read twice and held in no local: a local would be kept in this suspension's state (8 bytes a spilled duration).
        if (core.options.slotWait !is Deadline.Within) return lane.opened.await()
        val opened = core.clock.within(core.options.slotWait as Deadline.Within, { SlotWaitOver }) { lane.opened.await() }
        return if (opened === SlotWaitOver) pastTheSlotWait(lane) else opened
    }

    /** The slot wait ran out: a lane still waiting is refused as busy; one that opened in the same moment is the answer. */
    private suspend fun pastTheSlotWait(lane: StreamLane): OpenResult {
        if (!lane.abandon()) return lane.opened.await()
        val busy = Busy(HttpBusy.Streams)
        lane.refuse(busy)
        return OpenResult.Refused(busy)
    }

    // :authority is the request's Host (RFC 9113 section 8.3.1): a request with none is sent with the origin's.
    private fun hosted(request: RequestHead): Built {
        val fields = request.fields
        for (i in 0 until fields.size) if (fields.nameIs(i, FieldNames.Host)) return Built.Callers
        val list = FieldList(core.memory)
        list.add(FieldNames.Host, core.origin.authority.text)
        for (i in 0 until fields.size) list.addBinary(fields.name(i), fields.value(i))
        return Built.Hosted(list)
    }
}

/** What a slot wait that ran out answers inside `within`, never handed on. */
private val SlotWaitOver: OpenResult = OpenResult.Refused(Busy(HttpBusy.Streams))
