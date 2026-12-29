package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference

/**
 * How many bytes a transfer will move, or that nobody knows: a Content-Length, a length prefix. Never a stand-in number; a chunked
 * body, or a raw stream, is [Unknown] unless the app says otherwise.
 */
@ExperimentalSansIoApi
public sealed interface TransferTotal {
    /** [bytes] is the whole transfer (a compressed body counts the compressed bytes). */
    public class Known(
        public val bytes: ByteCount,
    ) : TransferTotal {
        override fun equals(other: Any?): Boolean = other is Known && other.bytes == bytes

        override fun hashCode(): Int = bytes.hashCode()

        override fun toString(): String = "Known(${bytes.inWholeBytes} B)"
    }

    /** The size was not declared. */
    public object Unknown : TransferTotal {
        override fun toString(): String = "Unknown"
    }
}

/** What the peer acknowledged of an upload, for the protocols that say (QUIC and HTTP/3 do; TCP, HTTP/1.1 and HTTP/2 do not). */
@ExperimentalSansIoApi
public sealed interface Acked {
    /** This transfer's protocol does not report acknowledgements: read [TransferProgress.sent]. */
    public object NotTracked : Acked {
        override fun toString(): String = "NotTracked"
    }

    /** The peer acknowledged [bytes]; never above [TransferProgress.sent]. */
    public class Bytes(
        public val bytes: ByteCount,
    ) : Acked {
        override fun equals(other: Any?): Boolean = other is Bytes && other.bytes == bytes

        override fun hashCode(): Int = bytes.hashCode()

        override fun toString(): String = "Acked(${bytes.inWholeBytes} B)"
    }
}

/** Whether a transfer still moves, or is over and how. */
@ExperimentalSansIoApi
public sealed interface TransferState {
    public object Moving : TransferState {
        override fun toString(): String = "Moving"
    }

    /** Over with [end]: the counters are final. */
    public class Over(
        public val end: End,
    ) : TransferState {
        override fun toString(): String = "Over($end)"
    }
}

/** What became of a transfer's [TransferProgress.onChange] callback. */
@ExperimentalSansIoApi
public sealed interface TransferCallback {
    /** None was set. */
    public object NotSet : TransferCallback

    /** Set, and called while the transfer moves. */
    public object Active : TransferCallback

    /** It threw [error]: it was never called again, and the transfer went on. */
    public class Threw(
        public val error: Throwable,
    ) : TransferCallback {
        override fun toString(): String = "Threw($error)"
    }

    /** It was called for the transfer's end, its last call. */
    public object Done : TransferCallback
}

/** The answer to [TransferProgress.onChange]: whether the callback will be called. */
@ExperimentalSansIoApi
public sealed interface Subscribed {
    /** The callback is set: it is called for each pass that moves the transfer and once more when it is over. */
    public object Live : Subscribed {
        override fun toString(): String = "Live"
    }

    /** The transfer was over when it was set: the callback is not set and is never called. [end] is how it ended; read the counters. */
    public class TooLate(
        public val end: End,
    ) : Subscribed {
        override fun toString(): String = "TooLate($end)"
    }
}

/** The callback of [TransferProgress.onChange]. Not suspend and quick: it runs on the connection's thread. */
@ExperimentalSansIoApi
public fun interface TransferChange {
    /** [progress] moved in the pass that just ended, or is over ([TransferProgress.state]). Called once more never after it is over. */
    public fun changed(progress: TransferProgress)
}

/**
 * How far one transfer (an upload, or a download) has come, as plain counters any thread may read at any time. Only the loop that
 * moves the bytes writes them (through the [TransferMeter] it holds), so a read is never a lock and never allocates a snapshot.
 *
 * To follow it, poll the counters (and read once more after the transfer ends: [state]), or set one [onChange]. Apps that want a
 * `Flow` build it on [onChange] (`callbackFlow` and `conflate`); this layer has none.
 */
