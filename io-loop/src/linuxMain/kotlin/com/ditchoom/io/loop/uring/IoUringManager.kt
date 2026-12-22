@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import platform.posix.EINVAL
import platform.posix.fputs
import platform.posix.pthread_self
import platform.posix.stderr
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// The one io_uring engine of the process, compiled once, here, for every module that owns ring operations
// (:tcp, :udp, :file). One ring, one worker thread, one [IoUringManager]: TCP and UDP
// operations of a process share them. This module has no sockets of its own, so the callers hand over
// what they have: each prepares its own submission queue entries (SQEs) with the `io_uring_prep_*` functions of this module's
// cinterop (package `com.ditchoom.io.loop.uring.linux`), and counts its open descriptors with
// [IoUringManager.onSocketOpened] and [IoUringManager.onSocketClosed]; a file is read here only while there are sockets, and its reads
// are counted apart ([IoUringManager.onFileReadBegun]). A ring the kernel refuses is
// reported as [IoUringFailure]; each caller module turns that into the exception type its own public API names.

/** The name of the worker thread that owns the process's ring. */
private const val IO_URING_POLLER_THREAD = "io_uring-poller"

/** This engine, as named in diagnostics. */
private const val IO_URING_MODULE = ":io-loop"

/**
 * The process-wide io_uring ring and the single event loop that owns it: the one every TCP, UDP and file
 * operation of the process goes through.
 *
 * - One worker thread owns the ring; nothing else touches it.
 * - Callers hand operations to the running loop's queue, a lock-free channel, and an eventfd wakes the
 *   loop when it is sleeping in `io_uring_wait_cqe_timeout`.
 * - The loop's life is a [PollerState] advanced by compare-and-set: no lock anywhere, on the hot path
 *   or on start and stop.
 * - The last socket to close asks the loop to release the ring if it is idle (see [releaseIfIdle]); the
 *   next operation starts a new one. [cleanup] stops it unconditionally. The worker thread is kept for
 *   the process lifetime.
 */
@InternalIoApi
@OptIn(ExperimentalForeignApi::class)
object IoUringManager {
    internal val ringRef = AtomicReference<RingHandle>(RingHandle.None)

    /** Process-wide ring depth. */
    internal val queueDepth: Int = 1024

    /** How long a cancelled caller waits for its operation before saying it is still waiting. */
    private val CANCELLED_WAIT_REPORT_AFTER = 10.seconds

    /** How long a failure report waits for the loop to describe what it holds. */
    private val HOLDING_WAIT = 3.seconds

    /** user_data source; starts at 1 because 0 is [EVENTFD_USER_DATA]. */
    private val nextUserDataCounter = AtomicLong(1L)

    /** user_data values drawn so far: a pending operation's distance from this is how many submissions came after it. */
    internal val submissionsIssued: Long get() = nextUserDataCounter.value - 1

    /**
     * A failure report's request that the loop describe what it holds, answered by the loop on its next turn (see [holdingReport]).
     * The loop reads it once a turn: a load, nothing allocated.
     */
    internal val holdingRequest = AtomicReference<HoldingRequest>(HoldingRequest.None)

    /**
     * The last time a cancelled caller waited [CANCELLED_WAIT_REPORT_AFTER] for its operation to end, as stderr was told. A test
     * binary's stderr is not always collected, so a failure report carries it too.
     */
    private val lastLongCancelWait = AtomicReference<LongCancelWait>(LongCancelWait.None)

    /** Open sockets. The last close asks the loop to release the ring once it is idle. */
    internal val activeSocketCount = AtomicInt(0)

    /** Sockets currently counted as open; the last one's close releases the ring. */
    val activeSockets: Int get() = activeSocketCount.value

    internal val state = AtomicReference<PollerState>(PollerState.Idle)

    /** The eventfd the loop sleeps on, or -1 while none is open. */
    internal val wakeupFd = AtomicInt(-1)

    /** 1 while the loop is about to sleep or sleeping in `io_uring_wait_cqe_timeout`. */
    internal val pollerSleeping = AtomicInt(0)

    private val pollerWorker = AtomicReference<PollerWorker>(PollerWorker.None)

