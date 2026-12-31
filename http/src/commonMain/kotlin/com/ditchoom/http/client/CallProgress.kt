@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.AnsweredLater
import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpAnswered
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferCallback
import com.ditchoom.sansio.TransferProgress
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The callback of [CallTracking.onState]. Not suspend, quick, and on no thread you may count on: it runs where the change was made. That is the
 * connection's thread for what the server does, the caller's for what the call does, and the canceller's for a cancel. A user interface is not to
 * be touched from it: hand the state to its thread.
 */
@ExperimentalHttpApi
public fun interface CallChange {
    /** [call] is in [state] now. The last call says how it is [CallState.Ended]. */
    public fun changed(
        call: CallProgress,
        state: CallState,
    )
}

/**
 * One call as [CallTracking.onState] shows it: the same object from the call's first state to its end, and after. Keep it and read it from any
 * thread, at your own pace: no read takes a lock. Each read is of its own moment: the call may have gone on between two of them.
 */
@ExperimentalHttpApi
public class CallProgress internal constructor(
    private val clock: Clock,
    private val change: CallChange,
    /** The request content: `sent`. Sent again (a redirect, a retry), it counts again. */
    public val upload: TransferProgress,
    /** The response content: `received`. */
    public val download: TransferProgress,
) {
    private val began = clock.now().raw

    /** State, connection, attempts and the time of the change in one word ([CallWord]), so that each change is one, whoever makes it. */
    private val word = AtomicLong(CallWord.of(CallWord.FOR_APP, CallWord.NO_CONNECTION, 0, 0, 0))

    /** How it was answered: written once, before the word says that it is over with that. */
    private val end = AtomicReference<CallState>(CallState.Queued.ForApp)

    // Written by who tells, one at a time.
    @Volatile
    private var called: TransferCallback = TransferCallback.Active

    /** How many changes the callback was not told of yet: who makes it more than none tells them all. */
    private val untold = AtomicInt(0)

    /** Of who tells: the state the callback was told last. Before the call begins, one it cannot begin with. */
    private var told: CallState = CallState.Ended.Cancelled

    /** What the call is doing. */
    public val state: CallState get() = stateOf(word.load())

    /** When it came into its [state], from the beginning of the call: two of them, one after the other, say how long a state took. */
    public val stateSince: Duration get() = (CallWord.time(word.load()) * MICROS_OF_ONE).microseconds

    /** How long the call has run; how long it ran, once it is over. */
    public val elapsed: Duration
        get() {
            val w = word.load()
            return if (CallWord.isEnded(w)) (CallWord.time(w) * MICROS_OF_ONE).microseconds else (clock.now().raw - began).nanoseconds
        }

    /**
     * How often the request was given to a connection: 0 while the first is waited for, more than 1 after a redirect or a request sent again, by
     * the client or by an interceptor. A dial that failed counts for none, and neither does an answer an interceptor had of its own.
     */
    public val attempts: Int get() = CallWord.attempt(word.load())

    /** The connection that carries it now; the last one, once it is over. */
    public val connection: CallConnection get() = CallWord.connection(word.load())

    /** Whether the callback is still told, was told the end, or threw and is not told any more. */
    public val callback: TransferCallback get() = called

    /** The call begins: the callback has it from here. */
    internal fun begins() = tell()

    // ── the caller ───────────────────────────────────────────────────────────────────────────────────────────────

    /** No connection has the call, and it waits as [code] says. Nothing the lane of an earlier attempt still says counts from here. */
    internal fun waits(code: Int) =
        move {
            if (code ==
                CallWord.code(it)
            ) {
                it
            } else {
                CallWord.of(code, CallWord.connectionCode(it), CallWord.attempt(it), CallWord.stamp(it), at())
            }
        }

    /** The call is given to a connection of [version]; [streams]: one it shares, on which it needs a stream. [sends]: it has content. */
    internal fun placed(
        version: HttpVersion,
        streams: Boolean,
        sends: Boolean,
    ) = move {
        val isNew = CallWord.code(it) == CallWord.CONNECTING
        val stamp = CallWord.stamp(it) + 1
        if (isNew && !streams) {
            // The dial is this attempt's own, and may fail: it counts, with its connection, once that is up ([started]).
            CallWord.of(CallWord.CONNECTING_PLACED, CallWord.connectionCode(it), CallWord.attempt(it), stamp, at())
        } else {
            val code = if (streams) CallWord.FOR_STREAM else asked(sends)
            CallWord.of(code, CallWord.connection(version, isNew), CallWord.attempt(it) + 1, stamp, at())
        }
    }

    /** What names the attempt that was [placed] last to its lane. */
    internal fun stamp(): Int = CallWord.stamp(word.load())

    /** The call has [result]. */
    internal fun answered(result: HttpResultOr<*, *>) = ends(howItEnded(result))

    /** The call has [outcome], and [status] is its answer's; 0 when none came and no interceptor named one. */
    internal fun answered(
        outcome: Outcome<*, *>,
        status: Int,
    ) = ends(
        outcome.fold(
            { CallState.Ended.Completed(if (status == 0) Status.Ok else Status(status)) },
            // AnsweredLater, AnsweredNo: what a status that is no success is, as an outcome.
            { why ->
                if (status != 0 &&
                    (why is AnsweredNo || why is AnsweredLater)
                ) {
                    CallState.Ended.Completed(Status(status))
                } else {
                    CallState.Ended.Failed(why)
                }
            },
        ),
    )

    /** The caller was cancelled. */
    internal fun cancelled() = over(CallWord.CANCELLED)

    /** The caller gets [error] in place of a result: a cancel, or what the application's own code threw. */
    internal fun threw(error: Throwable) = if (error is CancellationException) cancelled() else ends(CallState.Ended.Threw(error))

    private fun ends(how: CallState.Ended) = if (end.compareAndSet(CallState.Queued.ForApp, how)) over(CallWord.ENDED) else Unit

    // The first end is the call's.
    private fun over(code: Int) = move { CallWord.of(code, CallWord.connectionCode(it), CallWord.attempt(it), CallWord.stamp(it), at()) }

    private fun howItEnded(result: HttpResultOr<*, *>): CallState.Ended =
        when (result) {
            is HttpResult.Incomplete -> CallState.Ended.Failed(result.why)
            is HttpResult.Unreadable -> CallState.Ended.Failed(result.why)
            is HttpResult.NotSent -> CallState.Ended.Failed(result.why)
            is HttpResult.NoResponse -> CallState.Ended.Failed(result.why)
            is HttpAnswered -> CallState.Ended.Completed(result.status)
        }

    // ── the lane of the connection that has attempt [stamp] ──────────────────────────────────────────────────────

    /** The attempt has its stream, in HTTP/1.1 its connection. */
    internal fun started(
        stamp: Int,
        sends: Boolean,
    ) = move {
        when {
            !isOf(stamp, it) -> it
            CallWord.code(it) == CallWord.FOR_STREAM ->
                CallWord.of(asked(sends), CallWord.connectionCode(it), CallWord.attempt(it), stamp, at())
            CallWord.code(it) == CallWord.CONNECTING_PLACED ->
                CallWord.of(asked(sends), CallWord.connection(HttpVersion.Http11, isNew = true), CallWord.attempt(it) + 1, stamp, at())
            else -> it
        }
    }

    /** Nothing more of the request goes out. */
    internal fun requestLeft(stamp: Int) =
        onLane(stamp) {
            when (it) {
                CallWord.UPLOADING -> CallWord.AWAITING
                CallWord.DOWNLOADING_UPLOADING -> CallWord.DOWNLOADING
                else -> it
            }
        }

    /** The final head came; [stops]: it ends the request's content. */
    internal fun head(
        stamp: Int,
        stops: Boolean,
    ) = onLane(stamp) { if (it == CallWord.UPLOADING && !stops) CallWord.DOWNLOADING_UPLOADING else CallWord.DOWNLOADING }

    private fun asked(sends: Boolean): Int = if (sends) CallWord.UPLOADING else CallWord.AWAITING

    private inline fun onLane(
        stamp: Int,
        next: (Int) -> Int,
    ) = move {
        val code = CallWord.code(it)
        if (!isOf(stamp, it)) return@move it
        val to = next(code)
        if (to == code) it else CallWord.of(to, CallWord.connectionCode(it), CallWord.attempt(it), stamp, at())
    }

    // An attempt its caller left, or that another has followed, says nothing about the call any more.
    private fun isOf(
        stamp: Int,
        word: Long,
    ): Boolean = CallWord.stamp(word) == stamp && CallWord.code(word) >= CallWord.CONNECTING_PLACED

    // ── the word ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun at(): Long = (clock.now().raw - began) / NANOS_OF_ONE

    private inline fun move(next: (Long) -> Long) {
        while (true) {
            val before = word.load()
            if (CallWord.isEnded(before)) return
            val after = next(before)
            if (after == before) return
            if (word.compareAndSet(before, after)) break
        }
        tell()
    }

    /** Tells the callback, one call at a time: a change made while it runs, by it or by another thread, is told by who is telling. */
    private fun tell() {
        if (untold.fetchAndAdd(1) != 0) return
        while (true) {
            val seen = untold.load()
            tellOf(word.load())
            // One made since the count was read is told here still; one made after this finds none left, and tells itself.
            if (untold.addAndFetch(-seen) == 0) return
        }
    }

    private fun tellOf(now: Long) {
        val state = stateOf(now)
        if (state === told || called !== TransferCallback.Active) return
        told = state
        try {
            change.changed(this, state)
        } catch (e: Throwable) {
            called = TransferCallback.Threw(e)
            return
        }
        if (CallWord.isEnded(now)) called = TransferCallback.Done
    }

    private fun stateOf(word: Long): CallState =
        when (CallWord.code(word)) {
            CallWord.FOR_APP -> CallState.Queued.ForApp
            CallWord.FOR_CONNECTION -> CallState.Queued.ForConnection
            CallWord.CONNECTING, CallWord.CONNECTING_PLACED -> CallState.InFlight.Connecting.Dialing
            CallWord.FOR_STREAM -> CallState.Queued.ForStream
            CallWord.UPLOADING -> CallState.InFlight.Uploading.Content
            CallWord.AWAITING -> CallState.InFlight.AwaitingResponse.Head
            CallWord.DOWNLOADING_UPLOADING -> CallState.InFlight.Downloading.WhileUploading
            CallWord.DOWNLOADING -> CallState.InFlight.Downloading.Content
            CallWord.CANCELLED -> CallState.Ended.Cancelled
            else -> end.load()
        }

    override fun toString(): String = "CallProgress($state, attempts=$attempts, $connection, $upload, $download)"

    private companion object {
        /** What the word counts time in: ten microseconds. */
        const val MICROS_OF_ONE = 10L
        const val NANOS_OF_ONE = 10_000L
    }
}

