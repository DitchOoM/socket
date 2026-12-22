@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.after
import com.ditchoom.tcp.nwhelpers.nw_helper_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_force_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_final
import com.ditchoom.tcp.nwhelpers.nw_helper_tcp_receive
import kotlinx.cinterop.ExperimentalForeignApi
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

/**
 * What a graceful close of one connection does once everything written is out: [sendFinal] ends our direction (plain TCP only: under
 * TLS the final send puts nothing on the wire, see [NWSocketWrapper.shutdownWrite]), and what the peer still sends is read and
 * dropped for at most [limit] on [clock], the connection's own clock. [owedBound] bounds the writes still owed (infinite: unbounded).
 */
internal class Goodbye(
    val sendFinal: Boolean,
    val limit: Duration,
    val clock: Clock,
    val owedBound: Duration,
)

/**
 * The end of one `nw_connection_t`, in one place: it is cancelled exactly once, whichever of a close, a drain, an abort, the
 * connection's failure or the owning socket being collected comes first. A started connection holds its descriptor until it is
 * cancelled, and a connection cancelled with bytes the peer sent unread resets, which lets the peer's stack throw away what it has
 * not read: our data and our close_notify. So a graceful close does not cancel when the sends are out; it ends our direction (the
 * FIN), reads and drops what the peer still sends until the peer's end, an error, an [abort] or the goodbye's limit, and then cancels.
 *
 * Holds the connection and the timer, nothing of the socket: a drain outlives the socket that began it.
 */
@OptIn(ExperimentalForeignApi::class)
internal class NwConnectionRelease(
    private val connection: nw_connection_t,
) {
    private sealed interface Ending {
        /** Nothing ended it yet. */
        data object Open : Ending

        /** The connection failed before a close was asked: the close, when it comes, only cancels. */
        data object Failed : Ending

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

    /** The deadline or the limit now armed: disposed by whatever ends the connection. */
    private val timer = AtomicReference<DisposableHandle?>(null)

    init {
        unreleased.addAndGet(1)
    }

    /** Cancels the connection now, dropping what is unsent and unread. Does nothing once it has ended. */
    fun cancel() {
        while (true) {
            when (val current = ending.value) {
                Ending.Open, Ending.Failed, is Ending.Owing, Ending.Draining ->
                    if (ending.compareAndSet(current, Ending.Ended)) {
                        left()
                        connection?.let {
                            nw_helper_cancel(it)
                            nw_helper_force_cancel(it)
                        }
                        return
                    }
                Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /** The owning socket was collected without a close: cancels a connection nobody closes, leaves one that is closing to its own end. */
    fun abandon() {
        when (ending.value) {
            Ending.Open, Ending.Failed -> cancel()
            is Ending.Owing, Ending.Draining, Ending.GracefulCancel, Ending.Reset, Ending.Ended -> Unit
        }
    }

    /**
     * The connection entered `failed`. Network.framework then holds it until it is cancelled, and does not always answer the
     * sends it had in flight (the iOS simulator does not), so a close waiting for them, or draining, ends here.
     */
    fun failed() {
        while (true) {
            when (val current = ending.value) {
                Ending.Open -> if (ending.compareAndSet(current, Ending.Failed)) return
                is Ending.Owing, Ending.Draining -> {
                    cancel()
                    return
                }
                Ending.Failed, Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /** The peer's end or an error reached a receive: a drain has nothing more to read, so it ends. Anything else is not affected. */
    fun peerEnded() {
        if (ending.value == Ending.Draining) cancel()
    }

    /**
     * A graceful close: once [owed] (every send in flight answered; null when nothing was ever sent) completes, our direction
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
                Ending.Failed -> {
                    cancel()
                    return
                }
                is Ending.Owing, Ending.Draining, Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
        if (owed == null || owed.isCompleted) {
            sayGoodbye(owing)
            return
        }
        // A write that returned owes its bytes to the peer: a cancel before they are out drops them, so the deadline is the only way out besides a failure.
        if (!goodbye.owedBound.isInfinite()) {
            // On the connection's own clock, like the drain's limit below, so a test that holds the clock decides when it passes.
            val clock = goodbye.clock
            val until = clock.now().after(goodbye.owedBound)
            val sleeping =
                timers.launch {
                    clock.sleepUntil(until)
                    cancel()
                }
            armed(DisposableHandle { sleeping.cancel() })
        }
        owed.invokeOnCompletion { sayGoodbye(owing) }
    }

    /** The writes owed are out: ends our direction and starts the drain, unless an end came first. */
    private fun sayGoodbye(owing: Ending.Owing) {
        if (!ending.compareAndSet(owing, Ending.Draining)) return
        disposeTimer()
        val goodbye = owing.goodbye
        val conn = connection
        if (!goodbye.sendFinal || conn == null) {
            // Under TLS nothing ends our direction short of the cancel (it carries the close_notify): there is no drain to run.
            peerEnded()
            return
        }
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
        nw_helper_send_tcp_final(conn) { domain, _, _ -> if (domain != 0) peerEnded() }
        receiveAndDrop(conn)
    }

    /** One receive whose bytes are dropped, then the next, while the drain runs: nothing is kept, so a connection holds no memory for it. */
    private fun receiveAndDrop(conn: nw_connection_t) {
        nw_helper_tcp_receive(conn, 1u, DROP_RECEIVE_BYTES) { _, isComplete, errorDomain, _, _ ->
            when {
                errorDomain != 0 || isComplete?.boolValue == true -> peerEnded()
                ending.value == Ending.Draining -> receiveAndDrop(conn)
            }
        }
    }

    /** Cancels the connection with a reset: `nw_connection_force_cancel` alone, which drops what is unsent and unread. Works on a drain and on a graceful cancel. */
    fun abort() {
        while (true) {
            when (val current = ending.value) {
                Ending.Open, Ending.Failed, is Ending.Owing, Ending.Draining ->
                    if (ending.compareAndSet(current, Ending.Reset)) {
                        left()
                        connection?.let(::nw_helper_force_cancel)
                        return
                    }
                Ending.GracefulCancel ->
                    if (ending.compareAndSet(current, Ending.Reset)) {
                        connection?.let(::nw_helper_force_cancel)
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
                Ending.Open, Ending.Failed, is Ending.Owing, Ending.Draining ->
                    if (ending.compareAndSet(current, Ending.GracefulCancel)) {
                        left()
                        connection?.let(::nw_helper_cancel)
                        return
                    }
                Ending.GracefulCancel, Ending.Reset, Ending.Ended -> return
            }
        }
    }

    /** The connection is no longer ours to hold: uncounts it and lets go of the timer. */
    private fun left() {
        unreleased.addAndGet(-1)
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

        /** What one dropped receive may take. */
        private const val DROP_RECEIVE_BYTES = 16u * 1024u

        private val timers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
