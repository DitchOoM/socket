package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readText
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.LocalStall
import com.ditchoom.io.read
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import kotlin.time.Duration

// Tests of one chunk at a time: the lent read, copied out inside its block, and answered as the exceptions the
// tests catch. Production code has no such helper: it reads in the block.

private fun policyOf(deadline: Duration): Deadline = if (deadline.isInfinite()) Deadline.UntilClosed else Deadline.Within(deadline)

/**
 * A read answered [End.WeClosed]: this side's own `close()` (a test's teardown closing the server and the sockets it accepted) ended it.
 * Typed so that a server handler a teardown cut short can be told from one that failed.
 */
class LocalCloseEndedRead(
    val end: End.WeClosed,
) : Exception(),
    FailureException {
    override val failure: FailureFacts get() = ClosedFault.Closed

    override val message: String get() = "A read answered $end"
}

/** The next chunk, copied; the caller frees it. Throws a [TransportException] when the link ended, a timeout when the deadline passed. */
suspend fun ByteIn.readBuffer(deadline: Duration = defaultDeadline()): PlatformBuffer = readBufferFrom(BufferFactory.Default, deadline)

/**
 * [readBuffer] from [factory]. The helpers that free their copy (readString, readInto) take it from the deterministic factory, whose
 * memory goes back at once: the default factory's is the garbage collector's, which a test of what a connection leaves behind would count.
 */
private suspend fun ByteIn.readBufferFrom(
    factory: BufferFactory,
    deadline: Duration,
): PlatformBuffer =
    read(policyOf(deadline)) { copy(factory) }.orReturn { why ->
        when (why) {
            End.PeerFinished -> throw TransportException(TransportFailure.Closed.EndOfStream)
            is End.PeerReset -> throw TransportException(TransportFailure.Closed.ConnectionReset())
            is DeadlinePassed -> throw TransportException(TransportFailure.Timeout.Read(deadline, LocalStall.Unsupported))
            is End.WeClosed -> throw LocalCloseEndedRead(why)
            else -> throw TransportException(ClosedFault.Answered(why))
        }
    }

suspend fun ByteIn.readString(
    charset: Charset = Charset.UTF8,
    deadline: Duration = defaultDeadline(),
): String {
    val buffer = readBufferFrom(BufferFactory.deterministic(), deadline)
    return buffer.readText(buffer.remaining()).also { buffer.freeNativeMemory() }
}

suspend fun ByteIn.readInto(
    buffer: WriteBuffer,
    deadline: Duration = defaultDeadline(),
): Int {
    val chunk: ReadBuffer = readBufferFrom(BufferFactory.deterministic(), deadline)
    val count = chunk.remaining()
    buffer.write(chunk)
    return count.also { (chunk as PlatformBuffer).freeNativeMemory() }
}

private fun ByteIn.defaultDeadline(): Duration =
    when (val policy = readPolicy) {
        is Deadline.Within -> policy.duration
        Deadline.UntilClosed -> Duration.INFINITE
    }

/** The next chunk, copied (the caller frees it), or null once the link has ended or [policy] ran out. */
suspend fun ByteIn.readCopyOrNull(policy: Deadline = Deadline.UntilClosed): PlatformBuffer? = read(policy) { copy() }.fold({ it }, { null })

/** Reads and drops what the block was lent, answering how many bytes that was; bytes a block leaves are the next read's. */
fun Lent.consume(): Int = remaining.also { skip() }

/** A failed send thrown as the exception the tests catch for it (a closed connection, a deadline); nothing when it was sent. */
fun Outcome<Unit>.orThrow(deadline: Duration = Duration.INFINITE) {
    fold({ }, { throw it.asWriteException(deadline) })
}

/** Whether this is an exception that carries a closed-connection failure: a [TransportException], or a test's own [LocalCloseEndedRead]. */
fun Throwable?.isClosedFailure(): Boolean = (this as? FailureException)?.failure is TransportFailure.Closed