@ExperimentalSansIoApi
public class TransferProgress internal constructor(
    private val meter: TransferMeter,
) {
    /** Bytes the connection took of an upload: can run ahead of the network by the OS's buffer on TCP. */
    public val sent: ByteCount get() = meter.sentBytes().bytes

    /** Bytes the peer acknowledged, where the protocol says so. Read before [sent] when both matter: it never passes it. */
    public val acked: Acked get() = meter.ackedBytes()

    /** Bytes of a download that arrived. */
    public val received: ByteCount get() = meter.receivedBytes().bytes

    /**
     * The whole size when declared, from when it is known (a response's size is known with its head). A transfer that begins again (an HTTP
     * request sent again) counts again, and its total grows by as much.
     */
    public val total: TransferTotal get() = meter.totalKnown()

    /** What is left to move: [total] less the bytes moved, [TransferTotal.Unknown] while [total] is. */
    public val pending: TransferTotal
        get() =
            when (val t = meter.totalKnown()) {
                is TransferTotal.Known -> {
                    val moved = meter.sentBytes() + meter.receivedBytes()
                    TransferTotal.Known(maxOf(0L, t.bytes.inWholeBytes - moved).bytes)
                }
                TransferTotal.Unknown -> t
            }

    /** [TransferState.Moving] until the transfer ends, then [TransferState.Over]. Read after the end for the last values. */
    public val state: TransferState get() = meter.stateNow()

    /** Whether a callback is set, was thrown out, or finished. */
    public val callback: TransferCallback get() = meter.callbackNow()

    /**
     * Calls [change] on the connection's thread at the end of each loop pass in which this transfer moved, and once more when it is
     * over: exactly one last call, with [state] [TransferState.Over]. It must be quick and must not block; it does not suspend. A
     * throw ends the callback, not the transfer ([callback] says). Replaces an earlier one.
     *
     * The answer is exact, whatever the loop is doing meanwhile: [Subscribed.Live] means the callback is called for the end (its last
     * call, [state] `Over`), [Subscribed.TooLate] means the transfer was over first and the callback is never called. Never both, never neither.
     */
    public fun onChange(change: TransferChange): Subscribed = meter.subscribe(change)

    override fun toString(): String = "TransferProgress(sent=${sent.inWholeBytes}, received=${received.inWholeBytes}, total=$total, $state)"
}

/**
 * The writer of one [TransferProgress]: the loop that moves the bytes calls these, on its own thread only, so each counter has one
 * writer and a plain store is enough. A pass that moved nothing, or a transfer with no callback, costs one check and no allocation.
 */
