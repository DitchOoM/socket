package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.SocketSeat
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_sqe
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.AtomicReference
import kotlin.coroutines.CoroutineContext

/** A second wait began on a side while one already waited: each side has one waiter at a time. */
internal class ConcurrentWait : IllegalStateException()

/**
 * A socket's descriptor, owned so that no operation can ever name its number after the number is freed.
 *
 * An io_uring operation names the descriptor by number, and the poller thread builds the SQE from that number
 * only when it drains the operation — after a channel hand-off and a poller iteration. A close that ran
 * `close(2)` at once would free the number while such an operation waited, and the kernel would resolve it to
 * whatever the process opened next: a read would consume another connection's bytes, a write would send down
 * another connection, an accept would take another listener's client. So the descriptor is not closed by
 * [close] but by the last party out, the decision `udp`'s `LastOutHandoff` makes for its channels:
 *
 *  - every use of the descriptor runs inside [withOpen] or [withOpenNow], which admits the caller and counts
 *    it in one compare-and-set on [state], or refuses it with a [SocketClosedException] once closing began;
 *  - [close] sets the closed bit, counts itself in like a user, wakes whatever is parked, and leaves;
 *  - whoever leaves a closed descriptor empty runs [teardown], closes the descriptor and uncounts the socket.
 *
 * Nothing increments after the bit is set, so the word reaches closed-and-empty exactly once, and exactly one
 * party releases.
 *
 * [adopt] counts the socket in [IoUringManager]'s count of open sockets in the same step its descriptor
 * becomes the socket's, so the count moves by exactly one each way.
 */
