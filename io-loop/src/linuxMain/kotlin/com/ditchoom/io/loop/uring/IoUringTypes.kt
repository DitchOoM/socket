@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import platform.posix.ECANCELED
import platform.posix.EINTR
import kotlin.concurrent.AtomicReference
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The kernel gave this process no io_uring ring: [errno] is its answer. The usual causes are a container
 * seccomp profile that blocks io_uring (Docker 25+ and Kubernetes `RuntimeDefault`), the
 * `kernel.io_uring_disabled` sysctl, or a kernel older than 5.13. The transports above this engine map it
 * to their own public exception ([com.ditchoom.transport.IoUringUnavailableException] for TCP and
 * `com.ditchoom.udp.IoUringUnavailableException` for UDP).
 */
@InternalIoApi
class IoUringFailure(
    val errno: Int,
    message: String,
) : RuntimeException(message)

/**
 * How an operation ended, as its caller reads it. The kernel's own result is one thing and our deadline passing is another, and no
 * errno stands for the second: `ETIMEDOUT` is the code the kernel gives a TCP receive or send when its retransmission, probe or
 * keepalive timer gave up on the peer, so a deadline reported as that code could not be told from the peer being gone.
 */
@InternalIoApi
sealed interface RingCompletion {
    /** The kernel completed the operation: `>= 0` is its success (bytes, a descriptor), `-errno` its failure. */
    class Kernel(
        val result: Int,
    ) : RingCompletion

    /**
     * The operation's deadline passed on its caller's clock and the cancel the poller submitted for it took effect: the kernel
     * did none of it. Only an operation submitted with a deadline can end this way.
     */
    data object DeadlineExpired : RingCompletion
}

/**
 * Whether [result] is how the kernel ends an operation a cancel reached before it did anything: `-ECANCELED`, or `-EINTR` for one it had
 * moved to an io-wq worker, which the cancel signals (net.c answers `-ERESTARTSYS` as `-EINTR`). Every reader of a cancelled
 * operation's result asks this, so none knows one of the two only.
 */
@InternalIoApi
fun endedByACancel(result: Int): Boolean = result == -ECANCELED || result == -EINTR

/**
 * The completion of an operation the kernel ended with [result], given whether the poller had cancelled it for its deadline. A
 * cancelled operation that [endedByACancel] is the deadline's; one that ended any other way (data that arrived first,
 * or a failure of its own) keeps what the kernel said, whatever errno that is.
 */
internal fun completionOf(
    cancel: CancelState,
    result: Int,
): RingCompletion =
    when {
        cancel is CancelState.Requested && endedByACancel(result) -> RingCompletion.DeadlineExpired
        else -> RingCompletion.Kernel(result)
    }

/**
 * The kernel's result of an operation that had no deadline, so none could expire it. The expired arm is the sealed type's, not a
 * path an unbounded operation takes: whatever cancels it is its caller, which reads `-ECANCELED`.
 */
@InternalIoApi
fun RingCompletion.unboundedResult(): Int =
    when (this) {
        is RingCompletion.Kernel -> result
        RingCompletion.DeadlineExpired -> -ECANCELED
    }

/**
 * When an operation expires: never, or at one moment of its caller's clock, fixed once by [expiryAfter]. A wait on the ring takes
 * this and no duration, so a wait made of several operations hands each the same moment: "what is left" is worked out nowhere, and
 * a clock that moves between two operations moves none of them past the limit.
 */
@InternalIoApi
sealed interface Expiry {
    /** Whether the moment has come, on the clock it was taken from. */
    fun hasPassed(): Boolean

    data object Never : Expiry {
        override fun hasPassed(): Boolean = false
    }

    /** [mark] is one of [marks]' own: the loop keeps the operations of one clock together ([RingDeadlines]). */
    class At internal constructor(
        internal val marks: TimeSource.WithComparableMarks,
        internal val mark: ComparableTimeMark,
    ) : Expiry {
        override fun hasPassed(): Boolean = mark.hasPassedNow()
    }
}

/**
 * The moment [timeout] from now on [marks], for a wait that begins now; the one place a duration and a clock meet. [marks] is the clock
 * the caller's configuration holds, so a simulation that drives it drives the bound. An infinite [timeout] never expires and reads no clock. The kernel does not
 * read [marks]: the poller sleeps in the kernel one second at most at a time and judges every pending bound on its own
 * clock each time it wakes, so a bound a virtual clock has passed is noticed within one such slice of real time.
 */
@InternalIoApi
fun expiryAfter(
    timeout: Duration,
    marks: TimeSource.WithComparableMarks,
): Expiry = if (timeout.isInfinite()) Expiry.Never else Expiry.At(marks, marks.markNow() + timeout)

/** The process's ring while one is held. */
internal sealed interface RingHandle {
    data object None : RingHandle

    class Held(
        val ring: CPointer<io_uring>,
    ) : RingHandle
}

/** The eventfd that wakes the loop. Once open it stays open for the process, so a thread that read [Open.fd] may write to it at any time. */
internal sealed interface WakeEvent {
    data object None : WakeEvent

    class Open(
        val fd: Int,
    ) : WakeEvent
}

/** Whether the ring holds the multi-shot poll on the [WakeEvent]. */
internal enum class WakePoll {
    Armed,

