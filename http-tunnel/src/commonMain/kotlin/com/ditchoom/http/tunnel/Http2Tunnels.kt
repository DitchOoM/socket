@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestContent
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.h2.ExtendedConnect
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2ConnectProtocol
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2TunnelOpen
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.StreamCode
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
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
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * The code space of an HTTP/2 tunnel's reset: an error code of RFC 9113 section 7, which the server's read of the tunnel ends with
 * as `End.PeerReset(code)`.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class H2StreamCode(
    public val code: H2Code,
) : StreamCode {
    override val end: EndCode get() = code

    override fun toString(): String = "H2StreamCode($code)"
}

/**
 * HTTP/2 tunnels over one connection to [transport]: extended CONNECT streams (RFC 8441). The connection is dialled by the first
 * [open] and shared by every tunnel after it; each tunnel is one stream, so one ending never touches another. Nothing is sent for a
 * tunnel before the server's SETTINGS were read; a server that did not enable the method answers
 * [TunnelRefusal.ExtendedConnectNotEnabled] (RFC 8441 section 3).
 *
 * A tunnel's bytes are DATA frames in each direction under the stream's flow control. [TunnelStream.closeWrite] is END_STREAM
 * (the peer's bytes keep coming), the peer's END_STREAM is `End.PeerFinished` on a read, and a RST_STREAM either way ends both
 * directions ([TunnelStream.abort] is RST_STREAM(CANCEL); an [H2PipeStream] resets with any
 * [H2StreamCode], [H2PipeStream.reset]).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http2Tunnels(
    private val transport: Transport,
    private val scope: CoroutineScope,
    settings: H2Settings = H2Settings.Default,
    /**
     * How long a tunnel's writes wait for the peer's flow-control window, and the bound of a graceful close's goodbye (at most five
     * seconds): a write that waits longer answers [com.ditchoom.outcome.DeadlinePassed], and a peer that does not end its direction
     * within the goodbye has its stream reset and the reads end `End.Lost(LossKind.EndUnconfirmed)`.
     */
    private val policy: Deadline = Deadline.UntilClosed,
) : TunnelOpener {
    private val asks = Channel<Ask>(Channel.UNLIMITED)
    private val session = Session(Http2Machines(settings, asks, transport.memory), Limits.Default, Reconnect.Never)
    private val running = AtomicInt(0)
    private val over = AtomicReference<Over>(Over.No)

    private sealed interface Over {
        object No : Over

        class Yes(
            val failure: Failure,
        ) : Over
    }

    override suspend fun open(request: TunnelRequest): TunnelOpen {
        if (request !is TunnelRequest.Upgrade) return TunnelOpen.Refused(TunnelRefusal.NotSupported)
        start()
        val answer = CompletableDeferred<TunnelOpen>()
        val pipe = TunnelPipe(transport.memory, transport.clock, H2_FRAME_BYTES)
        pipe.wakeWith(session.laneWake)
        val tunnel = H2Tunnel(pipe, answer, transport.memory, scope, policy)
        val connect = ExtendedConnect(request.protocol, request.scheme, request.authority, request.path, request.fields)
        if (asks.trySend(Ask.Open(connect, tunnel)).isFailure) return TunnelOpen.Refused(TunnelRefusal.Unavailable(endOfConnection()))
        session.laneWake.wake()
        return try {
            answer.await()
        } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
            tunnel.abandon()
            session.laneWake.wake()
            throw cancelled
        }
    }

    override suspend fun close() {
        if (asks.trySend(Ask.Shutdown).isSuccess) session.laneWake.wake()
        session.close(GOODBYE, EndCode.None)
    }

    private fun start() {
        if (!running.compareAndSet(0, 1)) return
        scope.launch {
            val closed = session.runOn(transport)
            over.store(Over.Yes(closed.last))
            asks.close()
            while (true) {
                val taken = asks.tryReceive()
                if (!taken.isSuccess) break
                val ask = taken.getOrThrow()
                if (ask is Ask.Open) ask.tunnel.refuse(TunnelRefusal.Unavailable(closed.last))
            }
        }
    }

    private fun endOfConnection(): Failure =
        when (val now = over.load()) {
            is Over.Yes -> now.failure
            Over.No -> End.Lost(LossKind.Other)
        }

    private companion object {
        val GOODBYE = 1.seconds

        /** RFC 9113 section 4.2: no peer asks for less than this, so a piece of this size is never split by a frame. */
        const val H2_FRAME_BYTES = 16384
    }
}

