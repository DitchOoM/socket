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

/**
 * Who is told how far a call's content has come, in both directions. A value: give it to as many calls as you like, one after the other or
 * at once. Each call counts for itself (redirects included: content sent again counts again) and hands its own counters to the callback.
 *
 * ```kotlin given="http: HttpClient, request: HttpRequest"
 * val track = CallTracking.Default.onUpload { p -> println("${p.sent} of ${p.total}") }
 * println(http.send(request, Bodies.Discard, track))
 * ```
 *
 * A callback runs on the connection's thread each time that direction moved, and once more when it is over: quick, never blocking.
 *
 * To draw at your own pace instead of on every change, keep the `p` the callback gives you and read it from your own timer: it is the same
 * object for the whole call, its counters go on, and any thread may read them, also after the call.
 */
@ExperimentalHttpApi
public class CallTracking private constructor(
    private val up: Told,
    private val down: Told,
) {
    /** This tracking, also calling [change] as the request content goes out ([TransferProgress.sent]); in place of an earlier one. */
    public fun onUpload(change: TransferChange): CallTracking = CallTracking(Told.By(change), down)

    /** This tracking, also calling [change] as the response content comes in ([TransferProgress.received]); in place of an earlier one. */
    public fun onDownload(change: TransferChange): CallTracking = CallTracking(up, Told.By(change))

    /** The counters of one call that tells what this says; [CallProgress.Off] when it says nothing. */
    internal fun follow(): CallProgress = if (this === Default) CallProgress.Off else counted()

    /** As [follow], counting even when nobody is told: the call reads its own counters. */
    internal fun counted(): CallProgress {
        val call = CallProgress()
        val up = up
        val down = down
        if (up is Told.By) call.upload.onChange(up.change).let { }
        if (down is Told.By) call.download.onChange(down.change).let { }
        return call
    }

    private sealed interface Told {
        object Nobody : Told

        class By(
            val change: TransferChange,
        ) : Told
    }

    override fun toString(): String = if (this === Default) "CallTracking.Default" else "CallTracking"

    public companion object {
        /** Tells nobody: what a call has unless it is given another. */
        public val Default: CallTracking = CallTracking(Told.Nobody, Told.Nobody)
    }
}

/** The counters of one call, written on the lane of the connection that carries it. */
internal class CallProgress {
    private val board = TransferBoard()
    private val up = board.meter()
    private val down = board.meter()

    /** The request content: [TransferProgress.sent]. */
    val upload: TransferProgress get() = up.progress

    /** The response content: [TransferProgress.received]. */
    val download: TransferProgress get() = down.progress

    fun sent(bytes: Long) {
        if (this === Off) return
        up.sent(bytes)
        board.endPass()
    }

    fun received(bytes: Long) {
        if (this === Off) return
        down.received(bytes)
        board.endPass()
    }

    /** [all] bytes came in total: what of them was not counted yet. */
    fun receivedUpTo(all: Long) = received(all - download.received.inWholeBytes)

    fun uploads(total: TransferTotal) {
        if (this !== Off && total is TransferTotal.Known) up.declared(total.bytes.inWholeBytes)
    }

    fun downloads(total: ByteCount) {
        if (this !== Off) down.declared(total.inWholeBytes)
    }

    /** The call is over with [end]: each direction's last callback. Only the first end counts. */
    fun over(end: End) {
        if (this === Off) return
        up.over(end)
        down.over(end)
        board.endPass()
    }

    companion object {
        /** Counts nothing. */
        val Off = CallProgress()
    }
}