    /** The worker thread's own id, from its first loop on; 0 before. There is one worker thread for the process. */
    internal val pollerThread = AtomicLong(0L)

    /**
     * Whether this is the worker thread, where a completion resumes its caller inline when the caller has no thread of its own
     * (`Dispatchers.Unconfined`). What waits for the loop's answer must not wait here: the loop is what would answer.
     */
    private fun isOnPollerThread(): Boolean = pthread_self().toLong() == pollerThread.value

    /** Sockets whose close began and whose descriptor is not yet closed: a goodbye still draining counts here. */
    private val closingSockets = MutableStateFlow(0)

    /** A close began on a descriptor (see [awaitClosesEnded]). Paired with exactly one [onCloseEnded]. */
    fun onCloseBegun() {
        closingSockets.update { it + 1 }
    }

    /** The close [onCloseBegun] counted is over: its descriptor is closed and uncounted, or it never had one. */
    fun onCloseEnded() {
        closingSockets.update { it - 1 }
    }

    /**
     * Suspends until every close that began has ended. A socket nobody closed does not hold this up, so what is still
     * counted open in [activeSockets] afterwards was never closed; a goodbye is bounded by its own limit.
     */
    suspend fun awaitClosesEnded() {
        closingSockets.first { it == 0 }
    }

    /** Called when a socket is opened: counts it, and answers the seat that uncounts it when it closes. */
    fun onSocketOpened(): SocketSeat {
        activeSocketCount.incrementAndGet()
        return SocketSeat.Counted()
    }

    /**
     * A counted socket closed; the last close asks the loop to release the ring if idle. Reached only through a [SocketSeat], which
     * lets each socket's close through once, so the count is exactly the sockets open and never goes below zero.
     */
    internal fun onSocketClosed() {
        if (activeSocketCount.decrementAndGet() == 0) releaseIfIdle(state.value)
    }

    /** Reads of files that are on the ring or on their way to it. */
    private val activeFileReadCount = AtomicInt(0)

    /** Reads of files under way on the ring. They are no sockets: they keep the ring while they run and no longer. */
    val activeFileReads: Int get() = activeFileReadCount.value

    /** A read of a file goes to the ring. Paired with exactly one [onFileReadEnded]. */
    fun onFileReadBegun() {
        activeFileReadCount.incrementAndGet()
    }

    /**
     * The read [onFileReadBegun] counted is over. A socket that closed meanwhile was refused the release of the ring because of the read,
     * so the last read asks again, and waits for no answer: whoever reads a file has nothing to do with the ring.
     */
    fun onFileReadEnded() {
        if (activeFileReadCount.decrementAndGet() == 0) askForRelease(state.value)
    }

    /**
     * Asks [observed], the life the last close saw, to release its ring if it is idle, and blocks until it
     * answers. Unlike [stop], this never fails an operation: only the loop knows what is in flight — a
     * connect is not counted as a socket until it completes, and a socket can open after the count reached
     * zero — so an operation in flight or a socket open makes it refuse and keep running, and a later last
     * close asks again.
     *
     * On the loop's own thread the request is only left: the loop takes it on its next turn, once this returned.
     */
    internal fun releaseIfIdle(observed: PollerState) {
        val asked = askForRelease(observed)
        if (asked !is ReleaseAsked.Waiting || isOnPollerThread()) return
        if (runBlocking { asked.answer.await() } == IdleRelease.Released) {
            runBlocking { asked.life.ended.await() }
        }
    }

    /** Leaves the request of [releaseIfIdle] for [observed] and wakes the loop. */
    private fun askForRelease(observed: PollerState): ReleaseAsked {
        if (observed !is PollerState.Running || activeSocketCount.value > 0) return ReleaseAsked.Needless
        val answer = CompletableDeferred<IdleRelease>()
        // A request already waiting is answered for both; an ended life has nothing to release.
        if (!observed.idleRelease.compareAndSet(IdleReleaseSlot.None, IdleReleaseSlot.Asked(answer))) return ReleaseAsked.Needless
        writeWakeup()
        return ReleaseAsked.Waiting(observed, answer)
    }

    /** The loop's life right now. */
    internal val pollerState: PollerState get() = state.value

