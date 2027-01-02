@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.webtransport

import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.startOwed
import com.ditchoom.io.toldItsEnd
import com.ditchoom.io.within
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * A [WebTransportSession] backed by the browser `WebTransport` object, its [page]. The browser does HTTP/3 itself, so this source set pulls
 * neither http3 nor quic. Within-session multiplexing (many streams and datagrams over one session) is fully present; the browser pools
 * connections transparently ([BrowserPooling]) and exposes none to hold.
 *
 * The browser opens the session only after `ready`, and its datagram streams are then always there: always negotiated.
 */
@OptIn(InternalSocketApi::class) // the browser object is the one implementer outside :http3
internal class BrowserWebTransportSession(
    private val page: BrowserPage,
    override val datagrams: Datagrams.OnePeer,
    private val config: TransportConfig,
) : WebTransportSession {
    override val bufferFactory: BufferFactory get() = config.bufferFactory

    override val clock: Clock get() = config.clocks.monotonic

    // JavaScript runs on one event loop, so plain vars are safe here.
    private val scope = CoroutineScope(SupervisorJob())

    /** Where the page makes streams: it goes on when the caller of an open leaves, and is over with the page's answer. */
    private val making = CoroutineScope(SupervisorJob())
    private val ended = CompletableDeferred<End>()
    private val drainAsked = CompletableDeferred<Unit>()
    private val finishes = BrowserFinishes()

    /** What a report calls this session. */
    private val at: Where.Link = LinkNames.next("webtransport")

    /** Whether a close in order came to its limit with a finish the page had not answered. */
    private var cutAtLimit = false

    init {
        // The page is watched whether or not anybody waits for the end: a stream's end is the session's.
        scope.launch {
            try {
                val closed = page.closed()
                finish(End.PeerClosed(RawCode(closed.code.toLong()), PeerReason.of(closed.reason)))
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Only a close resolves `closed`: a page that rejects it lost the session.
                finish(End.Lost(LossKind.Other))
            }
        }
        scope.startOwed(
            begins = Begins.WhileActive,
            work = {
                try {
                    page.draining()
                    drainAsked.complete(Unit)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    // The page lost the session, which its end says.
                }
            },
        ) { } // Nobody is left waiting: awaitDrain waits for the session's end too.
    }

    override val protocol: WebTransportProtocol get() = page.protocol

    override suspend fun awaitEnd(): End = ended.await()

    override suspend fun awaitDrain(): Outcome<Unit, End> =
        select {
            drainAsked.onAwait { Outcome.Ok }
            ended.onAwait { Outcome.failed(it) }
        }

    override suspend fun open(wait: Deadline): Outcome<WebTransportStream, StreamNotOpened> =
        opened(wait, { it.unwanted() }) { BrowserBidiStream(page.openBidi(), ended, finishes) }

    override suspend fun openUni(wait: Deadline): Outcome<WebTransportSendStream, StreamNotOpened> =
        opened(wait, { it.unwanted() }) { BrowserSendStream(page.openUni(), ended, finishes = finishes) }

    // The browser creates a stream once the peer's stream limit has room; a session that ended answers the open with its end. An open whose
    // caller left, or ran out of time, cannot be taken back: the stream the page makes for it is [unwanted].
    private suspend fun <S : Any> opened(
        wait: Deadline,
        unwanted: (S) -> Unit,
        create: suspend () -> S,
    ): Outcome<S, StreamNotOpened> {
        val made = making.async(start = CoroutineStart.UNDISPATCHED) { create() }
        return try {
            when (val stream = withTimeoutOrNull(wait.toDuration()) { made.await() }) {
                null -> Outcome.failed(StreamNotOpened.DeadlinePassed).also { made.givenUp(unwanted) }
                else -> Outcome.ok(stream)
            }
        } catch (c: CancellationException) {
            made.givenUp(unwanted)
            throw c
        } catch (_: Throwable) {
            when (val end = withTimeoutOrNull(wait.toDuration()) { ended.await() }) {
                null -> Outcome.failed(StreamNotOpened.DeadlinePassed)
                else -> Outcome.failed(StreamNotOpened.ConnectionEnded(end))
            }
        }
    }

    /** Nobody waits for this stream any more: once the page made it, now or later, [unwanted] ends it. */
    private fun <S : Any> Deferred<S>.givenUp(unwanted: (S) -> Unit) {
        making.launch(start = CoroutineStart.UNDISPATCHED) {
            val stream =
                try {
                    await()
                } catch (_: Throwable) {
                    return@launch // The page made none.
                }
            unwanted(stream)
        }
    }

    override suspend fun acceptEach(each: suspend (WebTransportStream) -> Unit): End =
        accepting(page.bidi, each, { BrowserBidiStream(it, ended, finishes) }) { stream, how -> stream.leave(how) }

    override suspend fun acceptUniEach(each: suspend (WebTransportReceiveStream) -> Unit): End =
        accepting(page.uni, each, { BrowserReceiveStream(it, ended) }) { stream, _ -> stream.leave() }

    /**
     * Hands every stream the peer opens to [each], each in a child coroutine, in the order they arrive; [leave] ends the stream as its block
     * ended. Answers the session's end once the browser has no more streams and every block is over.
     */
    private suspend fun <P, S : Any> accepting(
        from: BrowserIncoming<P>,
        each: suspend (S) -> Unit,
        made: (P) -> S,
        leave: suspend (S, WorkEnd) -> Unit,
    ): End {
        coroutineScope {
            while (true) {
                val stream =
                    when (val came = next(from)) {
                        is BrowserArrival.Stream -> made(came.stream)
                        BrowserArrival.NoMore -> break
                    }
                // Always: the stream is out of the browser's hands, and only its block's end ends it.
                startOwed(begins = Begins.Always, work = { toldItsEnd({ leave(stream, it) }) { each(stream) } }) { }
            }
        }
        return ended.await()
    }

    /** The peer's next stream; none when the session ended under the wait: its end says how. */
    private suspend fun <P> next(from: BrowserIncoming<P>): BrowserArrival<P> =
        try {
            from.next()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            BrowserArrival.NoMore
        }

    override suspend fun close(
        code: CloseCode,
        within: Duration,
    ): ShutdownReport = closeWith(WebTransportAppErrorCode.from(code), "", within)

    override suspend fun close(
        code: CloseCode,
        text: WebTransportCloseText,
        within: Duration,
    ): ShutdownReport = closeWith(WebTransportAppErrorCode.from(code), text.text(), within) // read now, before the caller may leave

    private suspend fun closeWith(
        code: WebTransportAppErrorCode,
        reason: String,
        within: Duration,
    ): ShutdownReport {
        // On the session's own scope: a caller that leaves does not take the close with it.
        making.async(start = CoroutineStart.UNDISPATCHED) { finish(within, code, reason) }.await().let { }
        return when (val left = leftAs()) {
            // May it say Confirmed? Never in a browser: the WebTransport API shows no acknowledgement of what was written, only that `closed` settled.
            LeftAs.InOrder -> handedOver()
            is LeftAs.CutShort -> shutdownReportOf(listOf(WebTransportSessionCut(at, left.why)))
        }
    }

    override suspend fun abort(code: CloseCode) {
        closeNow(WebTransportAppErrorCode.from(code), "").let { }
    }

    override suspend fun abort(
        code: CloseCode,
        text: WebTransportCloseText,
    ) {
        closeNow(WebTransportAppErrorCode.from(code), text.text()).let { }
    }

    /** What the ended session is in a report. */
    private suspend fun leftAs(): LeftAs {
        val end = ended.await()
        return when {
            cutAtLimit -> LeftAs.CutShort(UnfinishedWhy.LimitReached)
            end is End.Lost || end is End.PeerReset -> LeftAs.CutShort(UnfinishedWhy.PeerGone(end))
            else -> LeftAs.InOrder
        }
    }

    private sealed interface LeftAs {
        data object InOrder : LeftAs

        class CutShort(
            val why: UnfinishedWhy,
        ) : LeftAs
    }

    /**
     * Closes the session in order: the finishes under way are waited for, at most [within], as a page's close cuts every stream it has.
     * What the page has not answered by then is cut, and it does not say how much of it arrived.
     */
    internal suspend fun finish(
        within: Duration,
        code: WebTransportAppErrorCode = WebTransportAppErrorCode.None,
        reason: String = "",
    ): Closing {
        val waited = clock.within(within, elapsed = { Waited.LimitReached }) { finishes.awaitNone().let { Waited.Answered } }
        val closing = closeNow(code, reason)
        if (closing === Closing.Begun && waited == Waited.LimitReached) cutAtLimit = true
        return closing
    }

    private enum class Waited { Answered, LimitReached }

    /** What [closeNow] found. */
    internal sealed interface Closing {
        /** The session was running, and this call closed it. */
        data object Begun : Closing

        /** It had ended with [end]. */
        class OverBefore(
            val end: End,
        ) : Closing
    }

    /** The page's own close, at once: it cuts every stream the session has. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun closeNow(
        code: WebTransportAppErrorCode = WebTransportAppErrorCode.None,
        reason: String = "",
    ): Closing {
        if (ended.isCompleted) return Closing.OverBefore(ended.getCompleted())
        try {
            page.close(code.value, reason)
        } catch (_: Throwable) {
            // The page's object is over already: only what it held is ended here.
        }
        finish(End.WeClosed(code.end))
        return Closing.Begun
    }

    /** The session ended as [end] says; the first end stays. */
    private fun finish(end: End) {
        if (ended.complete(end)) scope.cancel()
    }
}

/** The port [url] names, or the one `https` defaults to. */
internal fun urlPort(url: String): Port {
    val authority = url.substringAfter("://").substringBefore('/').substringBefore('?')
    val named = authority.substringAfterLast(':', "").takeIf { it.all(Char::isDigit) }
    return named?.toIntOrNull()?.takeIf { it in 1..65535 }?.let { Port(it) } ?: Port(443)
}