@InternalSansIoApi
public class TransferMeter internal constructor(
    private val board: TransferBoard,
) : Queued {
    // One writer each: a volatile field, no object of its own.
    @Volatile
    private var sent = 0L

    @Volatile
    private var acked = 0L

    @Volatile
    private var tracksAcks: Acked = Acked.NotTracked

    @Volatile
    private var received = 0L

    @Volatile
    private var total: TransferTotal = TransferTotal.Unknown

    @Volatile
    private var state: TransferState = TransferState.Moving

    // The loop and a subscriber both take it. What became of the callback stands in the same word as the callback.
    private val change = AtomicReference<Change>(Change.Gone.NotSet)

    // The board's list of meters that moved this pass: [Idle] when not on it, else the next on it.
    internal var next: Queued = Idle

    /** The reader's view; the same object always. */
    public val progress: TransferProgress = TransferProgress(this)

    /** The connection took [n] more bytes of the upload. Loop only. */
    public fun sent(n: Long) {
        sent += n
        moved()
    }

    /** The peer acknowledged [n] more bytes of the upload (a protocol that reports it). Loop only. */
    public fun acked(n: Long) {
        // Acked is a value read by the app: this allocation is the report of a protocol that acks, never of one that does not.
        acked += n
        tracksAcks = ACKS_COUNTED
        moved()
    }

    /** [n] more bytes of the download arrived. Loop only. */
    public fun received(n: Long) {
        received += n
        moved()
    }

    /** The size is declared: [bytes], before or as the first bytes move; again, larger, when the content is sent again and counts again. Loop only. */
    public fun declared(bytes: Long) {
        total = TransferTotal.Known(bytes.bytes)
    }

    /** The transfer ended with [end]; its last callback is queued. Only the first end counts. Loop only. */
    public fun over(end: End) {
        if (state is TransferState.Over) return
        state = TransferState.Over(end)
        queue()
    }

    private fun moved() {
        if (change.load() is Change.Set) queue()
    }

    private fun queue() {
        if (next !== Idle) return
        next = board.head
        board.head = this
    }

    internal fun sentBytes(): Long = sent

    internal fun receivedBytes(): Long = received

    internal fun ackedBytes(): Acked = if (tracksAcks === Acked.NotTracked) Acked.NotTracked else Acked.Bytes(acked.bytes)

    internal fun totalKnown(): TransferTotal = total

    internal fun stateNow(): TransferState = state

    internal fun callbackNow(): TransferCallback =
        when (val now = change.load()) {
            is Change.Set, Change.LastCall -> TransferCallback.Active
            is Change.Gone -> now.how
        }

    internal fun subscribe(c: TransferChange): Subscribed = confirm(install(c))

    // Step one of a subscription: the callback is visible to the loop.
    internal fun install(c: TransferChange): Change.Set = Change.Set(c).also { change.store(it) }

    // Step two: the transfer may have ended between the two steps. The loop claims a callback for the end with one exchange, so either it
    // has it (and calls it: Live), or this takes it back first (and it is never called: TooLate).
    internal fun confirm(installed: Change.Set): Subscribed {
        val s = state
        if (s !is TransferState.Over) return Subscribed.Live
        if (!change.compareAndSet(installed, Change.Gone.NotSet)) return Subscribed.Live
        return Subscribed.TooLate(s.end)
    }

    // The pass ended: tell the callback once for this pass. Loop only.
    internal fun deliver() {
        val over = state is TransferState.Over
        while (true) {
            val now = change.load()
            if (now !is Change.Set) return
            if (!over) return tell(now, now)
            // The end claims the callback, so a subscriber racing the end learns exactly whether it will be called.
            if (change.compareAndSet(now, Change.LastCall)) return tell(now, Change.LastCall)
        }
    }

    // Calls [set]. What came of it is said only while [stands] does: a callback set meanwhile has a word of its own.
    private fun tell(
        set: Change.Set,
        stands: Change,
    ) {
        try {
            set.change.changed(progress)
        } catch (e: Throwable) {
            change.compareAndSet(stands, Change.Gone(TransferCallback.Threw(e))).let { }
            return
        }
        if (stands === Change.LastCall) change.compareAndSet(stands, Change.Gone.Done).let { }
    }

    override fun toString(): String = "TransferMeter($progress)"

    public companion object {
        /** A meter of no transfer: a machine writes to it when its call asked for no progress. Never queued; nobody reads it. */
        public val Off: TransferMeter = TransferMeter(TransferBoard())

        // Acked when counted: one object for every transfer, with the count read from the meter, not stored in it.
        internal val ACKS_COUNTED: Acked = Acked.Bytes(0L.bytes)
    }
}

/** What stands in a [TransferBoard]'s list: a meter, [Idle] (not on the list) or [Last]. */
@InternalSansIoApi
public sealed interface Queued

/** The callback of a [TransferMeter], and what became of it. */
internal sealed interface Change {
    /** It is called for each pass that moves the transfer, and for the end. */
    class Set(
        val change: TransferChange,
    ) : Change

    /** The loop is calling it for the end. */
    object LastCall : Change

    /** There is none to call: none was set, it threw, or its last call was made. */
    class Gone(
        val how: TransferCallback,
    ) : Change {
        companion object {
            val NotSet = Gone(TransferCallback.NotSet)
            val Done = Gone(TransferCallback.Done)
        }
    }
}

internal object Idle : Queued

internal object Last : Queued

/**
 * The meters of one session's transfers (or of one call that may move from session to session) that moved in the pass now running: the loop calls [endPass] when the pass ends. Lane only.
 * An empty board is one comparison.
 */
@InternalSansIoApi
public class TransferBoard {
    internal var head: Queued = Last

    /** A meter for one transfer of this session. */
    public fun meter(): TransferMeter = TransferMeter(this)

    /** The pass ended: each meter that moved gets its callback once. */
    public fun endPass() {
        var m = head
        if (m === Last) return
        head = Last
        while (m is TransferMeter) {
            val after = m.next
            m.next = Idle
            m.deliver()
            m = after
        }
    }
}
