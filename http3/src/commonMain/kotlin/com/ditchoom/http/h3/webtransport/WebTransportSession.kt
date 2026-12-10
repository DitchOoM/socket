package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3ErrorCode
import kotlinx.coroutines.CancellationException

/**
 * One established WebTransport session. Every call suspends or answers at once, never blocks a thread, and may be made
 * from any thread, a main thread included. Its streams and datagrams answer as a QUIC connection's do, in WebTransport's
 * code space, and answer the session's end once it has one.
 */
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

    /** Suspends until the session has ended, and answers how. */
    suspend fun awaitEnd(): WebTransportSessionEnd = control.awaitEnd()

    /** Suspends until either side asks to wind the session down, or the session ends first. */
    suspend fun awaitDrain(): WebTransportDrain = control.awaitDrain()

    /** Opens a bidirectional stream; its header goes in front of its first send. */
    suspend fun openStream(): WebTransportStreamOpen<WebTransportStream> = control.openStream()

    /**
     * Opens a bidirectional stream and runs [block] on it; answers [block]'s value, or why no stream was opened. When
     * [block] returns, a sending direction still open is finished and a receiving one not read to its end is stopped;
     * when it throws, both are reset and the exception reaches the caller.
     */
    suspend fun <R> openStream(block: suspend (WebTransportStream) -> R): WebTransportStreamOpen<R> =
        when (val opened = control.openStream()) {
            is WebTransportStreamOpen.NotOpened -> opened
            is WebTransportStreamOpen.Opened ->
                WebTransportStreamOpen.Opened(
                    scoped(opened.stream.send.live, block, opened.stream) { it.leave() },
                )
        }

    /** Opens a stream this side only sends on. */
    suspend fun openSendStream(): WebTransportStreamOpen<WebTransportSendStream> = control.openSendStream()

    /** Opens a stream this side only sends on and runs [block] on it, as [openStream] does for both directions. */
    suspend fun <R> openSendStream(block: suspend (WebTransportSendStream) -> R): WebTransportStreamOpen<R> =
        when (val opened = control.openSendStream()) {
            is WebTransportStreamOpen.NotOpened -> opened
            is WebTransportStreamOpen.Opened ->
                WebTransportStreamOpen.Opened(
                    scoped(opened.stream.live, block, opened.stream) { it.leave() },
                )
        }

    /**
     * Runs [handler] for every stream the peer opens in the session, on the connection's handler lane; answers once the
     * session has ended and every handler returned. Once per session: streams that arrived before it are held for it.
     */
    suspend fun handleStreams(handler: suspend (WebTransportIncomingStream) -> Unit): WebTransportStreamsHandled =
        control.handleStreams(handler)

    /** Asks the peer to wind the session down (`WT_DRAIN_SESSION`, sent once); the session stays usable. */
    fun drain(): WebTransportDrainAsk = control.drain()

    /**
     * Ends the session with [close]: `WT_CLOSE_SESSION`, the CONNECT stream's FIN, and every stream of the session reset
     * with `WT_SESSION_GONE`. Answers once QUIC took the capsule, or why it did not go.
     */
    suspend fun close(close: WebTransportClose = WebTransportClose.Clean): WebTransportCloseOutcome = control.close(close)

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
                live.abandon(Http3ErrorCode.REQUEST_CANCELLED)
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
    data class Draining(
        val by: DrainBy,
    ) : WebTransportLife

    /** Over, as [end] says. */
    data class Ended(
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
