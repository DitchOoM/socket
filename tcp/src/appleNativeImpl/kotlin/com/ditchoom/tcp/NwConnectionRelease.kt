@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.Network.nw_connection_t
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a graceful close of one connection does once everything written is out: [sendFinal] ends our direction (plain TCP only: under
 * TLS the final send puts nothing on the wire, see [NWSocketWrapper.closeWrite]), and what the peer still sends is read and
 * dropped for at most [limit] on [clock], the connection's own clock. [owedBound] bounds the writes still owed, which under
 * TLS are owed until their records have left Network.framework.
 *
 * [told] hears once how the close went: under TLS after the connection was cancelled or reset for it, on plain TCP when every send was
 * answered and our direction ended (the drain that follows is the peer's to end), or when the close was cut before.
 */
internal class Goodbye(
    val sendFinal: Boolean,
    val limit: Duration,
    val clock: Clock,
    val owedBound: OwedBound,
    val told: (GoodbyeOutcome) -> Unit = {},
)

/** How long a graceful close waits for the writes still owed. */
internal sealed interface OwedBound {
    /** The app's own write policy: [limit] after the close, whatever moved meanwhile. */
    class Within(
        val limit: Duration,
    ) : OwedBound

    /** No policy of the app's: [limit] after the last send the system answered. A peer that takes bytes is waited for, one that stands still is not. */
    class WithoutProgress(
        val limit: Duration,
    ) : OwedBound
}

/** The bound a close under [policy] keeps for the writes it owes: a closed connection is never held for a peer that stopped reading. */
internal fun owedBoundOf(policy: Deadline): OwedBound {
    val limit = policy.toDuration()
    return if (limit.isInfinite()) OwedBound.WithoutProgress(STALLED_CLOSE_LIMIT) else OwedBound.Within(limit)
}

/**
 * How long a closed connection whose write policy has no end waits for a peer that takes nothing.
 *
 * Progress is an answered send, not a byte moved, because Network.framework says nothing between the two. A slow peer is waited for as
 * long as some send is answered within this limit; one very large write that takes longer is cut although the peer reads. Such a write
 * had not answered ok, and the close fails it.
 *
 * Until then a closed connection keeps its socket and what Network.framework holds of it: at most [EarlySendSink.MAX_EARLY_SENDS] sends
 * of [EarlySendSink.MAX_EARLY_BYTES] each, and the one gather in flight, which is as large as the app's own writes in it. Writes queued
 * behind that one are failed by the close and hold nothing here.
 */
internal val STALLED_CLOSE_LIMIT = 60.seconds

/**
 * The end of one `nw_connection_t`, in one place: it is cancelled exactly once, whichever of a close, a drain, an abort, the
 * connection's failure or the owning socket being collected comes first. A started connection holds its descriptor until it is
 * cancelled, and a connection cancelled with bytes the peer sent unread resets, which lets the peer's stack throw away what it has
 * not read: our data and our close_notify. So a graceful close does not cancel when the sends are out; it ends our direction (the
 * FIN), reads and drops what the peer still sends until the peer's end, an error, an [abort] or the goodbye's limit, and then cancels.
 *
 * Holds the connection ([NwWire]) and the timer, nothing of the socket: a drain outlives the socket that began it.
 */
internal class NwConnectionRelease(
    private val wire: NwWire,
    /** Where a close's limits are waited for: the library's background, or a test's own scope. */
    private val timers: CoroutineScope = background,
) : ClaimedSocket {
    constructor(connection: nw_connection_t) : this(if (connection == null) NwWire.None else NwWire.Connection(connection))

    private sealed interface Ending {
        /** Nothing ended it yet. */
        data object Open : Ending

        /** The connection failed with [cause] before a close was asked: the close, when it comes, only cancels. */
        class Failed(
            val cause: Throwable,
        ) : Ending

        /** A graceful close was asked and the writes it owes are not all answered: [Draining] follows, or an end. */
        class Owing(
            val goodbye: Goodbye,
        ) : Ending

        /** Our direction ended (a FIN on plain TCP) and the peer's bytes are read and dropped: an end follows. */
        data object Draining : Ending

        /** The connection was asked to close (a TLS alert goes out) and may still be forced: an abort resets it. */
        data object GracefulCancel : Ending

        /** The connection was reset. */
        data object Reset : Ending

        /** The connection was cancelled. */
        data object Ended : Ending
    }

    private val ending = AtomicReference<Ending>(Ending.Open)

    /** What waits for an answer to something sent, each told once of the connection's failure. */
    private val waiting = AtomicReference<List<(Throwable) -> Unit>>(emptyList())

    /** The deadline or the limit now armed: disposed by whatever ends the connection. */
    private val timer = AtomicReference<DisposableHandle?>(null)

    /** A send answered while a close waits, [at] on the connection's clock. */
    private class Answer(
        val at: Nanos,
    )

    /** The last one; the close's own start before the first. */
    private val answers = AtomicReference(Answer(Nanos(0)))

    init {
        unreleased.addAndGet(1).let { }
    }

    /**
     * Cancels the connection now, dropping what is unsent and unread. Does nothing once it has ended. A graceful close that still owed
     * writes hears [cutBy].
     */
    fun cancel(cutBy: GoodbyeOutcome = GoodbyeOutcome.Cut) {
        while (true) {
            when (val current = ending.value) {
                Ending.Open, is Ending.Failed, is Ending.Owing, Ending.Draining ->
                    if (ending.compareAndSet(current, Ending.Ended)) {
                        left()
                        wire.cancel()
                        wire.forceCancel()
                        current.cut(cutBy)
                        return
                    }
                Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /** The owning socket was collected without a close: cancels a connection nobody closes, leaves one that is closing to its own end. */
    fun abandon() {
        when (ending.value) {
            Ending.Open, is Ending.Failed -> cancel()
            is Ending.Owing, Ending.Draining, Ending.GracefulCancel, Ending.Reset, Ending.Ended -> Unit
        }
    }

    /**
     * The connection entered `failed`. Network.framework then holds it until it is cancelled, and does not always answer the
     * sends it had in flight (the iOS simulator does not), so a close waiting for them, or draining, ends here, and with no close
     * asked whatever waits for their answers ([failsWithIt]) fails with [cause]. Receives are not ended here: Network.framework has
     * answered those at the failure whenever it was looked at, and the answer may hold the last bytes.
     */
    fun failed(cause: Throwable) {
        while (true) {
            when (val current = ending.value) {
                Ending.Open ->
                    if (ending.compareAndSet(current, Ending.Failed(cause))) {
                        waiting.getAndSet(emptyList()).forEach { it(cause) }
                        return
                    }
                is Ending.Owing, Ending.Draining -> {
                    cancel(GoodbyeOutcome.PeerGone)
                    return
                }
                is Ending.Failed, Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /**
     * [end] is told once if the connection fails, also if it has already: for everything that waits for Network.framework to answer
     * something sent, because a failed connection may leave that unanswered until it is cancelled. The late answer must change nothing.
     */
    fun failsWithIt(end: (Throwable) -> Unit) {
        while (true) {
            val before = waiting.value
            if (waiting.compareAndSet(before, before + end)) break
        }
        // Stored before the end is read, and [failed] stores the end before it takes the list: one of the two sees the other.
        val now = ending.value
        if (now is Ending.Failed) waiting.getAndSet(emptyList()).forEach { it(now.cause) }
    }

    /** The peer's end or an error reached a receive: a drain has nothing more to read, so it ends. Anything else is not affected. */
    fun peerEnded() {
        if (ending.value == Ending.Draining) cancel()
    }

    /**
     * A graceful close: once [owed] (every send in flight answered; null when nothing was ever sent; failed when a message was cut, which
     * resets the connection) completes, our direction
     * ends, what the peer still sends is dropped until its end, a failure, an [abort] or [Goodbye.limit], and the connection is
     * cancelled. A close of a connection already closing or ended does nothing; of one that failed, only cancels. Returns at once.
     */
    fun closeGracefully(
        owed: CompletableDeferred<Unit>?,
        goodbye: Goodbye,
    ) {
        val owing = Ending.Owing(goodbye)
        while (true) {
            when (val current = ending.value) {
                Ending.Open -> if (ending.compareAndSet(current, owing)) break
                is Ending.Failed -> {
                    cancel()
                    owing.cut(GoodbyeOutcome.PeerGone)
                    return
                }
                is Ending.Owing, Ending.Draining, Ending.GracefulCancel, Ending.Reset, Ending.Ended -> {
                    owing.cut(GoodbyeOutcome.Cut)
                    return
                }
            }
        }
        if (goodbye.sendFinal && (owed == null || (owed.isCompleted && !owed.isCancelled))) {
            sayGoodbye(owing)
            return
        }
        // A write that returned owes its bytes to the peer: a cancel before they are out drops them, so the deadline is the only way out besides a failure.
        // On the connection's own clock, like the drain's limit below, so a test that holds the clock decides when it passes.
        val clock = goodbye.clock
        val from = clock.now()
        val before = answers.value
        val waiting =
            when (val bound = goodbye.owedBound) {
                is OwedBound.Within ->
                    timers.launch {
                        clock.sleepUntil(from.after(bound.limit))
                        abort(GoodbyeOutcome.LimitReached)
                    }
                is OwedBound.WithoutProgress ->
                    timers.launch {
                        var seen = before
                        var until = from.after(bound.limit)
                        while (true) {
                            clock.sleepUntil(until)
                            val last = answers.value
                            if (last === seen) break
                            seen = last
                            until = last.at.after(bound.limit)
                        }
                        abort(GoodbyeOutcome.LimitReached)
                    }
            }
        armed(DisposableHandle { waiting.cancel() })
        val answered = { if (goodbye.sendFinal) sayGoodbye(owing) else recordsLeave(owing) }
        if (owed == null) return answered()
        owed.invokeOnCompletion { cut ->
            when {
                cut == null -> answered()
                // An abort of ours is on its way here, or the link failed: a part of a message is out, and nothing says that it is all.
                cut is TransportException && cut.failure is ClosedFault -> abort()
                else -> abort(GoodbyeOutcome.PeerGone)
            }
        }
    }

    /**
     * Every send under TLS is answered, which does not say that its records are out: Network.framework answers once it has encrypted
     * the bytes, and a cancel drops the records it still holds. A send without bytes is answered only behind them. It is still a write
     * owed, so its bound is the writes' own. The final send does not do: under TLS it is answered without waiting for the records.
     */
    private fun recordsLeave(owing: Ending.Owing) {
        wire.sendNothing { answer ->
            when (answer) {
                NwAnswer.Taken ->
                    if (ending.compareAndSet(owing, Ending.Ended)) {
                        left()
                        // Nothing ends our direction under TLS short of the cancel, which sends the close_notify and the FIN: no drain to run.
                        wire.cancel()
                        wire.forceCancel()
                        owing.goodbye.told(GoodbyeOutcome.Sent)
                    }
                NwAnswer.Refused -> if (ending.value === owing) cancel(GoodbyeOutcome.PeerGone)
            }
        }
    }

    /** Plain TCP: the writes owed are out: ends our direction and starts the drain, unless an end came first. */
    private fun sayGoodbye(owing: Ending.Owing) {
        if (!ending.compareAndSet(owing, Ending.Draining)) return
        disposeTimer()
        val goodbye = owing.goodbye
        val clock = goodbye.clock
        // The limit counts from here, read before the FIN goes: whoever sees the FIN knows the deadline is fixed. Read in the launched
        // coroutine it would be read whenever a worker got to it, and a clock that moved in between would push the deadline out.
        val until = clock.now().after(goodbye.limit)
        val sleeping =
            timers.launch {
                clock.sleepUntil(until)
                peerEnded()
            }
        armed(DisposableHandle { sleeping.cancel() })
        // The FIN follows every send in flight; a send that fails means the connection is going, and the failure ends the drain.
        wire.sendFinal { answer -> if (answer == NwAnswer.Refused) peerEnded() }
        receiveAndDrop()
        // Every send was answered before this (the close waited for them), so what the system held of our bytes is out: the link's end, and its
        // report, come only now, and not when the close was asked, when Network.framework's answers were still on their way.
        goodbye.told(GoodbyeOutcome.Sent)
    }

    /** One receive whose bytes are dropped, then the next, while the drain runs: nothing is kept, so a connection holds no memory for it. */
    private fun receiveAndDrop() {
        wire.receiveAndDrop { more ->
            when {
                more == NwDropped.End -> peerEnded()
                ending.value == Ending.Draining -> receiveAndDrop()
            }
        }
    }

    /** The system answered a send this close waits for: the peer takes bytes. Any thread. */
    fun progressed() {
        val current = ending.value
        if (current is Ending.Owing) answers.value = Answer(current.goodbye.clock.now())
    }

    /**
     * Cancels the connection with a reset: `nw_connection_force_cancel` alone, which drops what is unsent and unread. Works on a drain and on
     * a graceful cancel. Also the end of a close whose writes did not leave in time: an end of our direction would tell the peer that what it
     * has is all. A graceful close that still owed writes hears [cutBy].
     */
    fun abort(cutBy: GoodbyeOutcome = GoodbyeOutcome.Aborted) {
        while (true) {
            when (val current = ending.value) {
                Ending.Open, is Ending.Failed, is Ending.Owing, Ending.Draining ->
                    if (ending.compareAndSet(current, Ending.Reset)) {
                        left()
                        wire.forceCancel()
                        current.cut(cutBy)
                        return
                    }
                Ending.GracefulCancel ->
                    if (ending.compareAndSet(current, Ending.Reset)) {
                        wire.forceCancel()
                        return
                    }
                Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /** Asks the connection to close, which sends what protocol closing owes the peer (a TLS alert), without forcing it. */
    fun cancelGracefully() {
        while (true) {
            when (val current = ending.value) {
                Ending.Open, is Ending.Failed, is Ending.Owing, Ending.Draining ->
                    if (ending.compareAndSet(current, Ending.GracefulCancel)) {
                        left()
                        wire.cancel()
                        current.cut(GoodbyeOutcome.Cut)
                        return
                    }
                Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /** A close that still owed writes ended with [outcome] instead of its goodbye. */
    private fun Ending.cut(outcome: GoodbyeOutcome) {
        if (this is Ending.Owing) goodbye.told(outcome)
    }

    /** Whose the connection is. */
    enum class Hold {
        /** Ours: open, or a close still drains it. */
        Ours,

        /** Let go: cancelled or reset. */
        LetGo,
    }

    val hold: Hold
        get() =
            when (ending.value) {
                Ending.Open, is Ending.Failed, is Ending.Owing, Ending.Draining -> Hold.Ours
                Ending.GracefulCancel, Ending.Reset, Ending.Ended -> Hold.LetGo
            }

    /** The connection is no longer ours to hold: uncounts it and lets go of the timer. */
    private fun left() {
        unreleased.addAndGet(-1).let { }
        disposeTimer()
    }

    private fun armed(handle: DisposableHandle) {
        timer.value = handle
        // An end that came before the handle was stored did not see it.
        when (ending.value) {
            Ending.Ended, Ending.Reset, Ending.GracefulCancel -> disposeTimer()
            else -> Unit
        }
    }

    private fun disposeTimer() {
        timer.getAndSet(null)?.dispose()
    }

    internal companion object {
        /** Connections wrapped and not yet cancelled, for the leak test. */
        val unreleased = AtomicInt(0)

        private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
