package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.ConnectStreamReader
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * What a session's block holds while its session runs: the calls any thread may make on it. It exists only once the
 * session is established, so none of them can reach a pending session.
 */
internal class WebTransportSessionControl internal constructor(
    private val core: WebTransportSessionCore,
) {
    /** Where the session is now. */
    fun state(): SessionState = core.state()

    /** Suspends until the session has ended, and answers how. */
    suspend fun awaitEnd(): WebTransportSessionEnd = core.awaitEnd()

    /** Suspends until either side asks to drain, or the session ends first. */
    suspend fun awaitDrain(): WebTransportDrain = core.awaitDrain()

    /**
     * Asks the peer to wind the session down (WT_DRAIN_SESSION, sent once); the session stays usable. A second ask answers
     * [WebTransportDrainAsk.AlreadyAsked] even if the session has ended since: that is this side's own history, so it does
     * not depend on whether the peer's close overtook the call.
     */
    fun drain(): WebTransportDrainAsk {
        if (core.drainAsked.isCompleted) return WebTransportDrainAsk.AlreadyAsked
        when (val now = core.state()) {
            is SessionState.Ended -> return WebTransportDrainAsk.Ended(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        if (!core.drainAsked.complete(Unit)) return WebTransportDrainAsk.AlreadyAsked
        core.drained(DrainBy.Local)
        return WebTransportDrainAsk.Asked
    }

    /** Ends the session with [close]: WT_CLOSE_SESSION and the CONNECT stream's FIN. Answers once they were handed to QUIC. */
    suspend fun close(close: WebTransportClose = WebTransportClose.Clean): WebTransportCloseOutcome =
        try {
            when (val settled = core.settle(WebTransportSessionEnd.ByLocal(close))) {
                Settled.Won -> core.closeSent.await()
                is Settled.Lost -> WebTransportCloseOutcome.EndedFirst(settled.end)
            }
        } finally {
            // Also when the caller is cancelled while it waits: the session has ended by then, so nothing more is read.
            sweep()
        }

    /** The app is done with the ended session: what its streams still hold that nobody read is stopped and given back. */
    fun sweep() = core.streams.sweep()

    /** Opens a bidirectional stream in the session; its header is its first bytes, so the peer learns of it at once. */
    suspend fun openStream(): WebTransportStreamOpen<WebTransportStream> = core.streams.openBidi()

    /** Opens a stream in the session that this side only sends on. */
    suspend fun openSendStream(): WebTransportStreamOpen<WebTransportSendStream> = core.streams.openUni()

    /**
     * Runs [handler] for every stream the peer opens in the session, on the connection's handler lane, and answers once
     * the session has ended and every handler returned. Once per session: streams that arrived before it are held for it.
     */
    suspend fun handleStreams(handler: suspend (WebTransportIncomingStream) -> Unit): WebTransportStreamsHandled =
        core.streams.handle(handler)
}

/**
 * Runs an established session on its CONNECT stream [connect] until it ends, and answers how; the caller is the CONNECT
 * stream's handler, so nothing of the session outlives it. Three things run in one scope: [block], given the session's
 * control; the capsule reader; and this coroutine, the only writer of [connect], which writes WT_DRAIN_SESSION when asked
 * and, once the session has ended, what its end puts on the wire. A [block] that throws ends the session as
 * [WebTransportAbort.HandlerFailed], which carries what it threw; one that returns closes it cleanly. The session leaves
 * its table as soon as it has ended; this returns once [block] has returned too.
 */
internal suspend fun WebTransportSessionCore.run(
    connect: RawStream.Both,
    pool: BufferPool,
    config: TransportConfig,
    block: suspend (WebTransportSessionControl) -> Unit,
): WebTransportSessionEnd {
    val wire = ControlWire(connect, pool, config.writePolicy)
    opened()
    try {
        return coroutineScope {
            val reader = launch { readCapsules(ConnectStreamReader(connect.receive.seam, pool)) }
            val app = launch { settle(blockEnd(block, WebTransportSessionControl(this@run))) }
            val end = writeUntilEnded(wire)
            reader.cancelAndJoin()
            closeSent.complete(wire.afterEnd(end))
            wireFinished()
            leaveTable()
            app.join()
            end
        }
    } catch (cancelled: CancellationException) {
        val cancel = WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.Cancelled)
        wire.abandon(
            when (val settled = settle(cancel)) {
                Settled.Won -> cancel
                is Settled.Lost -> settled.end
            },
        )
        closeSent.complete(WebTransportCloseOutcome.ClosedUnsent(CloseUnsent.Cancelled))
        wireFinished()
        leaveTable()
        throw cancelled
    } finally {
        // Whatever ended this, the wire end is no longer owed: a CONNECT waiting on it must not wait for ever.
        wireFinished()
    }
}

/**
 * [run] for an app's block (the block forms of accept and connect): whatever ends the app's use of the session (the block
 * returned or threw, or the caller was cancelled), what its streams held unread is stopped and given back. [run] ends the
 * session on each of those paths, so the sweep comes after it.
 */
internal suspend fun WebTransportSessionCore.runApp(
    connect: RawStream.Both,
    pool: BufferPool,
    config: TransportConfig,
    block: suspend (WebTransportSessionControl) -> Unit,
): WebTransportSessionEnd =
    try {
        run(connect, pool, config, block)
    } finally {
        streams.sweep()
    }

private suspend fun WebTransportSessionCore.readCapsules(reader: ConnectStreamReader) {
    try {
        while (true) {
            when (val read = reader.next()) {
                ConnectRead.Drain -> drained(DrainBy.PeerSession)
                is ConnectRead.Over -> {
                    val settled = settle(read.end)
                    // The first end wins; a violation that did end the session and is the connection's error closes the connection.
                    val end = read.end
                    if (settled == Settled.Won && end is WebTransportSessionEnd.PeerViolated) {
                        end.violation.connectionError()?.let { table.escalate(it) }
                    }
                    return
                }
            }
        }
    } finally {
        reader.release()
    }
}

private suspend fun blockEnd(
    block: suspend (WebTransportSessionControl) -> Unit,
    control: WebTransportSessionControl,
): WebTransportSessionEnd =
    try {
        block(control)
        WebTransportSessionEnd.ByLocal(WebTransportClose.Clean)
    } catch (cancelled: CancellationException) {
        WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.Cancelled)
    } catch (thrown: Throwable) {
        WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.HandlerFailed(thrown))
    }

// Writes WT_DRAIN_SESSION once when asked, until the session ends; an end seen first wins, so no drain follows a close.
private suspend fun WebTransportSessionCore.writeUntilEnded(wire: ControlWire): WebTransportSessionEnd {
    var drain = DrainWrite.Owed
    while (true) {
        val next =
            select {
                ended.onAwait { OwnerStep.End(it) }
                when (drain) {
                    DrainWrite.Owed -> drainAsked.onAwait { OwnerStep.Drain }
                    DrainWrite.Written -> Unit
                }
            }
        when (next) {
            is OwnerStep.End -> return next.end
            OwnerStep.Drain -> {
                drain = DrainWrite.Written
                when (val refused = wire.drain()) {
                    WireWrite.Taken -> Unit
                    is WireWrite.Refused -> settle(refused.end)
                }
            }
        }
    }
}

private enum class DrainWrite { Owed, Written }

private sealed interface OwnerStep {
    data object Drain : OwnerStep

    class End(
        val end: WebTransportSessionEnd,
    ) : OwnerStep
}
