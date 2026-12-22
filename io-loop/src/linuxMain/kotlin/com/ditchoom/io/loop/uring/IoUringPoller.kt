@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import platform.posix.EBUSY
import platform.posix.pthread_self
import platform.posix.usleep
import kotlin.concurrent.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// The poller's side of the engine: the ring's setup and the event loop that owns it, one life at a time. [IoUringManager] holds the
// process's state and the callers' side; both sides share it.

/** user_data reserved for the eventfd wakeup poll's CQEs. */
internal const val EVENTFD_USER_DATA = 0L

/** The longest the loop sleeps in the kernel at a time: also what it sleeps when no operation has a deadline. */
private val DEFAULT_POLL_TIMEOUT = 1.seconds

/**
 * The ring, created through [setUpIoUring] if there is none yet.
 *
 * MUST be called on the event loop thread (SINGLE_ISSUER binds the ring to its creating thread).
 */
internal fun IoUringManager.initRing(): CPointer<io_uring> {
    when (val held = ringRef.value) {
        is RingHandle.Held -> return held.ring
        is RingHandle.None -> Unit
    }

    val ptr = nativeHeap.alloc<io_uring>().ptr
    val params = nativeHeap.alloc<io_uring_params>()
    val init = queueInit.value
    val setup =
        setUpIoUring({ micros -> usleep(micros.toUInt()) }) { flags ->
            memset(params.ptr, 0, sizeOf<io_uring_params>().convert())
            params.flags = flags
            init(ptr, params.ptr)
        }
    nativeHeap.free(params)
    return when (setup) {
        RingSetup.Created -> {
            ringsCreated.incrementAndGet()
            ringRef.value = RingHandle.Held(ptr)
            ptr
        }
        is RingSetup.Refused -> {
            nativeHeap.free(ptr)
            val refused = setup.final.errno
            throw IoUringFailure(
                refused,
                "Failed to initialize io_uring: ${strerror(refused)?.toKString() ?: "Unknown error"} " +
                    "(errno=$refused). Native Linux sockets require Linux kernel 5.1+ with io_uring allowed. " +
                    "Likely causes: a container seccomp profile that blocks io_uring (Docker 25+ and Kubernetes " +
                    "RuntimeDefault do by default; run with a profile that allows io_uring_setup, io_uring_enter " +
                    "and io_uring_register, or seccomp=unconfined), the kernel.io_uring_disabled sysctl, or a " +
                    "kernel older than 5.1. " +
                    "Attempts: ${setup.describe()}\n" +
                    diagnosticSnapshot(),
            )
        }
    }
}

/** Opens the eventfd and arms a multi-shot poll on it. On the event loop thread. */
internal fun IoUringManager.setupEventfd(ring: CPointer<io_uring>) {
    val fd = eventfd(0u, EFD_NONBLOCK)
    if (fd < 0) {
        throw IoUringFailure(errno, "Failed to create eventfd: errno=$errno")
    }
    wakeupFd.value = fd

    val sqe =
        io_uring_get_sqe(ring)
            ?: throw IoUringFailure(EBUSY, "Failed to get SQE for eventfd poll registration")
    io_uring_prep_poll_multishot(sqe, fd, POLLIN.toUInt())
    io_uring_sqe_set_data64(sqe, EVENTFD_USER_DATA.toULong())
    io_uring_submit(ring)
}

/** Resets the eventfd counter after a wakeup. On the event loop thread. */
internal fun IoUringManager.drainEventfd(buf: CPointer<eventfd_tVar>) {
    val fd = wakeupFd.value
    if (fd >= 0) {
        eventfd_read(fd, buf)
        wakeupsDrained++
    }
}

/**
 * Ends [life]: the state moves off it unless it already has, its idle-release slot closes (answering
 * a request still waiting with [IdleRelease.Released], since the life ends either way), its queue
 * closes, and every submission still queued for it is handed to [fail].
 */
internal inline fun IoUringManager.endLife(
    life: PollerState.Running,
    fail: (CompletableDeferred<RingCompletion>) -> Unit,
) {
    closeLife(life)
    while (true) {
        val request = life.queue.tryReceive().getOrNull() ?: break
        fail(request.deferred)
    }
}

