package com.ditchoom.data

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ByteIn
import com.ditchoom.socket.Lent
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.read
import kotlin.time.Duration

// Tests of one chunk at a time: the lent read, copied out inside its block, and answered as the exceptions the
// tests catch. Production code has no such helper: it reads in the block.

private fun policyOf(deadline: Duration): ReadPolicy = if (deadline.isInfinite()) ReadPolicy.UntilClosed else ReadPolicy.Bounded(deadline)

/** The next chunk, copied; the caller frees it. Throws [SocketClosedException] when the link ended, a timeout when the deadline passed. */
suspend fun ByteIn.readBuffer(deadline: Duration = defaultDeadline()): PlatformBuffer =
    read(policyOf(deadline)) { it.copy() }.orReturn { why ->
        when (why) {
            End.PeerFinished -> throw SocketClosedException.EndOfStream("Stream reached end of input")
            is End.PeerReset -> throw SocketClosedException.ConnectionReset("Stream reset by peer")
            is DeadlinePassed -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
            else -> throw SocketClosedException.General("A read answered $why")
        }
    }

suspend fun ByteIn.readString(
    charset: Charset = Charset.UTF8,
    deadline: Duration = defaultDeadline(),
): String {
    val buffer = readBuffer(deadline)
    return buffer.readString(buffer.remaining(), charset).also { buffer.freeNativeMemory() }
}

suspend fun ByteIn.readInto(
    buffer: WriteBuffer,
    deadline: Duration = defaultDeadline(),
): Int {
    val chunk: ReadBuffer = readBuffer(deadline)
    val count = chunk.remaining()
    buffer.write(chunk)
    return count.also { (chunk as PlatformBuffer).freeNativeMemory() }
}

private fun ByteIn.defaultDeadline(): Duration =
    when (val policy = readPolicy) {
        is ReadPolicy.Bounded -> policy.deadline
        ReadPolicy.UntilClosed -> Duration.INFINITE
    }

/** The next chunk, copied (the caller frees it), or null once the link has ended or [policy] ran out. */
suspend fun ByteIn.readCopyOrNull(policy: ReadPolicy = ReadPolicy.UntilClosed): PlatformBuffer? =
    read(policy) { it.copy() }.fold({ it }, { null })

/** Reads and drops what the block was lent, answering how many bytes that was; bytes a block leaves are the next read's. */
fun Lent.consume(): Int = remaining.also { skip() }
