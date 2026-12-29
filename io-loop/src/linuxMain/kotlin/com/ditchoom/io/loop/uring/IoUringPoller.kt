@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.EAGAIN
import platform.posix.ENOSYS
import platform.posix.pthread_self
import platform.posix.usleep

// The poller's side of the engine: the ring's setup and the event loop that owns it, one life at a time. [IoUringManager] holds the
// process's state and the callers' side; both sides share it.

/** user_data reserved for the eventfd wakeup poll's CQEs. */
internal const val EVENTFD_USER_DATA = 0L

/**
 * The ring, created through [setUpIoUring] if there is none yet.
 *
 * MUST be called on the event loop thread (SINGLE_ISSUER binds the ring to its creating thread).
 */
internal fun IoUringEngine.initRing(): CPointer<io_uring> {
    when (val held = ringRef.value) {
        is RingHandle.Held -> return held.ring
        is RingHandle.None -> Unit
    }

    val ptr = nativeHeap.alloc<io_uring>().ptr
    val params = nativeHeap.alloc<io_uring_params>()
    val init = queueInit
    val setup =
        setUpIoUring({ micros -> usleep(micros.toUInt()) }) { flags ->
            memset(params.ptr, 0, sizeOf<io_uring_params>().convert())
            params.flags = flags
            init(ptr, params.ptr)
        }
    val features = params.features
    nativeHeap.free(params)
    return when (setup) {
        RingSetup.Created -> {
            if (kernelBefore513(features)) {
                io_uring_queue_exit(ptr)
                nativeHeap.free(ptr)
                throw IoUringFailure(
                    ENOSYS,
                    "This kernel's io_uring is too old: native Linux sockets need kernel 5.13+ (or 5.10.162+), the first with a poll " +
                        "that stays armed (features=0x${features.toString(16)}).\n" + ioUringHostReport(),
                )
            }
            ringsCreated.incrementAndGet().let { }
            ringRef.value = RingHandle.Held(ptr)
            ptr
        }
        is RingSetup.Refused -> {
            nativeHeap.free(ptr)
            val refused = setup.final.errno
            throw IoUringFailure(
                refused,
                "Failed to initialize io_uring: ${strerror(refused)?.toKString() ?: "Unknown error"} " +
                    "(errno=$refused). Native Linux sockets require Linux kernel 5.13+ with io_uring allowed. " +
                    "Likely causes: a container seccomp profile that blocks io_uring (Docker 25+ and Kubernetes " +
                    "RuntimeDefault do by default; run with a profile that allows io_uring_setup, io_uring_enter " +
                    "and io_uring_register, or seccomp=unconfined), the kernel.io_uring_disabled sysctl, or a " +
                    "kernel older than 5.13. " +
                    "Attempts: ${setup.describe()}\n" +
                    diagnosticSnapshot(),
            )
        }
    }
}

/**
 * Opens the eventfd the loop is woken by, unless an earlier life of the loop did. It is never closed: any thread may be about to
 * write to it, and the number of a closed descriptor names whatever the process opens next. On the event loop thread.
 */
internal fun IoUringEngine.openWakeEvent() {
    if (wakeEvent.value is WakeEvent.Open) return
    val fd = eventfd(0u, EFD_NONBLOCK or EFD_CLOEXEC)
    if (fd < 0) {
        throw IoUringFailure(errno, "Failed to create eventfd: errno=$errno")
    }
    wakeEvent.value = WakeEvent.Open(fd)
}

/** Prepares the multi-shot poll that wakes the loop. The submission queue has a free place ([RingLoop.hasRoom]). */
internal fun IoUringEngine.armWakePoll(ring: CPointer<io_uring>): WakePoll =
    when (val event = wakeEvent.value) {
        is WakeEvent.Open -> {
            val sqe = freeEntry(ring)
            io_uring_prep_poll_multishot(sqe, event.fd, POLLIN.toUInt())
            io_uring_sqe_set_data64(sqe, EVENTFD_USER_DATA.toULong())
            WakePoll.Armed
        }
        WakeEvent.None -> WakePoll.Ended
    }