internal fun IoUringManager.closeLife(life: PollerState.Running) {
    state.compareAndSet(life, PollerState.Idle)
    when (val asked = life.idleRelease.getAndSet(IdleReleaseSlot.Ended)) {
        is IdleReleaseSlot.Asked -> asked.answer.complete(IdleRelease.Released)
        IdleReleaseSlot.None, IdleReleaseSlot.Ended -> Unit
    }
    life.queue.close()
}

/**
 * Hands the idle-releasing [life] on. Its queue is closed first, while the state is still [life], so
 * what is left in it is final: a sender that reads [life] now finds the queue closed and retries until
 * the state has moved. A submission still queued was sent after the loop's last drain and never
 * reached a ring. If one is still awaited, they all go, in order, into a successor's queue before the
 * successor is published, so nothing sent later — a cancel naming one of them included — can reach a
 * ring ahead of them. Otherwise the state goes idle: a fire-and-forget left over can only aim at an
 * operation in flight here — there are none — or queued ahead of it, and nothing is.
 *
 * Returns how the loop exits: [LoopExit.Stopped] when a [stop] moved the state off [life] first, in
 * which case the leftovers are failed as a stopped life's are.
 */
internal fun IoUringManager.handOnIdle(
    life: PollerState.Running,
    answer: CompletableDeferred<IdleRelease>,
): LoopExit {
    life.queue.close()
    val leftover = ArrayList<SubmissionRequest>()
    while (true) leftover += life.queue.tryReceive().getOrNull() ?: break
    val next: PollerState =
        if (leftover.any { it.kind == SubmissionKind.Awaited && !it.deferred.isCompleted }) {
            PollerState.Running().also { successor -> leftover.forEach { successor.queue.trySend(it) } }
        } else {
            PollerState.Idle
        }
    if (!state.compareAndSet(life, next)) {
        leftover.forEach { it.deferred.complete(RingCompletion.Kernel(-ECANCELED)) }
        // The request was taken off the slot, so only this answers it; the life ends either way.
        answer.complete(IdleRelease.Released)
        return LoopExit.Stopped
    }
    if (next is PollerState.Running) launchLoop(next)
    return LoopExit.Idle(answer)
}

/**
 * One life's event loop, on the worker thread. It runs while the state is [life]: drain the queue
 * onto the ring, submit, sleep until a CQE, a deadline or a wakeup, complete the waiters, cancel
 * what expired. A ring that cannot be set up ends the life with every queued submission failed by
 * [IoUringFailure].
 */
