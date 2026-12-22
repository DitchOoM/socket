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
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The kernel gave this process no io_uring ring: [errno] is its answer. The usual causes are a container
 * seccomp profile that blocks io_uring (Docker 25+ and Kubernetes `RuntimeDefault`), the
 * `kernel.io_uring_disabled` sysctl, or a kernel older than 5.1. The transports above this engine map it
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
 * The completion of an operation the kernel ended with [result], given whether the poller had cancelled it for its deadline. A
 * cancelled operation the kernel ended with `-ECANCELED` is the deadline's, and so is `-EINTR` (an operation punted to an io-wq worker,
 * which the cancel signalled: net.c answers -ERESTARTSYS as -EINTR); one that ended any other way (data that arrived first,
 * or a failure of its own) keeps what the kernel said, whatever errno that is.
 */
internal fun completionOf(
    cancel: CancelState,
    result: Int,
): RingCompletion =
    when {
        cancel is CancelState.Requested && (result == -ECANCELED || result == -EINTR) -> RingCompletion.DeadlineExpired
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
 * An operation the kernel holds, and when it expires.
 *
 * [cancelRequested] is set once the deadline has passed and an `io_uring_prep_cancel64` has been
 * submitted for it. The op stays in `pendingOps` until the kernel produces its CQE (`-ECANCELED`, or
 * the real result if it raced in): a buffer handed to io_uring is freed by the caller only after the
 * kernel is done with it.
 */
internal class PendingOperation(
    val userData: Long,
    val deferred: CompletableDeferred<RingCompletion>,
    val expiry: Expiry,
    val onCompleted: (result: Int) -> Unit = NoCompletion,
) {
    var cancel: CancelState = CancelState.NotRequested
}

/** Whether a cancel has been submitted for a [PendingOperation]. */
internal sealed interface CancelState {
    data object NotRequested : CancelState

    data object Requested : CancelState
}

/** When an operation expires: never, or at a mark of the clock the manager reads. */
internal sealed interface Expiry {
    data object Never : Expiry

    class At(
        val mark: TimeMark,
    ) : Expiry
}

/**
 * The expiry of an operation that may wait [timeout], measured on [marks]: the clock its caller's configuration holds, so a
 * simulation that drives it drives the bound. An infinite [timeout] never expires and reads no clock. The kernel does not
 * read [marks]: the poller sleeps in the kernel one second at most at a time and judges every pending bound on its own
 * clock each time it wakes, so a bound a virtual clock has passed is noticed within one such slice of real time.
 */
internal fun expiryAfter(
    timeout: Duration,
    marks: TimeSource,
): Expiry = if (timeout.isInfinite()) Expiry.Never else Expiry.At(marks.markNow() + timeout)

/** The process's ring while one is held. */
internal sealed interface RingHandle {
    data object None : RingHandle

    class Held(
        val ring: CPointer<io_uring>,
    ) : RingHandle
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
     * Nobody waits: a cancel aimed at an operation already submitted. It can only act on an operation in
     * flight in the life it was sent to, or queued ahead of it.
     */
    FireAndForget,
}

/** An operation for the event loop to put on the ring, sent from any thread. */
@OptIn(ExperimentalForeignApi::class)
internal class SubmissionRequest(
    val userData: Long,
    val deferred: CompletableDeferred<RingCompletion>,
    val expiry: Expiry,
    val kind: SubmissionKind,
    val onCompleted: (result: Int) -> Unit = NoCompletion,
    val prepareOp: SqePreparer,
)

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
        val queue = Channel<SubmissionRequest>(Channel.UNLIMITED)

        /** Completed once this life's loop has released the ring, the eventfd and every waiter. */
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

    /** An operation was in flight or a socket was open: the life keeps running. */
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

/**
 * How a life's loop ended, which decides what its end owes the submissions it leaves behind.
 *
 * Never held in a `var` read in `finally`: Kotlin/Native smart-cast such a read to the variable's
 * initial type even after the loop reassigned it, and the cast then threw ClassCastException.
 */
internal sealed interface LoopExit {
    /** Stopped, or its ring was refused: whatever is queued or in flight fails. */
    data object Stopped : LoopExit

    /**
     * It released an idle ring: nothing was in flight, so nothing fails, and anything queued after the
     * decision belongs to the next life.
     */
    class Idle(
        val answer: CompletableDeferred<IdleRelease>,
    ) : LoopExit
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
