@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.TransferBoard
import com.ditchoom.sansio.TransferChange
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.TransferTotal
import kotlin.concurrent.atomics.AtomicReference

/**
 * Who is told what a call does: how far its content has come, in both directions, and its state ([onState]: queued, connecting, waiting for the
 * server ...). A value: give it to as many calls as you like, one after the other or
 * at once. Each call counts for itself (redirects and retries included: content sent again counts again, in the total too, so that a share of it
 * never passes the whole) and hands its own counters to the callback.
 *
 * ```kotlin given="http: HttpClient, request: HttpRequest"
 * val track = CallTracking.Default.onUpload { p -> println("${p.sent} of ${p.total}") }
 * println(http.send(request, Bodies.Discard, track))
 * ```
 *
 * A callback runs each time that direction moved, and once more when it is over, which is when the call has its answer (or, for a block, when its
 * content ended). It runs on the connection's thread, the last one often on the caller's: quick, never blocking. All calls of that connection wait
 * while it runs, on HTTP/2 and HTTP/3 those of others too; and a user interface is not to be touched from it.
 *
 * To draw at your own pace instead of on every change, keep the `p` the callback gives you and read it from your own timer: it is the same
 * object for the whole call, its counters go on, and any thread may read them, also after the call. The same goes for the [CallProgress] of
 * [onState], which has the counters of both directions too.
 */
@ExperimentalHttpApi
public class CallTracking private constructor(
    private val up: Told,
    private val down: Told,
    private val states: StatesTold,
) {
    /** This tracking, also calling [change] as the request content goes out ([TransferProgress.sent]); in place of an earlier one. */
    public fun onUpload(change: TransferChange): CallTracking = CallTracking(Told.By(change), down, states)

    /** This tracking, also calling [change] as the response content comes in ([TransferProgress.received]); in place of an earlier one. */
    public fun onDownload(change: TransferChange): CallTracking = CallTracking(up, Told.By(change), states)

    /**
     * This tracking, also calling [change] with the call's state; in place of an earlier one. It is told at once with the first state, before
     * anything is sent, then for each change, and exactly once that the call is over, which may be a moment after the call returned to its caller.
     *
     * It runs on the thread that made the change: the connection's for what the server does, the caller's for waiting, connecting and the
     * end, the canceller's for a cancel; never two at a time. On Android a call made on the main thread is told some states there and others
     * elsewhere: hand them all to the main thread before you touch a view. A change that comes while the callback runs is told after it, by whoever
     * runs it, and of several only the newest. So be quick and never block: the connection's other calls wait meanwhile, and so does a caller.
     * What it throws ends the callback, not the call ([CallProgress.callback]). A call nobody follows costs nothing for it.
     */
    public fun onState(change: CallChange): CallTracking = CallTracking(up, down, StatesTold.By(change))

    /** The counters of one call that tells what this says; [CallMeter.Off] when it says nothing. */
    internal fun follow(clock: Clock): CallMeter = if (this === Default) CallMeter.Off else counted(clock)

    /** As [follow], counting even when nobody is told: the call reads its own counters. */
    internal fun counted(clock: Clock): CallMeter {
        val states = states
        val call =
            when (states) {
                StatesTold.Nobody -> CallMeter()
                is StatesTold.By -> CallMeter { Followed.By(CallProgress(clock, states.change, it.upload, it.download)) }
            }
        val up = up
        val down = down
        if (up is Told.By) call.upload.onChange(up.change).let { }
        if (down is Told.By) call.download.onChange(down.change).let { }
        call.begins()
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
        public val Default: CallTracking = CallTracking(Told.Nobody, Told.Nobody, StatesTold.Nobody)
    }
}

/** Who is told the states of calls. */
internal sealed interface StatesTold {
    object Nobody : StatesTold

    class By(
        val change: CallChange,
    ) : StatesTold
}

/** Whether somebody follows the states of one call. */
internal sealed interface Followed {
    object Not : Followed

    class By(
        val call: CallProgress,
    ) : Followed
}

private val NotFollowed: (CallMeter) -> Followed = { Followed.Not }

/**
 * The counters of one call and its states, when somebody asked for them. The lane of the connection that carries the call writes the counters;
 * its caller may end them, and an interceptor may have left an attempt whose lane is still in an event. So one writes at a time, and what another
 * says meanwhile is written by it ([asWriter]): nobody waits, and the callbacks never run twice at once.
 */
