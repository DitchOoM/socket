@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LoopTells
import com.ditchoom.io.loop.CloseAccounts
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_queue_init_params
import com.ditchoom.io.loop.uring.linux.io_uring_sqe
import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlin.concurrent.AtomicInt

/** The process's ring as every transport of it uses it: one [IoUringEngine], on the system's kernel. */
@InternalIoApi
object IoUringManager {
    internal val engine =
        IoUringEngine(RealRingKernel, { ring, params -> io_uring_queue_init_params(QUEUE_DEPTH.toUInt(), ring, params) })

    private val closes = CloseAccounts()

    /** Where the observer of a connection on the ring hears of its loop. */
    val tells: LoopTells get() = engine.watch

    /** Sockets currently counted as open; the last one's close releases the ring. */
    val activeSockets: Int get() = engine.activeSockets

    /** Reads of files under way on the ring. They are no sockets: they keep the ring while they run and no longer. */
    val activeFileReads: Int get() = engine.activeFileReads

    /** Whether the running loop's queue holds no submission it has not yet taken. True with no loop running. */
    val submissionQueueIsEmpty: Boolean get() = engine.submissionQueueIsEmpty

    /** Worker threads created: one for the process, kept across [cleanup]. */
    val pollerDispatchersCreated: AtomicInt get() = engine.pollerDispatchersCreated

    /** Rings created over the process lifetime; see [liveRings]. */
    val ringsCreated: AtomicInt get() = engine.ringsCreated

    /** Rings released over the process lifetime; see [liveRings]. */
    val ringsReleased: AtomicInt get() = engine.ringsReleased

    /** Rings alive now: one while any transport of the process has an operation or a socket, none after the idle release. */
    val liveRings: Int get() = engine.liveRings

    /** Cancels asked for with [cancelOperation]. */
    val cancelSubmitCount: AtomicInt get() = engine.cancelSubmitCount

    /** Cancels of operations on the ring whose deadline passed. */
    val timeoutCancelSubmitCount: AtomicInt get() = engine.timeoutCancelSubmitCount

    /** A close began on a descriptor (see [awaitClosesEnded]). Paired with exactly one [onCloseEnded]. */
    fun onCloseBegun() = closes.begun()

    /** The close [onCloseBegun] counted is over: its descriptor is closed and uncounted, or it never had one. */
    fun onCloseEnded() = closes.ended()

    /**
     * Suspends until every close that began has ended. A socket nobody closed does not hold this up, so what is still
     * counted open in [activeSockets] afterwards was never closed; a goodbye is bounded by its own limit.
     */
    suspend fun awaitClosesEnded() {
        closes.underWay.first { it == 0 }
    }

    /** Called when a socket is opened: counts it, and answers the seat that uncounts it when it closes. */
    fun onSocketOpened(): SocketSeat = engine.onSocketOpened()

    /** A read of a file goes to the ring. Paired with exactly one [onFileReadEnded]. */
    fun onFileReadBegun() = engine.onFileReadBegun()

    /** The read [onFileReadBegun] counted is over. */
    fun onFileReadEnded() = engine.onFileReadEnded()

    /** The ring's state plus the host's, for a failure report. Failure path only. */
    fun diagnosticSnapshot(): String = engine.diagnosticSnapshot()

    /** The ring the running loop owns. */
    fun getRing(): CPointer<io_uring> = engine.getRing()

    /** A fresh user_data value. */
    fun nextUserData(): Long = engine.nextUserData()

    /** Submits an operation and suspends until its CQE: see [IoUringEngine.submitAndWait]. */
    suspend fun submitAndWait(
        abandoned: (result: Int) -> Unit = {},
        prepareOp: SqePreparer,
    ): Int = engine.submitAndWait(abandoned, prepareOp)

    /** As [submitAndWait] with no bound, but the operation is cancelled once [until] has come: see [IoUringEngine.submitAndWait]. */
    suspend fun submitAndWait(
        until: Expiry,
        abandoned: (result: Int) -> Unit = {},
        onCompleted: (result: Int) -> Unit = NoCompletion,
        prepareOp: SqePreparer,
    ): RingCompletion = engine.submitAndWait(until, abandoned, onCompleted, prepareOp)

    /** A user_data value and its deferred for an operation submitted later with [submitRegistered]. Starts the loop. */
    fun registerOperation(): Pair<Long, CompletableDeferred<RingCompletion>> = engine.registerOperation()

    /** Submits an operation registered with [registerOperation]; otherwise as [submitAndWait]. */
    suspend fun submitRegistered(
        userData: Long,
        deferred: CompletableDeferred<RingCompletion>,
        until: Expiry,
        prepareOp: (sqe: CPointer<io_uring_sqe>) -> Unit,
    ): RingCompletion = engine.submitRegistered(userData, deferred, until, prepareOp)

    /** Fire-and-forget submission to the running loop, as [submitNoWaitUnsafe]. */
    suspend fun submitNoWait(prepareOp: (sqe: CPointer<io_uring_sqe>) -> Unit) = engine.submitNoWait(prepareOp)

    /** Fire-and-forget submission to the running loop; dropped when no loop is running. Non-suspending, for cancellation handlers. */
    fun submitNoWaitUnsafe(prepareOp: (sqe: CPointer<io_uring_sqe>) -> Unit) = engine.submitNoWaitUnsafe(prepareOp)

    /**
     * Cancels the in-flight operation [userData], so a parked recv completes promptly with `-ECANCELED`. The kernel matches by user_data, not
     * fd, so this is safe after the fd is closed or reused. Non-suspending; a no-op when no loop is running.
     */
    fun cancelOperation(userData: Long) {
        if (userData != 0L) engine.cancelOperation(userData)
    }

    /**
     * As [cancelOperation], for an operation that names itself while it is prepared: [target] is read on the loop's thread, behind every
     * operation submitted before this call; 0 names none.
     */
    fun cancelOperation(target: () -> Long) = engine.cancelOperation(target)

    /**
     * Stops the running loop whatever it holds, and blocks until it has released the ring; queued and in-flight operations complete with
     * `-ECANCELED`. The next operation starts a new loop.
     */
    fun cleanup() = engine.cleanup()
}
