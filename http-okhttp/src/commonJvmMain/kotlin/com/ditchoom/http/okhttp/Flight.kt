package com.ditchoom.http.okhttp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Trailers
import com.ditchoom.http.api.HttpFailed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.HttpUrl
import okio.Buffer
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** What arrived first from the HTTP client: the answer's head, and either a content still to come or the whole of it. */
internal sealed interface Arrival {
    val head: ResponseHead

    /** A 2xx whose content is read as it arrives, from [Flight.pieces]. */
    class Streaming(
        override val head: ResponseHead,
    ) : Arrival

    /** Any other status: the content the client kept of it ([HttpFailed.content]), and whether that is all. */
    class Whole(
        override val head: ResponseHead,
        val content: Buffer,
        val kept: Kept,
    ) : Arrival
}

/** Whether the content kept of an answer is all of it, and if not, who left the rest out. */
internal enum class Kept { All, CutByServer, CutByClient }

/** A bound of the client's leaves out a byte at least, so the content is known to be longer than what was kept; one the server cut is not. */
private fun keptOf(content: Evidence): Kept =
    when {
        !content.truncated -> Kept.All
        content.originalSize.bytes > content.size -> Kept.CutByClient
        else -> Kept.CutByServer
    }

/**
 * One request to the HTTP client and its answer, in flight. One coroutine stays inside the client's block for as long as the answer's
 * content is read, because the client lends a response to a block only: it hands each piece to [pieces] and waits there until the app
 * has taken it, which is the back pressure. [cancel] ends that coroutine, and with it the stream (HTTP/2, HTTP/3) or the connection (HTTP/1.1).
 */
internal class Flight(
    scope: CoroutineScope,
    private val http: HttpClient,
    private val request: HttpRequest,
    private val url: HttpUrl,
    /** What a call that was cancelled or ran out of time throws. */
    private val canceled: () -> IOException,
    /** What the app's own request body threw, if it threw. */
    private val bodyFailure: BodyFailure,
) {
    private val arrival = CompletableFuture<Arrival>()
    val pieces = Channel<Buffer>(Channel.RENDEZVOUS)
    private val trailing = CompletableFuture<Headers>()
    private val job: Job = scope.launch(start = CoroutineStart.LAZY) { fly() }

    init {
        // By the coroutine's end, never by its body: a cancel before [start], or before a thread took it up, leaves a body that never runs.
        job.invokeOnCompletion { cause -> if (cause != null) over(canceled()) }
    }

    fun start() = job.start()

    /** Ends the call: its stream or connection goes, a read of the content throws, a wait for the head throws. */
    fun cancel() = job.cancel()

    /** Runs [then] once the call is over, however it ended. */
    fun afterEnd(then: () -> Unit) = job.invokeOnCompletion { then() }

    /** Waits, on the calling thread only, for the head of the answer. */
    fun awaitArrival(): Arrival =
        try {
            arrival.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted").apply { initCause(e) }
        }

    /** The trailers, once the content was read to its end (the caller reads them from [okhttp3.Response.trailers] after that). */
    fun awaitTrailers(): Headers =
        try {
            trailing.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted").apply { initCause(e) }
        }

    private suspend fun fly() {
        try {
            val result =
                http.send(request) {
                    val head = head.toHead(BufferFactory.managed())
                    // Nobody waits for the head any more (the call was cancelled before it arrived): leaving the block ends the stream.
                    if (arrival.complete(Arrival.Streaming(head))) {
                        val end =
                            body.readEach {
                                val piece = Buffer()
                                absorb(this, piece)
                                pieces.send(piece)
                            }
                        // The content ended: for a clean end the trailers are now there.
                        if (end == End.PeerFinished) {
                            trailing.complete(
                                when (val last = trailers()) {
                                    is Trailers.Received -> headersOf(last.fields)
                                    Trailers.None, Trailers.NotReached -> Headers.headersOf()
                                },
                            )
                        }
                    }
                }
            settle(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            over(if (e is IOException) e else IOException(e))
        }
    }

    private fun settle(result: HttpResult<Unit>) {
        when (result) {
            is HttpResult.Success -> {
                pieces.close()
                trailing.complete(Headers.headersOf())
            }
            is HttpFailed -> {
                val text = Buffer()
                result.content.writeTo { bytes, length -> text.write(bytes, 0, length) }
                arrival.complete(Arrival.Whole(result.head, text, keptOf(result.content)))
                trailing.complete(Headers.headersOf())
                pieces.close()
            }
            is HttpResult.Incomplete -> over(endedEarly(result.why))
            is HttpResult.NotSent -> over(failureOf(ioFailure(result.why, Sent.Never)))
            is HttpResult.NoResponse -> over(failureOf(noAnswer(result.why, url)))
        }
    }

    /** What the app's own request body threw wins over what that did to the call: it is the cause. */
    private fun failureOf(thrown: IOException): IOException =
        when (val held = bodyFailure.held()) {
            BodyFailure.Held.Nothing -> thrown
            is BodyFailure.Held.By -> if (held.error is IOException) held.error else IOException(held.error)
        }

    private fun over(why: IOException) {
        arrival.completeExceptionally(why)
        trailing.completeExceptionally(why)
        pieces.close(why)
    }
}

/** What the next blocking read of a flight's content came to. */
internal sealed interface Next {
    class Piece(
        val buffer: Buffer,
    ) : Next

    object Done : Next
}

/** The blocking read of a flight's content, for the thread of the app that reads the response (a thread of the app's, never a connection's). */
internal fun Flight.receive(): Next {
    val now = pieces.tryReceive()
    val got =
        if (now.isSuccess || now.isClosed) {
            now
        } else {
            try {
                runBlocking { pieces.receiveCatching() }
            } catch (e: InterruptedException) {
                cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted").apply { initCause(e) }
            }
        }
    return if (got.isClosed) {
        val cause = got.exceptionOrNull()
        if (cause == null) Next.Done else throw cause
    } else {
        Next.Piece(got.getOrThrow())
    }
}