@OptIn(ExperimentalForeignApi::class, InternalIoApi::class)
internal class SocketDescriptor(
    /** What must happen while the descriptor is still open and nobody else is using it, such as a TLS close_notify. */
    private val teardown: () -> Unit = {},
    /**
     * Where [withOpen] runs a release its caller made. Tests substitute a dispatcher they step by hand, to choose
     * whether the release finishes before or after its caller suspends.
     */
    private val releaseContext: CoroutineContext = Dispatchers.Default,
) {
    private val descriptor = AtomicInt(NO_DESCRIPTOR)

    /** This socket's place in the ring's open-socket count: taken when the descriptor arrives, left once when it is closed. */
    private val seat = AtomicReference<SocketSeat>(SocketSeat.Unopened)

    /** Bit 0: closing began. The remaining bits: parties admitted and not yet left. */
    private val state = AtomicInt(OPEN_EMPTY)

    /** Each lane's one place: [NO_OPERATION] while it is free, [CLAIMED] by a submit, then the `user_data` of its operation once the poller prepared it. */
    private val inFlight = Array(Lane.entries.size) { AtomicLong(NO_OPERATION) }

    val isOpen: Boolean get() = state.value and CLOSED_BIT == 0 && descriptor.value >= 0

    /** How the descriptor leaves the process: set by the close that began closing, read by whoever releases. */
    private val ending = AtomicReference<Ending>(Ending.Immediate)

    private sealed interface Ending {
        /** The descriptor closes at once when released: a failure's close, or a close of a connection that never opened. */
        data object Immediate : Ending

        /** A graceful close began: once nothing uses the descriptor, our direction ends and what the peer sends is dropped until [until] at the latest. */
        class Graceful(
            val until: Expiry,
        ) : Ending

        /** The drain is running: it closes the descriptor when it ends. */
        class Draining(
            val drain: CloseDrain,
        ) : Ending

        /** An abort came after a graceful close began: the descriptor resets when released. */
        data object Reset : Ending
    }

    /**
     * Who submits on a descriptor concurrently: one reader, one writer, and the TLS goodbye, which a close sends while a write may still
     * wait. Each lane has one operation in flight, so [close] can cancel every one; a second is refused ([ConcurrentWait]).
     */
    enum class Lane { Read, Write, Goodbye }

    /**
     * Makes [fd] this socket's descriptor and counts the socket. A socket closed before its descriptor arrived
     * (a close during the connect) closes [fd] at once instead.
     */
    fun adopt(fd: Int) {
        check(fd >= 0) { "not a descriptor: $fd" }
        if (!enter()) {
            closeSocket(fd)
            throw TransportException(ClosedFault.ClosedDuring(SocketOperation.Connect))
        }
        check(descriptor.compareAndSet(NO_DESCRIPTOR, fd)) { "the socket already holds descriptor ${descriptor.value}" }
        seat.value = IoUringManager.onSocketOpened()
        if (exit()) release()
    }

    /** Runs [block] with the descriptor while it cannot be closed under it. */
    suspend fun <T> withOpen(block: suspend (fd: Int) -> T): T {
        val fd = admit()
        try {
            return block(fd)
        } finally {
            if (exit()) releaseOffThisThread()
        }
    }

    /**
     * [release] on another thread: it ends in [SocketSeat.close], which may block on the poller, and
     * a caller the poller resumed would wait on itself. NonCancellable: cancellation is the usual reason control
     * is here, and a skipped release would leak the descriptor. It is around the hop and not in the hop's context, where
     * the way back would raise the caller's cancellation and discard what [withOpen]'s block returned, such as an accepted socket.
     */
    private suspend fun releaseOffThisThread() = withContext(NonCancellable) { withContext(releaseContext) { release() } }

    /** [withOpen] for a call that does not suspend, so it cannot be resumed on the poller. */
    fun <T> withOpenNow(block: (fd: Int) -> T): T {
        val fd = admit()
        try {
            return block(fd)
        } finally {
            if (exit()) release()
        }
    }

    /** [withOpenNow], or [whenClosed] without running [block] once closing began or before a descriptor arrived. */
    fun <T> withOpenNowOr(
        whenClosed: T,
        block: (fd: Int) -> T,
    ): T {
        if (!enter()) return whenClosed
        try {
            val fd = descriptor.value
            return if (fd < 0) whenClosed else block(fd)
        } finally {
            if (exit()) release()
        }
    }

    /**
     * Submits one operation on [fd] — the descriptor this caller holds through [withOpen] — and suspends
     * until it completes. The poller prepares it only if closing has not begun; otherwise it prepares a no-op
     * and this throws [SocketClosedException], so the operation never names the descriptor after [close].
     * [abandoned] receives the result of an operation whose caller was cancelled, as [IoUringManager.submitAndWait]; [onCompleted] is
     * run on the ring's thread with a positive result, before the caller is resumed. [declined] is asked on the ring's thread once the
     * operation is published to [inFlight]: true makes it a no-op that completes with 0, for a caller that asked to cancel it
     * before it was prepared (the asker cancels [inFlight] after raising its flag, so one of the two always sees the other).
     * An [until] that comes ends the operation as [RingCompletion.DeadlineExpired]; the kernel's own result, `-ETIMEDOUT` included, is a
     * [RingCompletion.Kernel] one.
     *
     * @throws ConcurrentWait when [lane] has an operation under way: nothing was submitted, and that one is undisturbed.
     */
    suspend fun submit(
        fd: Int,
        lane: Lane,
        until: Expiry,
        abandoned: (result: Int) -> Unit = {},
        onCompleted: (result: Int) -> Unit = {},
        declined: () -> Boolean = NEVER,
        prepare: (sqe: CPointer<io_uring_sqe>, fd: Int) -> Unit,
    ): RingCompletion {
        val slot = inFlight[lane.ordinal]
        if (!slot.compareAndSet(NO_OPERATION, CLAIMED)) throw ConcurrentWait()
        val refused = AtomicInt(0)
        val result =
            try {
                submitOnRing(
                    until,
                    // A refused operation's 0 is the no-op's, not a result of the operation.
                    abandoned = { result -> if (refused.value == 0) abandoned(result) },
                    onCompleted = onCompleted,
                ) { sqe, userData ->
                    // Publish, then check: [close] sets the bit, then reads the slot. Each side writes before it
                    // reads, so at least one sees the other — this prepares a no-op, or [close] cancels this
                    // user_data, which it enqueues behind the SQE being prepared now.
                    slot.value = userData
                    if (state.value and CLOSED_BIT != 0) {
                        refused.value = 1
                        io_uring_prep_nop(sqe)
                    } else if (declined()) {
                        // The caller no longer wants it (checked after the publish, as [close] does): a no-op ends with 0, nothing done.
                        io_uring_prep_nop(sqe)
                    } else {
                        prepare(sqe, fd)
                    }
                }
            } finally {
                slot.value = NO_OPERATION
            }
        // A no-op completes with 0, which a read would take for end-of-stream and an accept for descriptor 0.
        if (refused.value != 0) throw TransportException(ClosedFault.Closed)
        return result
    }

    /** The `user_data` of [lane]'s operation while the poller has it prepared, else 0. */
    fun inFlight(lane: Lane): Long {
        val held = inFlight[lane.ordinal].value
        return if (held == CLAIMED) NO_OPERATION else held
    }

    /**
     * Refuses every further use, cancels each lane's prepared operation so it completes at once, and leaves
     * like any user — releasing the descriptor only if nobody else is still using it.
     */
    fun close() {
        if (!beginClosing()) return
        cancelParked()
        if (exit()) release()
    }

    /** After the bit is set: see [submit]. A lane with nothing prepared has nothing to cancel. */
    private fun cancelParked() {
        Lane.entries.forEach { lane -> IoUringManager.cancelOperation(inFlight(lane)) }
    }

    /**
     * [close] for a goodbye: once nothing uses the descriptor, [teardown] runs (the TLS close_notify), our direction ends (the
     * FIN), what the peer still sends is read and dropped on the ring until its end or [until] on the connection's clock, fixed by the close, and
     * only then does the descriptor close. [abort] still resets at once, while this drains.
     */
    fun closeGracefully(until: Expiry) {
        // Before the closing bit: an abort that finds the bit set must find the goodbye too, or it would miss it. A close that
        // began by a failure or an abort leaves this alone (an abort already set Reset), and a failure's drain ends on its error.
        ending.compareAndSet(Ending.Immediate, Ending.Graceful(until)).let { }
        if (!beginClosing()) return
        cancelParked()
        if (exit()) release()
    }

    /**
     * [close], after the descriptor was told to reset: the close the ring runs sends an RST and drops what is unsent. A
     * graceful close already under way (its drain included) is turned into the reset.
     */
    fun abort() {
        withOpenNowOr(Unit) { fd -> setLingerReset(fd) }
        while (true) {
            when (val current = ending.value) {
                Ending.Immediate, is Ending.Graceful -> if (ending.compareAndSet(current, Ending.Reset)) break
                is Ending.Draining -> {
                    current.drain.abort()
                    break
                }
                Ending.Reset -> break
            }
        }
        close()
    }

    private fun admit(): Int {
        if (!enter()) throw TransportException(ClosedFault.Closed)
        val fd = descriptor.value
        if (fd < 0) {
            if (exit()) release()
            throw TransportException(ClosedFault.NotConnected)
        }
        return fd
    }

    private fun enter(): Boolean {
        while (true) {
            val current = state.value
            if (current and CLOSED_BIT != 0) return false
            if (state.compareAndSet(current, current + ONE_PARTY)) return true
        }
    }

    private sealed interface CloseAsk {
        data object NotYet : CloseAsk

        data object Asked : CloseAsk
    }

    private val closeAsk = AtomicReference<CloseAsk>(CloseAsk.NotYet)

    /**
     * Tells [IoUringManager] a close of this socket is under way, from the app's ask: a graceful close may leave its goodbye to the
     * background, so the close that reaches [beginClosing] can come after the ask returned. Once, whichever of the two comes first;
     * [release] ends it, which only a closing that began can reach.
     */
    fun askClose() {
        if (closeAsk.compareAndSet(CloseAsk.NotYet, CloseAsk.Asked)) IoUringManager.onCloseBegun()
    }

    /** Sets the closed bit and counts the closer in; false when closing had already begun. */
    private fun beginClosing(): Boolean {
        while (true) {
            val current = state.value
            if (current and CLOSED_BIT != 0) return false
            if (state.compareAndSet(current, (current or CLOSED_BIT) + ONE_PARTY)) {
                askClose()
                return true
            }
        }
    }

    /** Uncounts this party; true when it left a closed descriptor empty, which makes it the releaser. */
    private fun exit(): Boolean {
        while (true) {
            val current = state.value
            check(current >= ONE_PARTY) { "left a socket descriptor without being admitted" }
            val next = current - ONE_PARTY
            if (state.compareAndSet(current, next)) return next == CLOSED_EMPTY
        }
    }

    /** Reached by exactly one party. A descriptor that never arrived has nothing to tear down or uncount. */
    private fun release() {
        val fd = descriptor.value
        if (fd < 0) {
            IoUringManager.onCloseEnded()
            return
        }
        try {
            teardown()
        } finally {
            end(fd)
        }
    }

    /** The descriptor's last step, by how the close began: at once, after a drain, or as a reset. */
    private fun end(fd: Int) {
        while (true) {
            when (val current = ending.value) {
                Ending.Immediate -> return finish(fd, reset = false)
                Ending.Reset -> return finish(fd, reset = true)
                is Ending.Draining -> error("a descriptor was released twice")
                is Ending.Graceful -> {
                    val drain = CloseDrain(fd, current.until) { reset -> finish(fd, reset) }
                    if (!ending.compareAndSet(current, Ending.Draining(drain))) continue
                    // Our direction ends after everything written (it is in the kernel's queue); the FIN follows it. Best effort: a peer that is gone has none to get.
                    platform.posix.shutdown(fd, platform.posix.SHUT_WR)
                    drain.start()
                    return
                }
            }
        }
    }

    private fun finish(
        fd: Int,
        reset: Boolean,
    ) {
        if (reset) setLingerReset(fd)
        closeSocket(fd)
        seat.value.close()
        IoUringManager.onCloseEnded()
    }

    private companion object {
        val NEVER: () -> Boolean = { false }
        const val NO_DESCRIPTOR = -1
        const val NO_OPERATION = 0L

        /** No `user_data`: the ring counts those up from 1. */
        const val CLAIMED = -1L
        const val CLOSED_BIT = 1
        const val ONE_PARTY = 2
        const val OPEN_EMPTY = 0
        const val CLOSED_EMPTY = CLOSED_BIT
    }
}