/** The entry [RingLoop.hasRoom] promised. */
internal fun freeEntry(ring: CPointer<io_uring>): CPointer<io_uring_sqe> =
    io_uring_get_sqe(ring) ?: throw IoUringFailure(EAGAIN, "the submission queue had a free place and gave none")

/** Resets the eventfd counter after a wakeup. On the event loop thread. */
internal fun IoUringEngine.drainEventfd(buf: CPointer<eventfd_tVar>) {
    when (val event = wakeEvent.value) {
        is WakeEvent.Open -> {
            eventfd_read(event.fd, buf)
            wakeupsDrained++
        }
        WakeEvent.None -> Unit
    }
}

/**
 * Ends [life]: the state moves off it unless it already has, its idle-release slot closes (answering
 * a request still waiting with [IdleRelease.Released], since the life ends either way), its queue
 * closes, and every submission still queued for it is handed to [fail].
 */
internal inline fun IoUringEngine.endLife(
    life: PollerState.Running,
    fail: (SubmissionRequest) -> Unit,
) {
    closeLife(life)
    while (true) {
        when (val request = life.queue.tryReceive().getOrNull() ?: break) {
            is SubmissionRequest -> fail(request)
            // What it names is among those that end here.
            is CancelAsked -> Unit
        }
    }
}

internal fun IoUringEngine.closeLife(life: PollerState.Running) {
    state.compareAndSet(life, PollerState.Idle).let { }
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
internal fun IoUringEngine.handOnIdle(
    life: PollerState.Running,
    wish: ReleaseWish,
): LoopExit {
    life.queue.close()
    val leftover = ArrayList<LoopRequest>()
    while (true) leftover += life.queue.tryReceive().getOrNull() ?: break
    val next: PollerState =
        if (leftover.any { it is SubmissionRequest && it.kind == SubmissionKind.Awaited && !it.deferred.isCompleted }) {
            PollerState.Running().also { successor -> leftover.forEach { successor.queue.trySend(it) } }
        } else {
            PollerState.Idle
        }
    if (!state.compareAndSet(life, next)) {
        leftover.forEach { if (it is SubmissionRequest) it.deferred.complete(RingCompletion.Kernel(-ECANCELED)) }
        // The request was taken off the slot, so only this answers it; the life ends either way.
        wish.answer(IdleRelease.Released)
        return LoopExit.Stopped
    }
    if (next is PollerState.Running) launchLoop(next)
    return LoopExit.Idle(wish)
}

/** Tells the closer behind this wish, if one waits. */
internal fun ReleaseWish.answer(told: IdleRelease) {
    when (this) {
        is ReleaseWish.Asked -> answer.complete(told)
        ReleaseWish.Kept, ReleaseWish.None -> Unit
    }
}

/**
 * One life's event loop, on the worker thread: [RingLoop] runs it while the state is [life]. A ring that cannot be set up ends the
 * life with every queued submission failed by [IoUringFailure].
 */
internal fun IoUringEngine.eventLoop(life: PollerState.Running) {
    pollerThread.value = pthread_self().toLong()
    // Stopped before this life reached the thread: nothing to set up.
    if (state.value !== life) {
        endLife(life) { it.deferred.complete(RingCompletion.Kernel(-ECANCELED)) }
        return
    }
    val ring =
        try {
            openWakeEvent()
            initRing()
        } catch (e: IoUringFailure) {
            endLife(life) { it.deferred.completeExceptionally(e) }
            return
        }
    RingLoop(this, life, ring, ringKernel).run()
}

/** Gives the ring back to the kernel, on the loop's thread: never under a wait on it. */
internal fun IoUringEngine.releaseRing() {
    when (val held = ringRef.getAndSet(RingHandle.None)) {
        is RingHandle.Held -> {
            io_uring_queue_exit(held.ring)
            nativeHeap.free(held.ring)
            ringsReleased.incrementAndGet().let { }
        }
        is RingHandle.None -> Unit
    }
}
