package com.ditchoom.socket.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ByteIn
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.read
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

    suspend fun readUnsignedByte() = ensureBufferSize(UByte.SIZE_BYTES).readUnsignedByte()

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
                    fragmentedLocalBuffer.remaining() + moreData.remaining(),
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
            .read(if (readTimeout.isInfinite()) ReadPolicy.UntilClosed else ReadPolicy.Bounded(readTimeout)) { it.copy() }
            .orReturn { why ->
                throw when (why) {
                    End.PeerFinished -> SocketClosedException.EndOfStream("Stream reached end of input")
                    is End.PeerReset -> SocketClosedException.ConnectionReset("Stream reset by peer")
                    is DeadlinePassed -> SocketTimeoutException(TimeoutContext.Read(readTimeout), LocalStall.Unsupported)
                    else -> SocketClosedException.General("A read answered $why")
                }
            }.slice()
}
