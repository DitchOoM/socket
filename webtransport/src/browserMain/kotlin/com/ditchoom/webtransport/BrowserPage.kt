package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.CancellationException

// What js and wasmJs each say in their own interop of the page's `WebTransport` object. Everything the library decides is in common code above
// it. Every call that waits may be cancelled, and throws nothing else than its cancellation or [BrowserRejected].

/** A promise of the page's was rejected: [why]. */
internal class BrowserRejected(
    val why: BrowserStreamRejection,
) : Exception()

/** What the page says of a session it saw closed: the code and the reason of the close. */
internal class BrowserClosed(
    val code: UInt,
    val reason: String,
)

/** The page's `WebTransport` object, once it is ready. */
internal interface BrowserPage {
    /** What the server chose of the offered subprotocols (`protocol`). */
    val subprotocol: WebTransportSubprotocol

    val bidi: BrowserIncoming<BrowserBidi>
    val uni: BrowserIncoming<BrowserReader>

    /** Waits for the session's clean close; any throw but a cancellation is a session the browser lost. */
    suspend fun closed(): BrowserClosed

    /** Waits until the server asked for a drain (`draining`); for ever in a browser that has none. */
    suspend fun draining()

    suspend fun openBidi(): BrowserBidi

    suspend fun openUni(): BrowserWriter

    fun close(
        code: UInt,
        reason: String,
    )
}

/** The streams of one kind that the peer opens. A call that is cancelled leaves the stream it waited for to the next one. */
internal interface BrowserIncoming<out S> {
    suspend fun next(): BrowserArrival<S>
}

internal sealed interface BrowserArrival<out S> {
    class Stream<S>(
        val stream: S,
    ) : BrowserArrival<S>

    /** The browser has no more. */
    data object NoMore : BrowserArrival<Nothing>
}

/** A bidirectional stream as the page has it. */
internal class BrowserBidi(
    val writer: BrowserWriter,
    val reader: BrowserReader,
)

/** The page's writer of one stream. */
internal interface BrowserWriter {
    /** Hands the page all of [bytes], which are not moved, and waits until it took them. A call that is cancelled has handed them over all the same. */
    suspend fun write(bytes: ReadBuffer)

    /** Ends the direction behind what was written. */
    suspend fun close()

    /** Resets the direction with [code]; what is still queued is dropped. */
    fun abort(code: UInt)
}

/** The page's reader of one stream. */
internal interface BrowserReader {
    /** The next bytes the peer sent. A call that is cancelled leaves them to the next one. */
    suspend fun read(): BrowserChunk

    /** Asks the peer to stop sending, with [code]. */
    fun cancel(code: UInt)
}

internal sealed interface BrowserChunk {
    class Bytes(
        val bytes: ReadBuffer,
    ) : BrowserChunk

    /** The peer finished. */
    data object Done : BrowserChunk
}

/**
 * The read of a page's reader that is under way, as its promise [P]. One whose caller left stays for the next caller: a second `read()` would be
 * given what comes after it, and what it brings would be nobody's. JavaScript has one thread, so the state is not shared.
 */
internal class PendingRead<P : Any>(
    private val begin: () -> P,
) {
    private sealed interface State<out P> {
        data object None : State<Nothing>

        class Under<P>(
            val way: P,
        ) : State<P>
    }

    private var state: State<P> = State.None

    /** What [await] makes of the read under way, or of a new one; it throws what [await] does. */
    suspend fun <R> taken(await: suspend (P) -> R): R {
        val way =
            when (val now = state) {
                is State.Under -> now.way
                State.None -> begin().also { state = State.Under(it) }
            }
        val came =
            try {
                await(way)
            } catch (left: CancellationException) {
                throw left
            } catch (rejected: Throwable) {
                state = State.None
                throw rejected
            }
        state = State.None
        return came
    }
}
