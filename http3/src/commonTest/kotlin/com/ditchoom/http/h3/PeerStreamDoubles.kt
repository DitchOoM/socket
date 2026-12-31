@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.webtransport.run
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

// Test doubles for a peer-initiated stream that misbehaves after its first bytes, shared by the client
// (Http3ConnectionTests) and server (Http3ServerConnectionTests) suites: the router hands such a stream
// on by its prefix, and what the handler then does with it — resets it, closes it, leaks what it was
// buffering — is the behaviour under test; or that goes quiet for longer than a read deadline and then
// speaks again, which is ordinary for a QPACK stream and must not kill its reader. Each double is a
// transport OwnedStream the 5.0 fakes in QuicFakes present as a QuicReceiveStream / QuicStream.

/** The peer's view of a stream this endpoint was handed: what, if anything, the endpoint did to it. */
internal sealed interface Disposition {
    /** Still open at both ends. */
    data object Open : Disposition

    /** Closed with nothing to report: STOP_SENDING carrying `H3_NO_ERROR`, or the endpoint's FIN. */
    data object Closed : Disposition

    /** RESET_STREAM or STOP_SENDING carrying [errorCode]: the peer learns the stream was abandoned. */
    data class Reset(
        val errorCode: Long,
    ) : Disposition
}

/** What a [StalledStream]'s reads do once its prefix has been delivered. */
internal sealed interface ThenPeer {
    /** Says nothing: every read parks until its deadline and expires with `TimeoutCancellationException`. */
    data object StaysSilent : ThenPeer

    /** Resets the stream: the read answers the peer's RESET_STREAM. */
    data object Resets : ThenPeer
}

/**
 * Delivers [prefix] on the first read (when non-empty), then does what [then] says — by default stalls:
 * every later read parks until its deadline, which the 5.0 fake answers as the core does, with
 * `DeadlinePassed`. A scripted double that ignored the deadline could not reproduce a deadline defect at
 * all. Under `runTest` the stall is virtual time. The first stop, reset or close wins — it is the one the
 * peer sees.
 *
 * The prefix travels as one chunk allocated from [chunks] **up front**, so a test can hand the stream a
 * [BufferPool]'s buffer and count it out of that pool before the endpoint under test even exists: once
 * the endpoint is done with the stream, [outstanding] says whether the chunk came back (#496).
 */
internal class StalledStream(
    prefix: List<Int>,
    chunks: BufferFactory = FixtureBuffers,
    private val then: ThenPeer = ThenPeer.StaysSilent,
) : OwnedStream,
    PeerSees {
    private val script = ArrayDeque<Outcome<ReadBuffer, Failure>>()
    var disposition: Disposition = Disposition.Open
        private set

    init {
        if (prefix.isNotEmpty()) {
            val buf = chunks.allocate(prefix.size.bytes)
            for (b in prefix) buf.writeByte(b.toByte())
            buf.resetForRead()
            script.addLast(Outcome.ok(buf))
        }
    }

    override val isOpen: Boolean get() = disposition is Disposition.Open
    override val readPolicy: Deadline = Deadline.Within(15.seconds)
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> {
        script.removeFirstOrNull()?.let { return it }
        return when (val then = then) {
            ThenPeer.StaysSilent -> withTimeout(deadline) { awaitCancellation() }
            ThenPeer.Resets -> Outcome.failed(End.PeerReset(EndCode.None))
        }
    }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val n = buffer.remaining()
        repeat(n) { buffer.readByte() }
        return WriteResult.Wrote.of(n, 0)
    }

    override suspend fun close() {
        if (disposition is Disposition.Open) disposition = Disposition.Closed
    }

    override fun stopped(code: Long) {
        if (disposition is Disposition.Open) {
            disposition =
                if (code == Http3ErrorCode.NO_ERROR) Disposition.Closed else Disposition.Reset(code)
        }
    }

    override fun reset(code: Long) {
        if (disposition is Disposition.Open) disposition = Disposition.Reset(code)
    }

    override fun finished() {
        if (disposition is Disposition.Open) disposition = Disposition.Closed
    }
}

/**
 * How a scripted peer stream's reads end, in the transport's terms: [End.PeerFinished] is the peer's FIN
 * and nothing else, and a connection that goes away under a stream the peer never finished answers the
 * connection's end from the read ([PeerConnectionGone], which the 5.0 fake answers as `ConnectionEnded`).
 */
internal sealed interface StreamEnding {
    /** The peer FINs the stream: the read returns [End.PeerFinished]. */
    data object PeerFin : StreamEnding

    /** The connection ends with the stream unfinished: the read answers the connection's [end]. */
    data class ConnectionGone(
        val end: QuicConnectionEnd = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError),
    ) : StreamEnding

    /** The read that reaches this ending: returns End, or raises the connection's end. */
    fun read(): Outcome<ReadBuffer, Failure> =
        when (this) {
            PeerFin -> Outcome.failed(End.PeerFinished)
            is ConnectionGone -> throw PeerConnectionGone(end)
        }
}

/**
 * A **conformant** peer critical stream: delivers [prefix], then stays open — silent, unfinished — for
 * [openFor], and then [endsWith], by default the connection going away under it.
 *
 * This is what RFC 9114 §6.2.1 and RFC 9204 §4.2 require of a control or QPACK instruction stream: "The
 * sender MUST NOT close the control stream", "The sender MUST NOT close either of these streams". A
 * double that delivers its bytes and then FINs is scripting a peer that violates that rule, and both
 * roles say so with `H3_CLOSED_CRITICAL_STREAM`, which then wins the race to be the connection's error
 * and hides whatever the test was actually about. Use this wherever a critical stream is scenery rather
 * than the subject. Under `runTest` the wait is virtual time and costs nothing.
 */
