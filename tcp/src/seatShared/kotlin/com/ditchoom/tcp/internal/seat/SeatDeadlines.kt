@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LocalStall
import com.ditchoom.transport.io.PendingWrite
import com.ditchoom.transport.io.WriterResume
import com.ditchoom.transport.loop.ChannelLoop
import com.ditchoom.transport.loop.DeadlineNode
import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.Rearmable
import com.ditchoom.transport.loop.Wanted
import com.ditchoom.transport.observedStall
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/**
 * What the seat's loop shows as a deadline of its own fires: the lateness of the fire that is running (recorded before
 * its action runs) or a pass that has run long, whichever is greater. Read on the loop, once, as a timeout is made.
 */
@OptIn(InternalSocketApi::class)
internal fun ChannelLoop.stallNow(): LocalStall {
    val shown = lateness()
    return observedStall(maxOf(shown.latest, shown.passRunningFor))
}

/**
 * The seat's one read deadline, a [Rearmable] on its loop made once and armed only while a read waits, so a read that
 * finds bytes costs it nothing. [expire] runs on the loop when it falls due.
 */
internal class SeatReadDeadline(
    private val loop: ChannelLoop,
    private val expire: (due: Long, stall: LocalStall) -> Unit,
) : ReadDeadlines {
    private val deadline: Rearmable = loop.port.rearmable { due -> expire(due, loop.stallNow()) }

    /** Reads are one at a time, so the last due named is the reader's own. */
    private var last = 0L

    override fun dueIn(timeout: Duration): Long {
        val wanted = loop.now().value + timeout.inWholeNanoseconds.coerceAtLeast(0L)
        // Strictly increasing: a deadline that fires late for an earlier wait never names this one.
        last = maxOf(wanted, last + 1)
        return last
    }

    override fun arm(due: Long) = loop.port.arm(deadline, Nanos(due))

    /** Only posts to the loop when the deadline is armed: a wait that never parked has nothing to take back. */
    override fun disarm() {
        if (deadline.wanted() != Wanted.None) deadline.disarm()
    }
}

/** How a write that waited for the loop ended when its deadline passed first; [stall] is what the loop showed. */
internal class WriteDeadlineExpired(
    val stall: LocalStall,
) : StacklessFailure()

/** Whether a timed write's deadline fired. */
private sealed interface WriteExpiry {
    data object NotExpired : WriteExpiry

    class Fired(
        val stall: LocalStall,
    ) : WriteExpiry
}

/**
 * A write with a deadline of its own, armed only if the write has to wait: one that completes inline never makes the
 * deadline node. The deadline runs [run] on the loop, which fails the waiting caller; the write is then given up like a
 * cancelled one (a queued write is skipped, one in a gather closes the link).
 */
private class TimedWrite(
    override val buffer: ReadBuffer,
    private val resume: WriterResume,
    private val stall: () -> LocalStall,
) : PendingWrite(),
    Runnable {
    lateinit var cont: CancellableContinuation<Unit>
    lateinit var node: DeadlineNode

    @Volatile
    var expiry: WriteExpiry = WriteExpiry.NotExpired

    init {
        arm()
    }

    override val callerGaveUp: Boolean get() = cont.isCancelled || expiry is WriteExpiry.Fired

    override fun written() = resume.resume(cont, Result.success(Unit))

    override fun failed(cause: Throwable) = resume.resume(cont, Result.failure(cause))

    /** Takes the deadline back, if the write waited long enough to make one. */
    fun disarm() {
        if (::node.isInitialized) node.disarm()
    }

    /** Loop thread: the deadline fell due. */
    override fun run() {
        val fired = WriteExpiry.Fired(stall())
        expiry = fired
        resume.resume(cont, Result.failure(WriteDeadlineExpired(fired.stall)))
    }
}

/**
 * Writes all of [buffer] within [timeout]. The deadline is armed on the seat's loop only once the write has to wait,
 * and disarmed when the wait ends; a write that completes inline allocates the write and nothing more. Throws
 * [WriteDeadlineExpired] when the deadline passed first, after giving the write up: the caller closes the socket.
 */
internal suspend fun TcpSeat.writeWithin(
    buffer: ReadBuffer,
    timeout: Duration,
): Int {
    val total = buffer.remaining()
    if (total == 0) return 0
    val write = TimedWrite(buffer, resumeWrite) { loop.stallNow() }
    try {
        suspendCancellableCoroutine<Unit> { cont ->
            write.cont = cont
            writer.submit(write)
            // Armed after the submit, and only if it left the write waiting; a completion that lands first is disarmed below.
            if (cont.isActive) {
                write.node = loop.port.arm(Nanos(loop.now().value + timeout.inWholeNanoseconds.coerceAtLeast(0L)), write)
            }
        }
    } catch (gaveUp: CancellationException) {
        writer.giveUp(write)
        throw gaveUp
    } catch (expired: WriteDeadlineExpired) {
        writer.giveUp(write)
        throw expired
    } finally {
        write.disarm()
    }
    return total
}