internal fun IoUringManager.eventLoop(life: PollerState.Running) {
    pollerThread.value = pthread_self().toLong()
    // Stopped before this life reached the thread: nothing to set up.
    if (state.value !== life) {
        endLife(life) { it.complete(RingCompletion.Kernel(-ECANCELED)) }
        return
    }
    val ring =
        try {
            initRing().also(::setupEventfd)
        } catch (e: IoUringFailure) {
            endLife(life) { it.completeExceptionally(e) }
            return
        }

    // Only this thread touches it.
    val pendingOps = HashMap<Long, PendingOperation>()

    val cqePtr = nativeHeap.alloc<CPointerVar<io_uring_cqe>>()
    val ts = nativeHeap.alloc<__kernel_timespec>()
    val drained = nativeHeap.alloc<eventfd_tVar>()

    val exit = AtomicReference<LoopExit>(LoopExit.Stopped)
    loopRunning = true
    try {
        while (state.value === life) {
            loopTurns++
            // 0. A last-socket close asked this life to release its ring if idle. What is queued
            //    now was sent before the question, so it is taken in before the answer.
            when (val asked = life.idleRelease.getAndSet(IdleReleaseSlot.None)) {
                IdleReleaseSlot.None, IdleReleaseSlot.Ended -> Unit
                is IdleReleaseSlot.Asked -> {
                    if (drainSubmissionChannel(ring, life.queue, pendingOps)) {
                        io_uring_submit(ring)
                    }
                    if (pendingOps.isEmpty() && activeSocketCount.value == 0 && state.value === life) {
                        idleReleaseGranted.value(life)
                        exit.value = handOnIdle(life, asked.answer)
                        break
                    }
                    asked.answer.complete(IdleRelease.Refused)
                }
            }

            // 1. Mark sleeping BEFORE the drain: a submission that lands after the drain sees the
            //    flag and writes the eventfd, which wakes step 4.
            pollerSleeping.value = 1

            // 2. Queue → SQEs.
            val hasNewSubmissions = drainSubmissionChannel(ring, life.queue, pendingOps)

            // 3. One submit for the batch.
            if (hasNewSubmissions) {
                io_uring_submit(ring)
            }

            // 4. Sleep until the earliest deadline, a CQE, or an eventfd wakeup.
            val timeout = calculateNextTimeout(pendingOps)
            ts.tv_sec = timeout.inWholeSeconds
            ts.tv_nsec = ((timeout.inWholeMilliseconds % 1000) * 1_000_000)
            val waitRet = io_uring_wait_cqe_timeout(ring, cqePtr.ptr, ts.ptr)
            pollerSleeping.value = 0
            publishTurn(ring, pendingOps.size, waitRet)
            when (val ask = holdingRequest.value) {
                is HoldingRequest.Asked -> ask.answer.complete(describeHolding(ring, pendingOps))
                HoldingRequest.None -> Unit
            }

            // 5. Cancel whatever expired.
            if (processExpiredOperations(ring, pendingOps)) {
                io_uring_submit(ring)
            }

            if (waitRet == -ETIME || waitRet == -ETIMEDOUT) {
                continue
            }
            if (waitRet < 0) {
                // EINTR or another error: the next iteration drains again.
                continue
            }

            // 6. Complete the waiters.
            do {
                val cqeVal = cqePtr.value ?: break
                val userData = io_uring_cqe_get_data64(cqeVal).toLong()
                val result = cqeVal.pointed.res
                val flags = cqeVal.pointed.flags
                io_uring_cqe_seen(ring, cqeVal)

                if (userData == EVENTFD_USER_DATA) {
                    drainEventfd(drained.ptr)
                    // Without IORING_CQE_F_MORE the multi-shot poll has ended; re-arm it.
                    if (flags.toInt() and IORING_CQE_F_MORE.toInt() == 0) {
                        val pollSqe = io_uring_get_sqe(ring)
                        if (pollSqe != null) {
                            val fd = wakeupFd.value
                            if (fd >= 0) {
                                io_uring_prep_poll_multishot(pollSqe, fd, POLLIN.toUInt())
                                io_uring_sqe_set_data64(pollSqe, EVENTFD_USER_DATA.toULong())
                                io_uring_submit(ring)
                            }
                        }
                    }
                    continue
                }

                val op = pendingOps.remove(userData)
                if (op != null && !op.deferred.isCompleted) {
                    // An op our deadline cancelled completes as the deadline's, a result of its own kind: -ETIMEDOUT is the kernel's
                    // word for TCP giving up, and stays the kernel's. Unless data arrived before the cancel landed (result >= 0).
                    // The deferred completes only now, on the CQE, so the caller frees its buffer only after the kernel is done with it.
                    val completion = completionOf(op.cancel, result)
                    if (result > 0) op.onCompleted(result)
                    op.deferred.complete(completion)
                }
            } while (io_uring_peek_cqe(ring, cqePtr.ptr) >= 0)
        }
    } finally {
        loopRunning = false
        nativeHeap.free(ts)
        nativeHeap.free(drained)
        nativeHeap.free(cqePtr)

        // Empty on an idle exit: the release was granted only with nothing in flight.
        pendingOps.values.forEach { it.deferred.complete(RingCompletion.Kernel(-ECANCELED)) }
        pendingOps.clear()

        // The eventfd and the ring are torn down on this thread, never under a concurrent
        // io_uring_wait_cqe_timeout.
        val fd = wakeupFd.getAndSet(-1)
        if (fd >= 0) close(fd)

        when (val held = ringRef.getAndSet(RingHandle.None)) {
            is RingHandle.Held -> {
                io_uring_queue_exit(held.ring)
                nativeHeap.free(held.ring)
                ringsReleased.incrementAndGet()
            }
            is RingHandle.None -> Unit
        }

        when (val ended = exit.value) {
            LoopExit.Stopped -> endLife(life) { it.complete(RingCompletion.Kernel(-ECANCELED)) }
            is LoopExit.Idle -> {
                closeLife(life)
                ended.answer.complete(IdleRelease.Released)
            }
        }
    }
}