    /** Whether the running loop's queue holds no submission it has not yet put on the ring. True with no loop running. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val submissionQueueIsEmpty: Boolean get() = state.value.let { it !is PollerState.Running || it.queue.isEmpty }

    /**
     * Worker threads this manager has created. The worker is kept across [cleanup], so a start/stop
     * cycle must not add one.
     */
    val pollerDispatchersCreated = AtomicInt(0)

    /**
     * Rings created and released over the process lifetime. `created - released` is the number alive:
     * every ring is charged to the process until `io_uring_queue_exit`, so this ledger is what reads an
     * `io_uring_setup` `ENOMEM` as a leak or as a budget exhausted by something else.
     */
    val ringsCreated = AtomicInt(0)
    val ringsReleased = AtomicInt(0)

    /** Rings alive now: one while any transport of the process has an operation or a socket, none after the idle release. */
    val liveRings: Int get() = ringsCreated.value - ringsReleased.value

    /** Cancel SQEs submitted by [cancelOperation]. */
    val cancelSubmitCount = AtomicInt(0)

    /** Cancel SQEs submitted because an operation's deadline passed. */
    val timeoutCancelSubmitCount = AtomicInt(0)

    /**
     * The `io_uring_queue_init_params` call ring setup makes. A test substitutes one that refuses, to
     * drive the setup-failure path without a kernel.
     */
    internal val queueInit =
        AtomicReference<QueueInit> { ring, params ->
            io_uring_queue_init_params(queueDepth.toUInt(), ring, params)
        }

    /**
     * Runs on the event loop thread the moment a life has granted an idle release, before its queue
     * closes. A test uses it to send into that window, as a caller that read the life just before the
     * state moved off it would.
     */
    internal val idleReleaseGranted = AtomicReference<(PollerState.Running) -> Unit> { }

    /**
     * What the loop thread leaves for a failure report: plain fields it alone writes, so a turn pays ordinary stores and no
     * fence. A report reads them from another thread without ordering: a best-effort look, never a consistent cut, and never
     * something to decide on.
     */
    internal var loopTurns = 0L

    /** What the last wait returned: 0 or a CQE, `-ETIME`, or another `-errno`. */
    internal var lastWaitResult = 0

    /** Operations the loop holds on the ring, as of its last turn. */
    internal var pendingOperations = 0

    /** Submissions the loop has taken off its queue; compare with [nextUserDataCounter] (every submission and cancel draws one). */
    internal var submissionsPrepared = 0L

    /** Wake-ups the loop has drained from the eventfd. */
    internal var wakeupsDrained = 0L

    /** Wake-ups written to the eventfd by submitters, only while the loop was marked asleep. */
    internal val wakeupsWritten = AtomicLong(0L)

    /** Completions the kernel dropped to its overflow list, as the loop last read the ring's counter. */
    internal var completionsOverflowed = 0

    /** Whether an event loop is running its turns. */
    internal var loopRunning = false

    /** The loop's own state for a failure report: is it turning, what it holds and has not yet picked up. */
    private fun loopLine(): String =
        "loop: running=$loopRunning turns=$loopTurns lastWaitResult=$lastWaitResult " +
            "pendingOperations=$pendingOperations submissionsIssued=${nextUserDataCounter.value - 1} " +
            "prepared=$submissionsPrepared queueEmpty=$submissionQueueIsEmpty " +
            "wakeups(written=${wakeupsWritten.value} drained=$wakeupsDrained) cqOverflow=$completionsOverflowed " +
            "(best-effort: counters the loop thread stores, read without ordering)"

    private fun loopLineOrWhyNot(): String =
        try {
            loopLine()
        } catch (e: Throwable) {
            "loop: unreadable ($e)"
        }

