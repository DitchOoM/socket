@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.TransferBoard
import com.ditchoom.sansio.TransferChange
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferTotal
import kotlin.concurrent.atomics.AtomicInt

/**
 * How far one call's content has come, in both directions: counters to read from any thread while the call runs, and one callback for each
 * direction. It follows one call, redirects included (content sent again counts again); given to a second call, that call is
 * `NotSent(TrackingUsed)`.
 *
 * ```
 * val track = CallTracking.create().onUpload { p -> bar.show(p.sent, p.total) }
 * http.send(request, Bodies.Discard, track)
 * ```
 *
 * A callback runs on the connection's thread each time that direction moved, and once more when it is over: quick, never blocking.
 */
@ExperimentalHttpApi
public class CallTracking private constructor(
    private val board: TransferBoard,
) {
    private val up = board.meter()
    private val down = board.meter()
    private val calls = AtomicInt(0)

    /** The request content: [TransferProgress.sent]. */
    public val upload: TransferProgress get() = up.progress

    /** The response content: [TransferProgress.received]. */
    public val download: TransferProgress get() = down.progress

    /** Calls [change] as the request content goes out; replaces an earlier one. */
    public fun onUpload(change: TransferChange): CallTracking {
        if (this !== Off) up.progress.onChange(change).let { }
        return this
    }

    /** Calls [change] as the response content comes in; replaces an earlier one. */
    public fun onDownload(change: TransferChange): CallTracking {
        if (this !== Off) down.progress.onChange(change).let { }
        return this
    }

    /** Takes it for a call: false when it followed one already. [Off] follows nothing, any number of times. */
    internal fun claim(): Boolean = this === Off || calls.compareAndSet(0, 1)

    // ── the lane of the connection that carries the call ─────────────────────────────────────────────────────────

    internal fun sent(bytes: Long) {
        if (this === Off) return
        up.sent(bytes)
        board.endPass()
    }

    internal fun received(bytes: Long) {
        if (this === Off) return
        down.received(bytes)
        board.endPass()
    }

    internal fun uploads(total: TransferTotal) {
        if (this !== Off && total is TransferTotal.Known) up.declared(total.bytes.inWholeBytes)
    }

    internal fun downloads(total: ByteCount) {
        if (this !== Off) down.declared(total.inWholeBytes)
    }

    /** The call is over with [end]: each direction's last callback. Only the first end counts. */
    internal fun over(end: End) {
        if (this === Off) return
        up.over(end)
        down.over(end)
        board.endPass()
    }

    override fun toString(): String = if (this === Off) "CallTracking.Off" else "CallTracking(upload=$upload, download=$download)"

    public companion object {
        /** The tracking of one call. */
        public fun create(): CallTracking = CallTracking(TransferBoard())

        /** Follows nothing: what a call has unless it is given one. */
        public val Off: CallTracking = CallTracking(TransferBoard())
    }
}