    /** Not armed yet, or ended by the kernel, which may end a multi-shot poll at any completion. */
    Ended,
}

/** Whether the kernel took the operations prepared for it. */
internal enum class HandedOver {
    Everything,

    /** The kernel takes nothing now: what is left waits for the loop's next turn. */
    KernelBusy,
}

/** The worker thread that runs every life's loop, once it has been made. */
internal sealed interface PollerWorker {
    data object None : PollerWorker

    class Started(
        val dispatcher: CloseableCoroutineDispatcher,
        val scope: CoroutineScope,
    ) : PollerWorker
}

/** Whether a caller waits on a submission's result. */
internal enum class SubmissionKind {
    /** A caller suspends on its deferred. */
    Awaited,

    /**
     * Nobody waits: a cancel, or an entry sent with [IoUringManager.submitNoWait].
     */
    FireAndForget,
}

/** The `io_uring_queue_init_params` call ring setup makes, given a ring and params whose flags are set. */
@OptIn(ExperimentalForeignApi::class)
internal typealias QueueInit = (CPointer<io_uring>, CPointer<io_uring_params>) -> Int

/** Where the event loop is in its life. Advanced only by compare-and-set. */
internal sealed interface PollerState {
    /** No event loop; the next submission starts one. */
    data object Idle : PollerState

    /**
     * One event loop's life, from its start until the state moves off this instance. Every start is a
     * new instance, so a stop or a withdrawal names the life it ends and can never end a later one.
     */
    class Running : PollerState {
        /** This life's submissions. Closed only after the state has moved off this instance. */
        val queue = Channel<LoopRequest>(Channel.UNLIMITED)

        /** Completed once this life's loop has released the ring and every waiter. */
        val ended = CompletableDeferred<Unit>()

        /** A last-socket close's request that this life release its ring if idle. */
        val idleRelease = AtomicReference<IdleReleaseSlot>(IdleReleaseSlot.None)

        override fun toString(): String = "Running"
    }
}

/** A life's answer to an idle-release request. */
internal enum class IdleRelease {
    /** Nothing was in flight and no socket was open: the life ended and released its ring. */
    Released,

    /** An operation was in flight or a socket was open: the life keeps running, and in the first case releases the ring once nothing is. */
    Refused,
}

/** What became of a request for the ring's release. */
internal sealed interface ReleaseAsked {
    /** Nothing to release, or somebody else's request already waits. */
    data object Needless : ReleaseAsked

    /** The loop of [life] will give its [answer]. */
    class Waiting(
        val life: PollerState.Running,
        val answer: CompletableDeferred<IdleRelease>,
    ) : ReleaseAsked
}

/** A life's slot for an idle-release request. */
internal sealed interface IdleReleaseSlot {
    /** No request is waiting. */
    data object None : IdleReleaseSlot

    /** A request waits for the loop's [answer]. */
    class Asked(
        val answer: CompletableDeferred<IdleRelease>,
    ) : IdleReleaseSlot

    /** The life has ended; a request now would find no loop to answer it. */
    data object Ended : IdleReleaseSlot
}

/** How a life's loop ended, which decides what its end owes the submissions it leaves behind. */
internal sealed interface LoopExit {
    /** Stopped: whatever is queued or in flight is cancelled. */
    data object Stopped : LoopExit

    /**
     * It released an idle ring: nothing was in flight, so nothing fails, and anything queued after the
     * decision belongs to the next life.
     */
    class Idle(
        val wish: ReleaseWish,
    ) : LoopExit

    /** The kernel refuses this ring for good ([RingRefusals]): no entry reaches it and no completion is waited for any more. */
    class Refused(
        val failure: IoUringFailure,
    ) : LoopExit

    /** Something on the loop's thread threw [thrown] that is not one operation's own failure: the ring still answers, the loop ends. */
    class Threw(
        val thrown: Throwable,
    ) : LoopExit
}

/** The loop's own memory of a last close that asked for the ring. */
internal sealed interface ReleaseWish {
    /** Nobody wants the ring gone. */
    data object None : ReleaseWish

    /** A closer waits for [answer]. */
    class Asked(
        val answer: CompletableDeferred<IdleRelease>,
    ) : ReleaseWish

    /** The closer was told no, because an operation was in flight; the ring goes when nothing is. */
    data object Kept : ReleaseWish
}

/**
 * Fills one submission queue entry on the poller thread. A named interface rather than a `(CPointer, Long) -> Unit`:
 * a function type boxes its `CPointer` and its `Long` on every call, two objects a submission, while an interface
 * method takes both unboxed.
 */
@InternalIoApi
fun interface SqePreparer {
    fun prepare(
        sqe: CPointer<io_uring_sqe>,
        userData: Long,
    )
}

/** The completion hook of an operation that has none. */
internal val NoCompletion: (result: Int) -> Unit = {}

/** A failure report's request that the loop describe what it holds. */
internal sealed interface HoldingRequest {
    data object None : HoldingRequest

    /** The loop answers [answer] on its next turn. */
    class Asked(
        val answer: CompletableDeferred<String>,
    ) : HoldingRequest
}

/** Whether a cancelled caller ever waited past its report threshold for its operation to end. */
internal sealed interface LongCancelWait {
    data object None : LongCancelWait

    /** The report as it went to stderr. */
    class Told(
        val line: String,
    ) : LongCancelWait
}