    /**
     * What the loop holds on the ring, each operation with its kind, descriptor, buffer address, deadline and age, written by the
     * loop's own thread (only it may read its table). Failure path only: the normal path pays the loop's one load of
     * [holdingRequest] a turn. A loop that does not answer within [HOLDING_WAIT] is itself the finding: its thread is not turning.
     */
    private fun holdingReport(): String {
        if (!loopRunning) return "  holds: no loop is running"
        if (isOnPollerThread()) return "  holds: asked on the loop's own thread, which cannot answer itself"
        val answer = CompletableDeferred<String>()
        val ask = HoldingRequest.Asked(answer)
        if (!holdingRequest.compareAndSet(HoldingRequest.None, ask)) return "  holds: another report is asking"
        try {
            writeWakeup()
            return runBlocking { withTimeoutOrNull(HOLDING_WAIT) { answer.await() } }
                ?: "  holds: the loop did not answer within $HOLDING_WAIT (its thread is not turning)"
        } finally {
            holdingRequest.compareAndSet(ask, HoldingRequest.None)
        }
    }

    /** This manager's state plus the host's, for a failure report. Failure path only. */
    fun diagnosticSnapshot(): String =
        buildString {
            appendLine("io_uring manager ($IO_URING_MODULE):")
            appendLine(
                "  rings: created=${ringsCreated.value} released=${ringsReleased.value} " +
                    "live=${ringsCreated.value - ringsReleased.value} queueDepth=$queueDepth",
            )
            appendLine(
                "  poller: ${state.value} sleeping=${pollerSleeping.value} " +
                    "workersCreated=${pollerDispatchersCreated.value} activeSockets=${activeSocketCount.value} " +
                    "activeFileReads=${activeFileReadCount.value}",
            )
            appendLine("  ${loopLineOrWhyNot()}")
            appendLine(holdingReport())
            when (val told = lastLongCancelWait.value) {
                is LongCancelWait.Told -> appendLine("  last long cancel wait: ${told.line}")
                LongCancelWait.None -> Unit
            }
            append(ioUringHostReport())
        }

    /** The worker's scope, making the worker thread on the first ask and keeping it for the process. */
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    private fun pollerScope(): CoroutineScope {
        while (true) {
            when (val worker = pollerWorker.value) {
                is PollerWorker.Started -> return worker.scope
                is PollerWorker.None -> {
                    val dispatcher = newSingleThreadContext(IO_URING_POLLER_THREAD)
                    val started = PollerWorker.Started(dispatcher, CoroutineScope(dispatcher + SupervisorJob()))
                    if (pollerWorker.compareAndSet(PollerWorker.None, started)) {
                        pollerDispatchersCreated.incrementAndGet()
                        return started.scope
                    }
                    started.scope.cancel()
                    dispatcher.close()
                }
            }
        }
    }

    /** The ring the running loop owns. */
    fun getRing(): CPointer<io_uring> =
        when (val held = ringRef.value) {
            is RingHandle.Held -> held.ring
            is RingHandle.None -> throw IoUringFailure(EINVAL, "IoUringManager not initialized")
        }

    /** Wakes the loop if it is sleeping: one `eventfd_write`, skipped while it is awake. */
    private fun wakePoller() {
        if (pollerSleeping.value == 1) writeWakeup()
    }

    internal fun writeWakeup() {
        val fd = wakeupFd.value
        // eventfd_write takes the value itself, so a wake-up allocates nothing (a memScoped here cost a MemScope and its
        // arena objects on the submitting thread each time the loop was asleep, which depends on timing).
        if (fd >= 0) {
            eventfd_write(fd, 1u)
            wakeupsWritten.incrementAndGet()
        }
    }

    /** The running loop's life, starting one if there is none. */
    private fun running(): PollerState.Running {
        while (true) {
            when (val current = state.value) {
                is PollerState.Running -> return current
                PollerState.Idle -> {
                    val life = PollerState.Running()
                    if (state.compareAndSet(PollerState.Idle, life)) {
                        launchLoop(life)
                        return life
                    }
                }
            }
        }
    }

    /** Runs [life]'s loop on the worker thread, after any loop still running there has returned. */
    internal fun launchLoop(life: PollerState.Running) {
        pollerScope().launch {
            try {
                eventLoop(life)
            } finally {
                life.ended.complete(Unit)
            }
        }
    }

    /** Hands [request] to the running loop, starting one if there is none. */
    private fun enqueue(request: SubmissionRequest) {
        while (true) {
            // A closed queue belongs to a life the state is moving off, so a later read sees its
            // successor or Idle.
            if (running().queue.trySend(request).isSuccess) {
                wakePoller()
                return
            }
        }
    }

