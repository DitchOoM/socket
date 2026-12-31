@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.FieldRules
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.TrailersNotSent
import com.ditchoom.http.Unsupported
import com.ditchoom.http.trailersNotSent
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.SendStream
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferTotal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The content of a request, written while the response may already be read: every [SendStream] verb, each returning once the connection let
 * go of the bytes, so a slow server holds the writer back and nothing is queued or copied. [closeWrite] ends it, and so does the return of
 * the block it was lent to. A server that answers "no" (a 4xx or 5xx) part way ends it: the next write fails with the end.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface RequestBody : SendStream {
    /** How far this content has come. */
    public val upload: TransferProgress

    /**
     * Ends our direction after every byte written: END_STREAM on HTTP/2 and HTTP/3, the chunked content's last chunk or the connection's
     * end on HTTP/1.1. Its failures are those of a write: the exchange or the connection [com.ditchoom.outcome.End]ed first, or the wait passed.
     */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed>

    /**
     * Ends the content with a trailing field section after every byte written, and answers when the connection took [trailers] (they are the
     * caller's again then). A field a trailer may not carry is [FieldNotAllowed]. HTTP/1.1 carries trailers only after content whose size was
     * not declared: with a known size this is [Unsupported], and the content is still to be ended with [closeWrite].
     */
    public suspend fun closeWrite(trailers: Fields): Outcome<Unit, TrailersNotSent>

    /**
     * Ends the call because the source of the content failed for [why] (a file that cannot be read, a stream that broke): the call's result is
     * `NoResponse(why)`, not a [LengthMismatch] for the bytes that were not written, and nothing is thrown. Whatever was written is cut off.
     * Use it where the block would otherwise return early.
     */
    public fun fail(why: Failure): Nothing
}

/** The way a streamed request's bytes take: what its writer lends, given to whichever connection carries the attempt. */
internal class Outflow(
    memory: BufferFactory,
    val clock: Clock,
    private val tracking: CallMeter,
    /** What the content's size was declared as. */
    val total: TransferTotal,
) : StreamEnder {
    val pipe = TunnelPipe(memory, clock, PIECE)

    /** Completed when a connection first asked for the content: until then nothing was written, and the call may move to another. */
    private val asked = CompletableDeferred<Unit>()
    private val on = AtomicReference<Placement>(NotPlaced)
    private val lease = AtomicReference(0L)
    private val trailers = AtomicReference<Fields>(Fields.Empty)
    private val trailersTaken = CompletableDeferred<Outcome<Unit, TrailersNotSent>>()

    /** What a connection answered to an offer. */
    sealed interface LastOffer {
        object Taken : LastOffer

        object NoRoom : LastOffer
    }

    // Lane only: what the connection answered to the last thing it was offered.
    private var lastOffer: LastOffer = LastOffer.Taken
    private var finished = false

    /** The server's time ([Placement.serversTime]) when the writer last lent a piece; meaningful while [isLentOut]. */
    val pendingSince = AtomicLong(0)

    /** Whether the writer waits for the connection to let go of what it lent: the server is not taking it. */
    val isLentOut: Boolean get() = pipe.isLentOut()

    /** Lane only: whether the whole content, its end too, was taken by the connection. */
    val isFinished: Boolean get() = finished

    /** Lane only: whether the connection had no room for a piece the writer lent: the peer is not taking it. */
    val isHeld: Boolean get() = lastOffer == LastOffer.NoRoom

    init {
        pipe.wakeWith(
            LaneWake {
                // The writer gave a piece: from now it waits for the connection, not for the writer.
                stamp()
                on.load().contentReady()
            },
        )
        pipe.endWith(this)
    }

    /** Whether nothing was asked of the writer yet. */
    val isUntouched: Boolean get() = !asked.isCompleted

    private fun stamp() {
        do {
            val at = on.load()
            pendingSince.store(at.serversTime(clock.now().raw).coerceAtLeast(1L))
            // Another attempt carries it since: its server has a time of its own.
        } while (on.load() !== at)
    }

    /** The attempt on [placement] carries the content from here. */
    fun carriedBy(
        placement: Placement,
        lease: Long,
    ) {
        this.lease.store(lease)
        on.store(placement)
        if (isLentOut) stamp()
    }

    suspend fun awaitAsked() = asked.await()

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** Offers [out] what the writer lent; [took] hears the bytes the connection took. */
    inline fun writeTo(
        out: ContentOutlet,
        took: (Long) -> Unit,
    ) {
        asked.complete(Unit)
        while (!finished) {
            lastOffer = LastOffer.Taken
            when (val step = pipe.takeOutbound()) {
                TunnelPipe.NONE -> return
                TunnelPipe.FINISH -> {
                    if (out.finish(trailers.load()) == Put.Full) {
                        lastOffer = LastOffer.NoRoom
                        return
                    }
                    finished = true
                    trailersTaken.complete(Outcome.Ok)
                }
                else -> {
                    // The connection may let go of the piece the moment it takes it: its size is read first.
                    val piece = byteSegmentsOf(step)
                    val size = piece.size.inWholeBytes
                    try {
                        if (out.piece(piece) == Put.Full) {
                            lastOffer = LastOffer.NoRoom
                            pipe.noRoom(step)
                            return
                        }
                    } catch (e: ContentLengthMismatch) {
                        // Refused, so it is the writer's still: the end that follows lets go of it.
                        pipe.noRoom(step)
                        throw e
                    }
                    took(size)
                }
            }
        }
    }

    /** No connection will take more of the content: what is held goes back, and the writer's next write fails with [end]. */
    fun over(end: End) {
        // The direction ends first: the writer of a piece that is let go of here finds it ended, and not that the piece went.
        pipe.endWrites(end)
        lastOffer = LastOffer.Taken
        trailersTaken.complete(Outcome.failed(TrailersNotSent.Ended(end)))
    }

    // ── the writer ───────────────────────────────────────────────────────────────────────────────────────────────

    override fun closed() = Unit

    /** A write that cannot be taken back ends the attempt, which makes the connection let go of its bytes. */
    override fun aborted() = on.load().cut(lease.load())

    override fun letGo(lent: ReadBuffer) = on.load().letGo(lent)

    suspend fun closeWrite(fields: Fields): Outcome<Unit, TrailersNotSent> {
        for (i in 0 until fields.size) {
            val name = fields.name(i)
            if (name.text.startsWith(':') || FieldRules.isConnectionSpecificName(name)) return Outcome.failed(FieldNotAllowed(name))
        }
        if (fields.size == 0) return pipe.closeWrite().fold({ Outcome.Ok }, { Outcome.failed(trailersNotSent(it)) })
        if (total is TransferTotal.Known && on.load() is Line) return Outcome.failed(Unsupported(HttpVersion.Http11))
        trailers.store(fields)
        return pipe.closeWrite().fold({ trailersTaken.await() }, { Outcome.failed(trailersNotSent(it)) })
    }

    // Said here and not only by the throw: a block that catches everything swallows that, and would go on as if its content were whole.
    private val givenUp = AtomicReference<Wrote>(Wrote.NotYet)

    /** [how] the writer's block went, or that it called [RequestBody.fail], whatever it did afterwards. */
    fun wrote(how: Wrote): Wrote = givenUp.load().let { if (it is Wrote.Failed) it else how }

    /** What the writer's block is given. */
    val body: RequestBody =
        object : RequestBody {
            override val upload: TransferProgress get() = tracking.upload
            override val writePolicy: Deadline get() = Deadline.UntilClosed
            override val scopedSends: ScopedSends get() = pipe.sends

            override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = pipe.closeWrite()

            override suspend fun closeWrite(trailers: Fields): Outcome<Unit, TrailersNotSent> = this@Outflow.closeWrite(trailers)

            override fun fail(why: Failure): Nothing {
                givenUp.store(Wrote.Failed(why))
                // Our direction ends here, before the connection hears of the cut: a finish after this is none, whichever of the two comes first.
                pipe.endWrites(CONTENT_GIVEN_UP)
                aborted()
                throw ContentFailed(why)
            }
        }

    private companion object {
        /** RFC 9113 section 4.2: no peer asks for less than this, so a piece of this size is never split by a frame. */
        const val PIECE = 16384

        /** What a write after [RequestBody.fail] answers. */
        val CONTENT_GIVEN_UP: End = End.WeClosed(EndCode.None)
    }
}