/** What the caller asks the connection's lane to do. */
internal sealed interface Ask {
    class Open(
        val connect: ExtendedConnect,
        val tunnel: H2Tunnel,
    ) : Ask

    /** [TunnelOpener.close]: GOAWAY, and no more streams. */
    object Shutdown : Ask
}

@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http2Machines(
    private val settings: H2Settings,
    private val asks: Channel<Ask>,
    private val memory: BufferFactory,
) : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Http2TunnelMachine(H2Client(settings, Scheme.Https, memory), asks, session)

    override fun verdict(end: Failure): Failure = end
}

/** One HTTP/2 connection's machine: the client, plus the tunnels the caller asked for, opened on the lane as the SETTINGS allow. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http2TunnelMachine(
    private val client: H2Client,
    private val asks: Channel<Ask>,
    private val session: Session,
) : Machine {
    // Asks taken before the server's SETTINGS were read; opened (or refused) at the flush after they are.
    private val waiting = ArrayList<H2Tunnel>()
    private val live = ArrayList<H2Tunnel>()
    private val connects = ArrayList<ExtendedConnect>()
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
        takeAsks()
        openWaiting()
        resets()
        return client.onFlush(out, now)
    }

    private fun takeAsks() {
        while (true) {
            val taken = asks.tryReceive()
            if (!taken.isSuccess) return
            when (val ask = taken.getOrThrow()) {
                is Ask.Open -> {
                    waiting.add(ask.tunnel)
                    connects.add(ask.connect)
                }
                Ask.Shutdown -> {
                    shutdown = true
                    client.close()
                }
            }
        }
    }

    private fun openWaiting() {
        val known = client.connectProtocol()
        if (known == H2ConnectProtocol.Unknown && !shutdown) return
        var i = 0
        while (i < waiting.size) {
            val tunnel = waiting[i]
            val connect = connects[i]
            waiting.removeAt(i)
            connects.removeAt(i)
            if (tunnel.abandoned) continue
            when (val open = if (shutdown) H2TunnelOpen.Closed else client.tunnel(connect, tunnel, tunnel)) {
                is H2TunnelOpen.Opened -> {
                    tunnel.stream = open.stream
                    live.add(tunnel)
                }
                H2TunnelOpen.NotEnabled -> tunnel.refuse(TunnelRefusal.ExtendedConnectNotEnabled)
                H2TunnelOpen.NotYetKnown -> tunnel.refuse(TunnelRefusal.Unavailable(End.Lost(LossKind.HandshakeUnanswered)))
                H2TunnelOpen.Busy -> tunnel.refuse(TunnelRefusal.Busy)
                H2TunnelOpen.Closed -> tunnel.refuse(TunnelRefusal.Unavailable(client.verdict(End.WeFinished)))
            }
        }
    }

    // Resets the callers asked for (abort, a reset with a code, a cancelled open): RST_STREAM is the lane's to write.
    private fun resets() {
        var i = 0
        while (i < live.size) {
            val tunnel = live[i]
            if (tunnel.over) {
                live.removeAt(i)
                continue
            }
            val asked = tunnel.resetAsked()
            if (asked is ResetAsk.Asked) client.reset(tunnel.stream, asked.code)
            i++
        }
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        client.onEnd(end, now)
        val why = client.verdict(end)
        for (tunnel in waiting) tunnel.refuse(TunnelRefusal.Unavailable(why))
        waiting.clear()
        for (tunnel in live) tunnel.connectionEnded(why)
        live.clear()
    }
}

/** A reset a caller asked for, kept for the lane to write. */
internal sealed interface ResetAsk {
    object None : ResetAsk

    class Asked(
        val code: H2Code,
    ) : ResetAsk
}