    /** A fresh user_data value. */
    fun nextUserData(): Long = nextUserDataCounter.incrementAndGet()

    /**
     * Submits an operation and suspends until its CQE. [prepareOp] runs on the event loop thread.
     * Returns the CQE result: `>= 0` on success, `-errno` on failure. If no ring can be set up, throws
     * [IoUringFailure].
     *
     * On cancellation the kernel operation is cancelled and its CQE awaited before the CancellationException
     * propagates, so the kernel no longer holds the caller's buffers. The operation may have completed anyway:
     * its result goes to [abandoned], since the cancelled caller never sees it, and a result that is a resource,
     * such as an accepted descriptor, is released there.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun submitAndWait(
        abandoned: (result: Int) -> Unit = {},
        prepareOp: SqePreparer,
    ): Int = submit(Expiry.Never, abandoned, NoCompletion, prepareOp).unboundedResult()

    /**
     * As [submitAndWait] with no bound, but the operation is cancelled once [timeout] has passed on [marks]: the clock the
     * caller's configuration holds, which the kernel does not read (see [expiryAfter]). [onCompleted] runs on the event loop's
     * thread with the result, before the caller is resumed, when the operation completed with a result above zero. A
     * deadline that passes ends it as [RingCompletion.DeadlineExpired], never as an errno: the kernel's own `-ETIMEDOUT` stays
     * a [RingCompletion.Kernel] result.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun submitAndWait(
        timeout: Duration,
        marks: TimeSource,
        abandoned: (result: Int) -> Unit = {},
        onCompleted: (result: Int) -> Unit = NoCompletion,
        prepareOp: SqePreparer,
    ): RingCompletion = submit(expiryAfter(timeout, marks), abandoned, onCompleted, prepareOp)

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun submit(
        expiry: Expiry,
        abandoned: (result: Int) -> Unit,
        onCompleted: (result: Int) -> Unit,
        prepareOp: SqePreparer,
    ): RingCompletion {
        val userData = nextUserData()
        val deferred = CompletableDeferred<RingCompletion>()
        enqueue(SubmissionRequest(userData, deferred, expiry, SubmissionKind.Awaited, onCompleted, prepareOp))
        return awaitCompletion(userData, deferred, abandoned)
    }

    /**
     * A user_data value and its deferred for an operation submitted later with [submitRegistered], so
     * the caller knows the user_data (to cancel it) before the submission. Starts the loop.
     */
    fun registerOperation(): Pair<Long, CompletableDeferred<RingCompletion>> {
        running()
        return nextUserData() to CompletableDeferred()
    }

    /** Submits an operation registered with [registerOperation]; otherwise as [submitAndWait]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun submitRegistered(
        userData: Long,
        deferred: CompletableDeferred<RingCompletion>,
        timeout: Duration,
        marks: TimeSource,
        prepareOp: (sqe: CPointer<io_uring_sqe>) -> Unit,
    ): RingCompletion {
        enqueue(
            SubmissionRequest(
                userData,
                deferred,
                expiryAfter(timeout, marks),
                SubmissionKind.Awaited,
                prepareOp = SqePreparer { sqe, _ -> prepareOp(sqe) },
            ),
        )
        return awaitCompletion(userData, deferred, abandoned = {})
    }

    /**
     * Awaits [userData]'s completion. A cancelled caller still waits for the operation itself to end before
     * this returns: its next step is typically to close the descriptor the operation names, and an operation
     * the poller has not prepared yet would then be submitted against whatever the process opens next under
     * that number. The wait ends: the cancel is enqueued behind its target, so the kernel completes the
     * operation with `-ECANCELED` once it is submitted; a forced [stop] completes every pending operation;
     * an idle release never ends a life that holds one. A result the operation completed with anyway goes to
     * [abandoned].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitCompletion(
        userData: Long,
        deferred: CompletableDeferred<RingCompletion>,
        abandoned: (result: Int) -> Unit,
    ): RingCompletion {
        try {
            return deferred.await()
        } catch (e: CancellationException) {
            submitNoWaitUnsafe { sqe ->
                io_uring_prep_cancel64(sqe, userData.toULong(), 0)
            }
            withContext(NonCancellable) {
                if (withTimeoutOrNull(CANCELLED_WAIT_REPORT_AFTER) { deferred.join() } == null) {
                    // Still waiting: one of the reasons above has not held. Say so, and keep waiting — returning
                    // would hand the caller a descriptor an operation may yet be submitted against.
                    val line =
                        "io_uring: a cancelled operation (user_data=$userData) has not ended " +
                            "$CANCELLED_WAIT_REPORT_AFTER after its cancel; its caller waits on. state=${state.value}"
                    lastLongCancelWait.value = LongCancelWait.Told(line)
                    reportToStderr(line)
                    deferred.join()
                }
            }
            // A deferred failed by an ended life carries no result.
            if (deferred.getCompletionExceptionOrNull() == null) {
                when (val ended = deferred.getCompleted()) {
                    is RingCompletion.Kernel -> abandoned(ended.result)
                    // Cancelled by its deadline: it did nothing, so nothing is left for the caller to release.
                    RingCompletion.DeadlineExpired -> Unit
                }
            }
            throw e
        }
    }

    /** Fire-and-forget submission to the running loop, as [submitNoWaitUnsafe]. */
    suspend fun submitNoWait(prepareOp: (sqe: CPointer<io_uring_sqe>) -> Unit) {
        submitNoWaitUnsafe(prepareOp)
    }

