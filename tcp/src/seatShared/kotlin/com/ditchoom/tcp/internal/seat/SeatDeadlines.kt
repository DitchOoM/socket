@file:OptIn(InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.chunk.Went
import com.ditchoom.io.chunk.WriterResume
import com.ditchoom.io.isElapsedBudget
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.DeadlineNode
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Rearmable
import com.ditchoom.io.loop.Wanted
import com.ditchoom.io.observedStall
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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

    override fun dueIn(timeout: Duration): Long = dueOfWait(last, loop.now().value, timeout).also { last = it }

    override fun arm(due: Long) = loop.port.arm(deadline, Nanos(due))

    /** Only posts to the loop when the deadline is armed: a wait that never parked has nothing to take back. */
    override fun disarm() {
        if (deadline.wanted() != Wanted.None) deadline.disarm()
    }
}

/**
 * The due of a read wait that begins at [now] (nanoseconds on the loop's clock) and lasts [timeout], after one named [last].
 * A due names its wait by value (the loop's fire reports it back), so it has to differ from [last] and is otherwise the time
 * the wait asked for, never later. Held strictly above every earlier due instead, a short read after a long one (a handshake's
 * connect-timeout read, then a read within 500 ms) was due when the long one was, and a TLS read ignored its own deadline
 * until the connect timeout had passed.
 */
internal fun dueOfWait(
    last: Long,
    now: Long,
    timeout: Duration,
): Long {
    val wanted = now + timeout.inWholeNanoseconds.coerceAtLeast(0L)
    return if (wanted == last) wanted + 1 else wanted
}

/** How a write that waited for the loop ended when its deadline passed first; [stall] is what the loop showed. */
internal class WriteDeadlineExpired(
    val stall: LocalStall,
    /** How many bytes of the write may be on the wire: with some the caller ends the link; with none it goes on. */
    val left: Long,
) : StacklessFailure()

/** What a timed write's caller was told, and so who told it: the first to set it answers, and nobody after. */
internal sealed interface WriteAnswer {
    data object NotYet : WriteAnswer

    /** The write's own end, done or failed. */
    data object ByTheWrite : WriteAnswer

    /** The deadline, which fell due first. */
    data object ByTheDeadline : WriteAnswer
}

/**
 * A write with a deadline of its own, armed only if the write has to wait: one that completes inline never makes the
 * deadline node. The deadline runs [run] on the loop, which fails the waiting caller; the write is then given up like a
 * cancelled one (a queued write is skipped, one in a gather closes the link).
 */
internal class TimedWrite(
    override val buffer: ReadBuffer,
    private val resume: WriterResume,
    private val stall: () -> LocalStall,
) : PendingWrite(),
    Runnable {
    lateinit var cont: CancellableContinuation<Unit>
    lateinit var node: DeadlineNode

    /** One word for both sides: the write may end on its owner's thread in the moment the deadline falls due on the loop's. */
    private val answer = AtomicReference<WriteAnswer>(WriteAnswer.NotYet)

    init {
        arm()
    }

    override val callerGaveUp: Boolean get() = cont.isCancelled || answer.load() === WriteAnswer.ByTheDeadline

    override fun written() = tell(WriteAnswer.ByTheWrite, Result.success(Unit))

    override fun failed(cause: Throwable) = tell(WriteAnswer.ByTheWrite, Result.failure(cause))

    private fun tell(
        who: WriteAnswer,
        result: Result<Unit>,
    ) {
        if (answer.compareAndSet(WriteAnswer.NotYet, who)) resume.resume(cont, result)
    }

    /** Takes the deadline back, if the write waited long enough to make one. */
    fun disarm() {
        if (::node.isInitialized) node.disarm()
    }

    /** Loop thread: the deadline fell due. */
    override fun run() {
        tell(WriteAnswer.ByTheDeadline, Result.failure(WriteDeadlineExpired(stall(), left = 0)))
    }
}

/**
 * Writes all of [buffer] within [timeout]. The deadline is armed on the seat's loop only once the write has to wait,
 * and disarmed when the wait ends; a write that completes inline allocates the write and nothing more. Throws
 * [WriteDeadlineExpired] when the deadline passed first, after giving the write up: with a part of it out the caller closes the socket.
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
        writer.giveUp(write, expired = gaveUp.isElapsedBudget())
        throw gaveUp
    } catch (expired: WriteDeadlineExpired) {
        writer.giveUp(write, expired = true)
        when (val went = write.went()) {
            // Its last bytes left as the deadline fired: a timeout would have the caller send it again.
            Went.Whole -> Unit
            Went.Nothing -> throw expired
            is Went.Part -> throw WriteDeadlineExpired(expired.stall, went.bytes)
        }
    } finally {
        write.disarm()
    }
    return total
}