/**
 * One tunnel stream, as the lane sees it: the stream's response events and its request content. The caller's side is [pipe]; the
 * answer to [open][TunnelOpener.open] is [answer], completed once, on the lane.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class H2Tunnel(
    private val pipe: TunnelPipe,
    private val answer: CompletableDeferred<TunnelOpen>,
    private val memory: BufferFactory,
    private val scope: CoroutineScope,
    private val policy: Deadline,
) : ResponseEvents<ReceivedHead>,
    RequestContent {
    var stream: H2Stream = H2Stream(0)
    var over = false
        private set
    var abandoned = false
        private set

    private val reset = AtomicReference<ResetAsk>(ResetAsk.None)

    // The lent segments the connection had no room for (their handle), offered again at the next flush.
    private var held = TunnelPipe.NONE
    private var finished = false

    fun resetAsked(): ResetAsk = reset.load()

    /** The caller gave up waiting for the answer: the stream is reset if it opened, never opened if it did not. */
    fun abandon() {
        abandoned = true
        reset.store(ResetAsk.Asked(H2Code.Cancel))
    }

    fun refuse(why: TunnelRefusal) {
        answer.complete(TunnelOpen.Refused(why))
        over = true
        pipe.release()
    }

    fun connectionEnded(why: Failure) {
        over = true
        dropHeld()
        val end = if (why is End) why else End.Lost(LossKind.Other)
        pipe.readsEnded(end)
        answer.complete(TunnelOpen.Refused(TunnelRefusal.Unavailable(why)))
    }

    /** The stream the caller holds. */
    fun streamFor(): H2PipeStream = H2PipeStream(PipeStream(pipe, H2Ender(this), scope, policy), this)

    /** The peer never ended its direction after our goodbye: RST_STREAM(CANCEL), and the reads end typed. */
    fun unanswered() {
        askReset(H2Code.Cancel)
        pipe.readsEnded(End.Lost(LossKind.EndUnconfirmed))
    }

    // What the connection never took is the writer's again: closed, which lets the writer go.
    private fun dropHeld() {
        if (held > TunnelPipe.NONE) byteSegmentsOf(held).close()
        held = TunnelPipe.NONE
    }

    /** The caller's reset: RST_STREAM ends BOTH directions (RFC 9113 sections 5.1 and 6.4), so our reads end [End.WeReset] too. */
    fun resetBoth(code: H2Code) {
        askReset(code)
        pipe.readsEnded(End.WeReset(code))
    }

    fun askReset(code: H2Code) {
        reset.compareAndSet(ResetAsk.None, ResetAsk.Asked(code))
        pipe.endWrites(End.WeReset(code))
        pipe.wake()
    }

    // ── the stream's response, on the lane ───────────────────────────────────────────────────────────────────────

    override fun head(response: ReceivedHead) {
        val code = response.status.code
        if (code < 200) return
        // RFC 8441 section 4: a 2xx opens the tunnel; any other final status is the server's refusal.
        if (code in 200..299) {
            answer.complete(TunnelOpen.Opened(streamFor()))
        } else {
            answer.complete(TunnelOpen.Refused(TunnelRefusal.Declined(response.toHead(memory))))
        }
    }

    override fun piece(content: ByteSegments) {
        if (answer.isCompleted && answer.getCompleted() is TunnelOpen.Opened) pipe.deliver(content) else content.close()
    }

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        over = true
        dropHeld()
        // Ended before an answer (reset, or an end with no head): nothing opened.
        answer.complete(TunnelOpen.Refused(TunnelRefusal.Unavailable(end)))
        pipe.readsEnded(end)
    }

    // ── the stream's request content, on the lane: the tunnel's bytes going out ───────────────────────────────────────

    override fun writeTo(out: ContentOutlet) {
        while (!finished) {
            val step = if (held != TunnelPipe.NONE) held else pipe.takeOutbound()
            held = TunnelPipe.NONE
            when (step) {
                TunnelPipe.NONE -> return
                TunnelPipe.FINISH ->
                    if (out.finish(Fields.Empty) == Put.Full) {
                        held = step
                        return
                    } else {
                        finished = true
                    }
                // The caller's own bytes, framed where they lie: the connection lets go of them once the windows took them.
                else ->
                    if (out.piece(byteSegmentsOf(step)) == Put.Full) {
                        held = step
                        return
                    }
            }
        }
    }
}

/**
 * An HTTP/2 tunnel's stream: a [TunnelStream] that also resets its stream with a code. It is NOT a
 * [com.ditchoom.io.ResettableSendStream]: that contract leaves the other direction alone, and RST_STREAM ends both (RFC 9113
 * sections 5.1 and 6.4), so [reset] lives here, on the stream.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class H2PipeStream internal constructor(
    private val base: TunnelStream,
    private val tunnel: H2Tunnel,
) : TunnelStream by base {
    /**
     * RST_STREAM([code]): BOTH directions end at once. The peer's reads end `End.PeerReset(code)`, our writes fail and our reads
     * end `End.WeReset(code)`. Never suspends. Idempotent: the first end wins.
     */
    public fun reset(code: H2StreamCode) = tunnel.resetBoth(code.code)
}

/** HTTP/2: closing is a finish (the stream ends when the peer's does too); aborting is RST_STREAM(CANCEL). */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class H2Ender(
    private val tunnel: H2Tunnel,
) : StreamEnder {
    override fun closed() = Unit

    override fun unanswered() = tunnel.unanswered()

    override fun aborted() = tunnel.askReset(H2Code.Cancel)
}
