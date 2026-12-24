package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Value
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.handleStreams
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlinx.coroutines.CancellationException
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * One established WebTransport session. Every call suspends or answers at once, never blocks a thread, and may be made
 * from any thread, a main thread included. Its streams and datagrams answer as a QUIC connection's do, in WebTransport's
 * code space, and answer the session's end once it has one.
 *
 * The session is the scope of its block ([com.ditchoom.http.h3.client.Http3Connection.connectWebTransport],
 * [WebTransportOffer.accept]): its verbs are called on it, and its streams are scopes in turn.
 *
 * ```
 * connection.connectWebTransport(request) {
 *     openStream { send(hello, Codec); finish(); readEach { readInto(out) } }
 *     datagrams.send(ping)
 * }
 * ```
 */
@IoDsl
class WebTransportSession internal constructor(
    private val control: WebTransportSessionControl,
    /** What both ends settled for the session. */
    val facts: WebTransportFacts,
    /** The session's datagrams, delivered as the session was asked for. */
    val datagrams: SessionDatagrams,
) {
    /** Whether the session is open, being wound down, or how it ended. */
    fun life(): WebTransportLife =
        when (val now = control.state()) {
            is SessionState.Ended -> WebTransportLife.Ended(now.end)
            is SessionState.Draining -> WebTransportLife.Draining(now.by)
            SessionState.Open, SessionState.Pending, SessionState.NotEstablished -> WebTransportLife.Open
        }

    /** The factory the session's connection allocates from. */
    internal val bufferFactory: com.ditchoom.buffer.BufferFactory get() = control.bufferFactory

    /** Suspends until the session has ended, and answers how. */
    suspend fun awaitEnd(): WebTransportSessionEnd = control.awaitEnd()

    /** Suspends until either side asks to wind the session down, or the session ends first. */
    suspend fun awaitDrain(): WebTransportDrain = control.awaitDrain()

    /**
     * Opens a bidirectional stream; its header goes in front of its first send. The caller owns the stream and must end both
     * directions: the verb is [openStream] with a block, which does.
     */
    @InternalQuicApi
    suspend fun openStream(wait: Deadline = Deadline.UntilClosed): WebTransportStreamOpen<WebTransportStream> = control.openStream(wait)

    /**
     * Opens a bidirectional stream and runs [block] on it, the stream its receiver (every read and send verb is called on it);
     * answers [block]'s value, or why no stream was opened, in which case [block] did not run. When [block] returns, a
     * sending direction still open is finished and a receiving one not read to its end is stopped; when it throws, both are
     * reset and the exception reaches the caller. [block] runs at most once, before this returns, which the compiler knows.
     */
    @OptIn(ExperimentalContracts::class, InternalQuicApi::class)
    suspend fun <R> openStream(block: @IoDsl suspend WebTransportStream.() -> R): WebTransportStreamOpen<R> {
        contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
        return when (val opened = control.openStream()) {
            is WebTransportStreamOpen.NotOpened -> opened
            is WebTransportStreamOpen.Opened ->
                WebTransportStreamOpen.Opened(
                    scoped(opened.stream.send.live, block, opened.stream) { it.leave() },
                )
        }
    }

    /** Opens a stream this side only sends on; the caller owns it, as with [openStream]. */
    @InternalQuicApi
    suspend fun openSendStream(wait: Deadline = Deadline.UntilClosed): WebTransportStreamOpen<WebTransportSendStream> =
        control.openSendStream(wait)

    /** Opens a stream this side only sends on and runs [block] on it, as [openStream] does for both directions. */
    @OptIn(ExperimentalContracts::class, InternalQuicApi::class)
    suspend fun <R> openSendStream(block: @IoDsl suspend WebTransportSendStream.() -> R): WebTransportStreamOpen<R> {
        contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
        return when (val opened = control.openSendStream()) {
            is WebTransportStreamOpen.NotOpened -> opened
            is WebTransportStreamOpen.Opened ->
                WebTransportStreamOpen.Opened(
                    scoped(opened.stream.live, block, opened.stream) { it.leave() },
                )
        }
    }

    /**
     * Runs [handler] for every stream the peer opens in the session, with the stream as its receiver, on the connection's
     * handler lane; answers once the session has ended and every handler returned. Once per session: streams that arrived
     * before it are held for it.
     *
     * The handler runs once per stream, on the stream's own coroutine, so the contract is
     * [InvocationKind.UNKNOWN]: in place (every run has returned when this does), never counted.
     */
    @OptIn(ExperimentalContracts::class)
    suspend fun handleStreams(handler: @IoDsl suspend WebTransportIncomingStream.() -> Unit): WebTransportStreamsHandled {
        contract { callsInPlace(handler, InvocationKind.UNKNOWN) }
        return control.handleStreams { it.handler() }
    }

    /** Asks the peer to wind the session down (`WT_DRAIN_SESSION`, sent once); the session stays usable. */
    fun drain(): WebTransportDrainAsk = control.drain()

    /**
     * Ends the session with [close]: `WT_CLOSE_SESSION`, the CONNECT stream's FIN, and every stream of the session reset
     * with `WT_SESSION_GONE`. Answers once QUIC took the capsule, or why it did not go.
     */
    suspend fun close(close: WebTransportClose = WebTransportClose.Clean): WebTransportCloseOutcome = control.close(close)

    /** The app is done with the session: see [WebTransportSessionControl.sweep]. */
    internal fun sweepStreams() = control.sweep()

    override fun toString(): String = "WebTransportSession($facts, ${life()})"

    // Runs [block] on a stream this side opened, then leaves it as QUIC's block forms do.
    private suspend fun <S, R> scoped(
        live: LiveStream,
        block: suspend (S) -> R,
        stream: S,
        leave: suspend (S) -> Unit,
    ): R {
        val value =
            try {
                block(stream)
            } catch (cancelled: CancellationException) {
                live.abandonUnfinished(Http3ErrorCode.REQUEST_CANCELLED)
                throw cancelled
            } catch (thrown: Throwable) {
                live.abandon(Http3ErrorCode.INTERNAL_ERROR)
                throw thrown
            }
        leave(stream)
        return value
    }
}

/** Where a session is in its life. */
sealed interface WebTransportLife {
    /** Established and usable. */
    data object Open : WebTransportLife

    /** Established and usable; [by] asked first that it be wound down. */
    @Value
    class Draining(
        val by: DrainBy,
    ) : WebTransportLife

    /** Over, as [end] says. */
    @Value
    class Ended(
        val end: WebTransportSessionEnd,
    ) : WebTransportLife
}

// A stream this side opened, after its block returned: a sending direction still open is finished (its header with it,
// when nothing was sent), a receiving one not read to its end is stopped.
private suspend fun WebTransportStream.leave() {
    send.leave()
    if (receive.live.isOpen(LiveStream.RECEIVE)) receive.stop(WebTransportAppErrorCode(0u))
}

private suspend fun WebTransportSendStream.leave() {
    if (live.isOpen(LiveStream.SEND)) finish()
}