internal class CallMeter(
    follow: (CallMeter) -> Followed = NotFollowed,
) {
    private val board = TransferBoard()
    private val up = board.meter()
    private val down = board.meter()
    private val writing = AtomicReference<Turn>(Turn.Free)

    /** Who writes: nobody, somebody, or somebody whom others left something to write. */
    private sealed interface Turn {
        object Free : Turn

        object Taken : Turn

        /** Left while another wrote; [before] it the others that were, up to [Taken]. */
        abstract class Late : Turn {
            var before: Turn = Taken

            abstract fun write()
        }
    }

    /** The request content: [TransferProgress.sent]. */
    val upload: TransferProgress get() = up.progress

    /** The response content: [TransferProgress.received]. */
    val download: TransferProgress get() = down.progress

    fun sent(bytes: Long) = asWriter { if (!isOver()) up.sent(bytes) }

    fun received(bytes: Long) = asWriter { if (!isOver()) down.received(bytes) }

    /** [all] bytes came in total: what of them was not counted yet. */
    fun receivedUpTo(all: Long) = asWriter { if (!isOver()) down.received(all - download.received.inWholeBytes) }

    fun uploads(total: TransferTotal) {
        if (total is TransferTotal.Known) asWriter { up.declared(total.bytes.inWholeBytes) }
    }

    /** A content of [bytes] goes out from its first byte: what went out before it counts, and so the total grows by as much. */
    fun sendsAgain(bytes: Long) = asWriter { upload.sent.inWholeBytes.let { if (it != 0L && !isOver()) up.declared(it + bytes) } }

    /** An answer of [total] begins, after what came of the answers before it. */
    fun downloads(total: ByteCount) = asWriter { if (!isOver()) down.declared(download.received.inWholeBytes + total.inWholeBytes) }

    /** The call is over with [end]: each direction's last callback. Only the first end counts, and nothing is counted after it. */
    fun over(end: End) =
        asWriter {
            up.over(end)
            down.over(end)
        }

    private fun isOver(): Boolean = download.state is TransferState.Over

    private inline fun asWriter(crossinline write: () -> Unit) {
        if (this === Off) return
        if (!writing.compareAndSet(Turn.Free, Turn.Taken)) {
            return leave(
                object : Turn.Late() {
                    override fun write() = write()
                },
            )
        }
        write()
        finish()
    }

    private fun leave(late: Turn.Late) {
        while (true) {
            val now = writing.load()
            if (now === Turn.Free) {
                if (!writing.compareAndSet(now, Turn.Taken)) continue
                late.write()
                return finish()
            }
            late.before = now
            if (writing.compareAndSet(now, late)) return
        }
    }

    /** Tells who follows, and writes what others left meanwhile, in the order they came. */
    private fun finish() {
        while (true) {
            board.endPass()
            if (writing.compareAndSet(Turn.Taken, Turn.Free)) return
            var last = writing.exchange(Turn.Taken)
            var first: Turn = Turn.Taken
            while (last is Turn.Late) {
                val before = last.before
                last.before = first
                first = last
                last = before
            }
            while (first is Turn.Late) {
                first.write()
                first = first.before
            }
        }
    }

    // ── the call's states: nothing but one look when nobody follows them ───────────────────────────────────────────

    private val states: Followed = follow(this)

    fun begins() = ofCall { it.begins() }

    /** See [CallProgress.waits]. */
    fun waits(code: Int) = ofCall { it.waits(code) }

    fun placed(
        version: HttpVersion,
        streams: Boolean,
        sends: Boolean,
    ) = ofCall { it.placed(version, streams, sends) }

    /** What names the attempt under way, for its connection to say with what it tells. */
    fun stamp(): Int = states.let { if (it is Followed.By) it.call.stamp() else 0 }

    fun started(
        stamp: Int,
        sends: Boolean,
    ) = ofCall { it.started(stamp, sends) }

    fun requestLeft(stamp: Int) = ofCall { it.requestLeft(stamp) }

    fun head(
        stamp: Int,
        stops: Boolean,
    ) = ofCall { it.head(stamp, stops) }

    fun answered(result: HttpResultOr<*, *>) = ofCall { it.answered(result) }

    fun answered(
        outcome: Outcome<*, *>,
        status: Int,
    ) = ofCall { it.answered(outcome, status) }

    fun cancelled() = ofCall { it.cancelled() }

    fun threw(error: Throwable) = ofCall { it.threw(error) }

    private inline fun ofCall(tell: (CallProgress) -> Unit) {
        val followed = states
        if (followed is Followed.By) tell(followed.call)
    }

    companion object {
        /** Counts nothing. */
        val Off = CallMeter()
    }
}
