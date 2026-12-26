package com.ditchoom.http.okhttp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.client.HttpContent
import com.ditchoom.io.Lent
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.TransferTotal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer
import java.io.IOException

// The two edges where our buffers meet Okio's. Okio's segments are byte arrays, so every byte is copied once, from our buffer's memory
// straight into the segment (a NIO view of it, no array of ours in between) and the other way round.

/** The most one write of a request body hands to the connection: a piece, so a slow server holds the writer back after each. */
private const val PIECE: Int = 16 * 1024

/** Moves what [lent] has into [into]: one copy into Okio's own segments. [lent] is spent. */
internal fun absorb(
    lent: Lent,
    into: Buffer,
) {
    val kept: ByteSegments = lent.retain()
    try {
        kept.forEachRun { run -> into.absorb(run) }
    } finally {
        kept.close()
    }
}

private fun Buffer.absorb(run: ReadBuffer) {
    val count = run.remaining()
    if (count == 0) return
    if (run is BaseJvmBuffer) {
        val view = run.byteBuffer.duplicate()
        view.limit(run.limit())
        view.position(run.position())
        write(view)
        run.position(run.limit())
    } else {
        // A buffer that is not NIO-backed cannot be shown to Okio as a view: copied through an array.
        @Suppress("NoByteArrayInProd") // Okio's Buffer.write(ByteArray): a ReadBuffer with no ByteBuffer behind it
        val bytes = run.readByteArray(count)
        write(bytes)
    }
}

/** Fills as much of [into] as it has room for from [source], at most [most] bytes; answers how many. */
private fun fill(
    into: WriteBuffer,
    source: Buffer,
    most: Long,
): Int {
    val count = minOf(most, into.remaining().toLong(), source.size).toInt()
    if (count == 0) return 0
    if (into is BaseJvmBuffer) {
        val view = into.byteBuffer.duplicate()
        view.position(into.position())
        view.limit(into.position() + count)
        val got = source.read(view)
        into.position(into.position() + got)
        return got
    }
    @Suppress("NoByteArrayInProd") // Okio's Buffer.readByteArray: a WriteBuffer with no ByteBuffer behind it
    val bytes = source.readByteArray(count.toLong())
    into.writeBytes(bytes, 0, bytes.size)
    return count
}

/**
 * The content of an OkHttp request body as the HTTP client's streamed content: the app's own `writeTo` runs on [callThreads], in the
 * coroutine that the client gives the content, and each write of it waits (on that thread, never on a connection's) until the connection has
 * taken the bytes: a slow server holds the app's writer back, and nothing is held whole. What the app's `writeTo` throws is kept in [failure]
 * and ends the call.
 */
internal fun streamedFrom(
    body: RequestBody,
    contentType: String,
    failure: BodyFailure,
    started: () -> Unit,
    ended: (Long) -> Unit,
): HttpContent.Streamed {
    val length = body.contentLength()
    val total = if (length >= 0) TransferTotal.Known(length.bytes) else TransferTotal.Unknown
    return HttpContent.streamed(contentType, total) {
        val lane = this
        started()
        val closed = CompletableDeferred<Unit>()
        val counting = LaneSink(failure, closed) { source, count -> lane.take(source, count) }
        val buffered = counting.buffer()
        try {
            body.writeTo(buffered)
            if (!body.isDuplex()) buffered.close()
        } catch (e: Exception) {
            failure.threw(e)
            when (counting.lane) {
                // The app stopped in the middle: the call ends, or a content of no known length would look whole to the server.
                LaneSink.Lane.Takes -> throw if (e is IOException) e else IOException(e)
                // The connection stopped taking it: a call whose server answered is still that answer.
                LaneSink.Lane.Refused -> closed.complete(Unit).let { }
            }
        }
        if (body.isDuplex()) closed.await()
        ended(counting.written)
    }
}

/** Writes [count] bytes of [source] to this body's connection, a piece at a time, each waited for. */
private fun com.ditchoom.http.client.RequestBody.take(
    source: Buffer,
    count: Long,
) {
    var left = count
    while (left > 0) {
        var wrote = 0
        val piece = minOf(left, PIECE.toLong())
        val outcome = runBlocking { write { wrote = fill(this, source, piece) } }
        outcome.fold({ }, { throw endFailure(it) })
        if (wrote == 0) throw IOException("the connection took no bytes")
        left -= wrote
    }
}

private fun endFailure(why: Failure): IOException = ioFailure(why, Sent.Maybe)

/** An Okio sink that hands what it is given to [take]; its [write] returns when the connection has the bytes. */
private class LaneSink(
    private val failure: BodyFailure,
    private val closed: CompletableDeferred<Unit>,
    private val take: (Buffer, Long) -> Unit,
) : Sink {
    enum class Lane { Takes, Refused }

    var written: Long = 0
        private set

    /** Whether the connection took all it was given so far. */
    var lane: Lane = Lane.Takes
        private set

    override fun write(
        source: Buffer,
        byteCount: Long,
    ) {
        when (val held = failure.held()) {
            BodyFailure.Held.Nothing -> Unit
            is BodyFailure.Held.By -> throw IOException("the request body was cut", held.error)
        }
        try {
            take(source, byteCount)
        } catch (e: IOException) {
            lane = Lane.Refused
            throw e
        }
        written += byteCount
    }

    override fun flush() = Unit

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {
        closed.complete(Unit)
    }
}

/** What the app's own request body threw, if it threw: the first throw is kept. */
internal class BodyFailure {
    sealed interface Held {
        object Nothing : Held

        class By(
            val error: Throwable,
        ) : Held
    }

    private val state =
        java.util.concurrent.atomic
            .AtomicReference<Held>(Held.Nothing)

    fun threw(error: Throwable) {
        state.compareAndSet(Held.Nothing, Held.By(error))
    }

    fun held(): Held = state.get()
}