    /**
     * Fire-and-forget submission to the running loop; dropped when no loop is running, since then no
     * operation is in flight for it to act on. Non-suspending, for cancellation handlers.
     */
    fun submitNoWaitUnsafe(prepareOp: (sqe: CPointer<io_uring_sqe>) -> Unit) {
        val request =
            SubmissionRequest(nextUserData(), CompletableDeferred(), Expiry.Never, SubmissionKind.FireAndForget) { sqe, _ ->
                prepareOp(sqe)
            }
        while (true) {
            val life =
                when (val seen = state.value) {
                    is PollerState.Running -> seen
                    is PollerState.Idle -> return
                }
            // A closed queue belongs to a life the state is moving off; what it held moves first, so the
            // next read sees the life this request must follow it into.
            if (life.queue.trySend(request).isSuccess) {
                wakePoller()
                return
            }
        }
    }

    /**
     * Cancels the in-flight operation [userData], so a parked recv completes promptly with
     * `-ECANCELED` rather than running out its timeout. The kernel matches by user_data, not fd, so
     * this is safe after the fd is closed or reused. Non-suspending; a no-op when no loop is running.
     */
    fun cancelOperation(userData: Long) {
        if (userData == 0L) return
        if (state.value !is PollerState.Running) return
        cancelSubmitCount.incrementAndGet()
        submitNoWaitUnsafe { sqe ->
            io_uring_prep_cancel64(sqe, userData.toULong(), 0)
        }
    }

    /**
     * Stops the running loop whatever it holds, and blocks until it has released the ring and the eventfd;
     * queued and in-flight operations complete with `-ECANCELED`. A last-socket close uses
     * [releaseIfIdle] instead, which never fails an operation. The next operation starts a new loop. The
     * worker thread is kept: closing its dispatcher blocks until the worker's own park expires, and an
     * idle worker does not keep the process alive. On the loop's own thread it does not wait: the loop ends once this returned.
     */
    fun cleanup() {
        stop(state.value)
    }

    /**
     * Stops [observed], the life a caller saw. Only that life: if it has already ended (stopped, or
     * withdrawn because its ring could not be set up), a loop started since is not this call's to stop.
     */
    internal fun stop(observed: PollerState) {
        if (observed !is PollerState.Running) return
        state.compareAndSet(observed, PollerState.Idle)
        // The loop checks the state before every sleep; this cuts a sleep already begun short.
        writeWakeup()
        if (isOnPollerThread()) return
        runBlocking { observed.ended.await() }
    }
}

/** One line to the process's stderr, for a diagnostic that must reach a CI log even when nothing else does. */
@OptIn(ExperimentalForeignApi::class)
private fun reportToStderr(line: String) {
    fputs("$line\n", stderr)
}
