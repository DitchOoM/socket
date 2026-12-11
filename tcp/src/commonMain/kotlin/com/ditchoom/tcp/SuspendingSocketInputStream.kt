package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readBytes
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ByteIn
import com.ditchoom.transport.Deadline
import com.ditchoom.transport.LocalStall
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.read
import kotlin.time.Duration

/**
 * Non blocking, suspending socket input stream, built on [read]: each fill copies what the link has into a buffer of its own,
 * which is what `InputStream.read` asks.
 */
class SuspendingSocketInputStream(
    private val readTimeout: Duration,
    private val source: ByteIn,
) {
    internal var currentBuffer: ReadBuffer? = null

    suspend fun readUnsignedByte() = ensureBufferSize(UByte.SIZE_BYTES).readByte().toUByte()

    suspend fun readByte() = ensureBufferSize(Byte.SIZE_BYTES).readByte()

    suspend fun readBuffer(size: Int? = null): ReadBuffer {
        val buffer = ensureBufferSize(size)
        return if (size != null) {
            buffer.readBytes(size)
        } else {
            buffer
        }
    }

    internal suspend fun ensureBufferSize(size: Int? = null): ReadBuffer {
        if (size != null && size < 1) {
            return EMPTY_BUFFER
        }
        val currentBuffer = currentBuffer
        if (size == null) {
            val buffer =
                if (currentBuffer == null) {
                    val b = readFromReader().slice()
                    this.currentBuffer = b
                    b
                } else {
                    currentBuffer
                }
            return buffer
        }
        var fragmentedLocalBuffer =
            if (currentBuffer != null && currentBuffer.hasRemaining()) {
                currentBuffer
            } else {
                readFromReader()
            }
        this.currentBuffer = fragmentedLocalBuffer
        if (fragmentedLocalBuffer.remaining() >= size) {
            return fragmentedLocalBuffer
        }

        // ensure remaining in local buffer at least the size we requested.
        // buffer 5.3 removed the O(n²) FragmentedReadBuffer; accumulate into one
        // contiguous buffer via the zero-ByteArray write(ReadBuffer) primitive.
        while (fragmentedLocalBuffer.remaining() < size) {
            val moreData = readFromReader()
            val combined =
                BufferFactory.Default.allocate(
                    (fragmentedLocalBuffer.remaining() + moreData.remaining()).bytes,
                    fragmentedLocalBuffer.byteOrder,
                )
            combined.write(fragmentedLocalBuffer)
            combined.write(moreData)
            combined.resetForRead()
            fragmentedLocalBuffer = combined.slice()
        }
        this.currentBuffer = fragmentedLocalBuffer
        return fragmentedLocalBuffer
    }

    private suspend fun readFromReader(): ReadBuffer =
        source
            .read(if (readTimeout.isInfinite()) Deadline.UntilClosed else Deadline.Within(readTimeout)) { it.copy() }
            .orReturn { why ->
                throw when (why) {
                    End.PeerFinished -> SocketClosedException.EndOfStream("Stream reached end of input")
                    is End.PeerReset -> SocketClosedException.ConnectionReset("Stream reset by peer")
                    is DeadlinePassed -> SocketTimeoutException(TimeoutContext.Read(readTimeout), LocalStall.Unsupported)
                    else -> SocketClosedException.General("A read answered $why")
                }
            }.slice()
}