/** How a streamed request's writer went: still at it, done, or it threw. */
internal sealed interface Wrote {
    object NotYet : Wrote

    object All : Wrote

    class Threw(
        val error: Throwable,
    ) : Wrote

    /** It called [RequestBody.fail]: the source of the content failed for [why]. */
    class Failed(
        val why: Failure,
    ) : Wrote
}

/** What [RequestBody.fail] throws inside the writer's block: caught by the [Writer], never seen by the app. */
internal class ContentFailed(
    private val why: Failure,
) : Throwable() {
    override fun toString(): String = "ContentFailed($why)"
}

/** The coroutine that runs a streamed request's [write] beside the call, in the caller's own context. It never outlives the call: [end]. */
internal class Writer(
    private val outflow: Outflow,
    context: CoroutineContext,
    write: suspend RequestBody.() -> Unit,
) {
    private val how = AtomicReference<Wrote>(Wrote.NotYet)

    // Its own job, ended by the call and not by its caller's: a throw is the call's to rethrow, after the attempt was ended.
    private val job: Job =
        CoroutineScope(context + Job()).launch {
            try {
                outflow.awaitAsked()
                outflow.body.write()
                how.store(Wrote.All)
                if (wrote == Wrote.All) outflow.pipe.closeWrite().let { }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (_: ContentFailed) {
                // [RequestBody.fail] said why, and cut the attempt off.
            } catch (e: Throwable) {
                how.store(Wrote.Threw(e))
                outflow.aborted()
            }
        }

    val wrote: Wrote get() = outflow.wrote(how.load())

    /** The call is over: the writer is cancelled where it still writes, and gone when this returns, unless its code refuses to stop. Nothing it lent is with the connection then. */
    suspend fun end() {
        outflow.pipe.endWrites(CALL_OVER)
        job.cancel()
        withContext(NonCancellable) {
            // Code that refuses to stop is not waited for, but memory it lent is: whoever has it goes on when this returns.
            // The bound that passed needs no answer: the loop looks at what it would tell, and nothing is lent anew once the direction ended.
            do {
                outflow.clock.within(STOPS_WITHIN, { }) { job.join() }
            } while (!job.isCompleted && outflow.isLentOut)
        }
        // What the writes were built in goes back now, or as the connection lets go of the last of it.
        outflow.pipe.sends.close()
    }

    private companion object {
        val CALL_OVER: End = End.WeClosed(EndCode.None)

        /** How long a cancelled writer may take to stop before its call goes on without it. */
        val STOPS_WITHIN = 5.seconds
    }
}