/**
 * What a [CallProgress] says of its call at one moment, in one Long: a code, the last connection, how many attempts, which one is under way, and
 * the time of the change in tens of microseconds. A number too big for its place stays at the most it holds: 8,191 attempts, 254 days. The stamp goes round after
 * eight: a lane that still speaks for an attempt its caller left does so within the one event it was in.
 */
internal object CallWord {
    const val FOR_APP = 0
    const val FOR_CONNECTION = 1
    const val CONNECTING = 2

    /** As [CONNECTING], and the connection has the call already: from here on its lane may say more. */
    const val CONNECTING_PLACED = 3
    const val FOR_STREAM = 4
    const val UPLOADING = 5
    const val AWAITING = 6
    const val DOWNLOADING_UPLOADING = 7
    const val DOWNLOADING = 8

    /** Over with a result. */
    const val ENDED = 9
    const val CANCELLED = 10

    const val NO_CONNECTION = 0

    private const val CODE_BITS = 4
    private const val CONNECTION_BITS = 3
    private const val STAMP_BITS = 3
    private const val ATTEMPT_BITS = 13
    private const val STAMP_AT = CODE_BITS + CONNECTION_BITS
    private const val ATTEMPT_AT = STAMP_AT + STAMP_BITS
    private const val TIME_AT = ATTEMPT_AT + ATTEMPT_BITS
    const val MOST_ATTEMPTS = (1 shl ATTEMPT_BITS) - 1
    private const val STAMPS = (1 shl STAMP_BITS) - 1
    const val MOST_TIME = (1L shl (Long.SIZE_BITS - TIME_AT)) - 1