/** Stores what a failure report reads about the loop (see [IoUringManager.loopTurns]): plain stores and a read of the ring's overflow count. */
private fun IoUringManager.publishTurn(
    ring: CPointer<io_uring>,
    pending: Int,
    waitResult: Int,
) {
    lastWaitResult = waitResult
    pendingOperations = pending
    ring.pointed.cq.koverflow
        ?.pointed
        ?.value
        ?.let { completionsOverflowed = it.toInt() }
}

/** Time until the earliest live deadline, or [DEFAULT_POLL_TIMEOUT]. On the event loop thread. */
internal fun IoUringManager.calculateNextTimeout(pendingOps: HashMap<Long, PendingOperation>): Duration {
    var earliest = Duration.INFINITE

    // values, not entries: the map's entry iterator allocates an entry object per pending operation per loop turn,
    // and with TCP and UDP on one ring a parked receive stays pending through every turn of the other's traffic.
    for (op in pendingOps.values) {
        val deadline =
            when (val expiry = op.expiry) {
                is Expiry.At -> expiry.mark
                is Expiry.Never -> continue
            }
        // Already cancel-requested: only its CQE is awaited. Counting it would peg the wait at
        // zero and spin until that CQE lands.
        if (op.cancel is CancelState.Requested) continue
        val remaining = -deadline.elapsedNow()
        if (remaining < earliest) earliest = remaining
    }

    // No live deadline leaves earliest at the identity of the minimum. A deadline is judged on its caller's clock, which
    // the kernel's timer does not follow, so the sleep is one slice at most: a clock a simulation moved is read again then.
    return when {
        earliest == Duration.INFINITE -> DEFAULT_POLL_TIMEOUT
        earliest.isNegative() -> Duration.ZERO
        else -> minOf(earliest, DEFAULT_POLL_TIMEOUT)
    }
}

/**
 * Submits an `io_uring_prep_cancel64` for every operation whose deadline has passed. The operation
 * stays in [pendingOps] until the kernel delivers its CQE, because the kernel may still hold its
 * buffer: completing it here would let the caller free memory a later datagram is written into.
 * On the event loop thread. True if any cancel SQE was prepared (the caller submits).
 */
internal fun IoUringManager.processExpiredOperations(
    ring: CPointer<io_uring>,
    pendingOps: HashMap<Long, PendingOperation>,
): Boolean {
    var submittedCancel = false
    for (op in pendingOps.values) {
        val userData = op.userData
        val deadline =
            when (val expiry = op.expiry) {
                is Expiry.At -> expiry.mark
                is Expiry.Never -> continue
            }
        if (op.cancel is CancelState.Requested || op.deferred.isCompleted) continue
        if (!deadline.hasPassedNow()) continue
        val sqe = io_uring_get_sqe(ring) ?: break // ring full — retry next iteration
        io_uring_prep_cancel64(sqe, userData.toULong(), 0)
        // The cancel's own CQE carries a fresh userData, which no pending op claims; the original
        // op's CQE completes the deferred.
        io_uring_sqe_set_data64(sqe, nextUserData().toULong())
        op.cancel = CancelState.Requested
        timeoutCancelSubmitCount.incrementAndGet()
        submittedCancel = true
    }
    return submittedCancel
}

/** Moves [queue]'s submissions onto the ring. On the event loop thread. True if any SQE was prepared. */
internal fun IoUringManager.drainSubmissionChannel(
    ring: CPointer<io_uring>,
    queue: Channel<SubmissionRequest>,
    pendingOps: HashMap<Long, PendingOperation>,
): Boolean {
    var submitted = false
    while (true) {
        val request = queue.tryReceive().getOrNull() ?: break

        // Already completed (e.g. its caller was cancelled): nothing to submit.
        if (request.deferred.isCompleted) continue

        submissionsPrepared++
        pendingOps[request.userData] = PendingOperation(request.userData, request.deferred, request.expiry, request.onCompleted)

        // A full queue is handed to the kernel, which empties it, so an operation never fails because others came with it.
        val sqe =
            io_uring_get_sqe(ring) ?: run {
                io_uring_submit(ring)
                io_uring_get_sqe(ring)
            }
        if (sqe == null) {
            // The kernel takes nothing now: the caller sees a failure.
            request.deferred.complete(RingCompletion.Kernel(-EBUSY))
            pendingOps.remove(request.userData)
            continue
        }

        request.prepareOp.prepare(sqe, request.userData)
        io_uring_sqe_set_data64(sqe, request.userData.toULong())
        submitted = true
    }
    return submitted
}