internal class OpenCriticalStream(
    prefix: List<Int>,
    private val openFor: Duration = CONNECTION_LIFETIME,
    chunks: BufferFactory = FixtureBuffers,
    private val endsWith: StreamEnding = StreamEnding.ConnectionGone(),
) : OwnedStream {
    private val script = ArrayDeque<Outcome<ReadBuffer, Failure>>()
    var closed = false
        private set

    init {
        if (prefix.isNotEmpty()) {
            val buf = chunks.allocate(prefix.size.bytes)
            for (b in prefix) buf.writeByte(b.toByte())
            buf.resetForRead()
            script.addLast(Outcome.ok(buf))
        }
    }

    override val isOpen: Boolean get() = !closed
    override val readPolicy: Deadline = Deadline.Within(15.seconds)
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    // Honours the deadline, so a reader that wrongly armed one on a critical stream still fails here rather
    // than being quietly tolerated.
    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
        withTimeout(deadline) {
            script.removeFirstOrNull() ?: run {
                delay(openFor)
                endsWith.read()
            }
        }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val n = buffer.remaining()
        repeat(n) { buffer.readByte() }
        return WriteResult.Wrote.of(n, 0)
    }

    override suspend fun close() {
        closed = true
    }

    private companion object {
        /** How long [OpenCriticalStream] models "the life of the connection" — longer than any scripted test's timeline. */
        val CONNECTION_LIFETIME: Duration = 1.hours
    }
}

/**
 * A [BufferPool] over a [TrackingBuffers] factory, with the library's own default sizing. The factory counts every buffer it
 * allocates and every buffer that is freed (a pool frees what it has no room to keep), so a buffer is out exactly when it is
 * neither freed nor resting in the pool: [outstanding] is exact however many buffers the pool has been asked to keep.
 */
internal class CountedPool(
    val buffers: TrackingBuffers = TrackingBuffers(),
    val pool: BufferPool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = buffers),
) {
    /** Buffers this pool has handed out that no one has given back. */
    fun outstanding(): Int = buffers.outstandingIn(pool)

    /** The pool emptied and every buffer still out given back: the end of a test that owns this pool. */
    fun release() {
        pool.trim()
        buffers.releaseAll()
    }
}

/**
 * A [CountedPool] the end of the test gives back: wasm's linear memory is not garbage collected, and the pool keeps the
 * buffers it was given until it is cleared. The background scope is cancelled after the test body and every child of it have
 * finished.
 */
internal fun TestScope.countedPool(counted: CountedPool = CountedPool()): CountedPool {
    backgroundScope.coroutineContext[Job]!!.invokeOnCompletion { counted.release() }
    return counted
}

/** Buffers of this factory that were allocated for [pool] and are neither freed nor resting in it. */
internal fun TrackingBuffers.outstandingIn(pool: BufferPool): Int = live.size - pool.stats().currentPoolSize

/**
 * Delivers [first], then stays silent for [silence] before delivering [afterSilence], then ends.
 *
 * Unlike a scripted double this **honours the deadline** — a double that ignored it could not reproduce a
 * deadline defect at all.
 * Under `runTest` the silence is virtual time, so the test is deterministic and instant.
 *
 * [readToEnd] is the reader's survival witness: it turns true on the read that lies on the far side of
 * the silence — the one this stream answers with [End.PeerFinished] — and a reader whose deadline expired
 * inside the silence never gets there.
 *
 * [stayOpenFor] delays that end without moving the witness, and [endsWith] is what the end is. A
 * **critical** stream — a control or QPACK instruction stream, whose FIN is itself a connection error
 * (RFC 9114 §6.2.1, RFC 9204 §4.2) — passes [StreamEnding.ConnectionGone], so a test about something
 * else does not script a peer committing that violation. The default, a FIN as soon as the reader comes
 * back, is right for a GREASE or reserved stream.
 */
internal class SilentThenSpeakingStream(
    private val first: List<Int>,
    private val silence: Duration,
    private val afterSilence: List<Int>,
    private val stayOpenFor: Duration = Duration.ZERO,
    private val endsWith: StreamEnding = StreamEnding.PeerFin,
) : OwnedStream {
    private var stage = 0
    var closed = false
        private set

    /** True once the reader came back for the read past [silence] — the one answered with end-of-stream. */
    var readToEnd = false
        private set

    override val isOpen: Boolean get() = !closed
    override val readPolicy: Deadline = Deadline.Within(15.seconds)
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
        withTimeout(deadline) {
            when (stage++) {
                0 -> chunk(first)
                1 -> {
                    delay(silence)
                    chunk(afterSilence)
                }
                else -> {
                    readToEnd = true
                    delay(stayOpenFor)
                    endsWith.read()
                }
            }
        }

    private fun chunk(bytes: List<Int>): Outcome<ReadBuffer, Failure> {
        val buf = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return Outcome.ok(buf)
    }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val n = buffer.remaining()
        repeat(n) { buffer.readByte() }
        return WriteResult.Wrote.of(n, 0)
    }

    override suspend fun close() {
        closed = true
    }
}