    private val versions = arrayOf(HttpVersion.Http11, HttpVersion.Http2, HttpVersion.Http3)

    // None, then each version's new and reused one: made once, so that a read allocates nothing.
    private val connections: Array<CallConnection> =
        Array(1 + 2 * versions.size) {
            when {
                it == NO_CONNECTION -> CallConnection.None
                it % 2 == 1 -> CallConnection.New(versions[(it - 1) / 2])
                else -> CallConnection.Reused(versions[(it - 1) / 2])
            }
        }

    fun of(
        code: Int,
        connection: Int,
        attempt: Int,
        stamp: Int,
        time: Long,
    ): Long =
        (time.coerceIn(0, MOST_TIME) shl TIME_AT) or (attempt.coerceAtMost(MOST_ATTEMPTS).toLong() shl ATTEMPT_AT) or
            ((stamp and STAMPS).toLong() shl STAMP_AT) or (connection.toLong() shl CODE_BITS) or code.toLong()

    fun code(word: Long): Int = word.toInt() and ((1 shl CODE_BITS) - 1)

    fun isEnded(word: Long): Boolean = code(word) >= ENDED

    fun connectionCode(word: Long): Int = (word ushr CODE_BITS).toInt() and ((1 shl CONNECTION_BITS) - 1)

    fun attempt(word: Long): Int = (word ushr ATTEMPT_AT).toInt() and MOST_ATTEMPTS

    fun stamp(word: Long): Int = (word ushr STAMP_AT).toInt() and STAMPS

    fun time(word: Long): Long = word ushr TIME_AT

    /** The one that carries the call, or carried it last once it is over; between two of them, none. */
    fun connection(word: Long): CallConnection = if (code(word) < FOR_STREAM) CallConnection.None else connections[connectionCode(word)]

    fun connection(
        version: HttpVersion,
        isNew: Boolean,
    ): Int {
        val at =
            when (version) {
                HttpVersion.Http3 -> 2
                HttpVersion.Http2 -> 1
                else -> 0
            }
        return 1 + 2 * at + if (isNew) 0 else 1
    }
}
