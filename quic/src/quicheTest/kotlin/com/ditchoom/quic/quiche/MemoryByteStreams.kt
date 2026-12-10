package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.quic.receive
import com.ditchoom.quic.send
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/** A connected in-memory pair of byte streams: what one writes the other reads. */
internal object MemoryByteStreams {
    fun createPair(config: TransportConfig = TransportConfig.Default): Pair<ByteStream, ByteStream> {
        val aToB = Channel<ReadBuffer>(Channel.UNLIMITED)
        val bToA = Channel<ReadBuffer>(Channel.UNLIMITED)
        return MemoryByteStream(bToA, aToB, config) to MemoryByteStream(aToB, bToA, config)
    }
}

private class MemoryByteStream(
    private val readChannel: Channel<ReadBuffer>,
    private val writeChannel: Channel<ReadBuffer>,
    private val config: TransportConfig = TransportConfig.Default,
) : ByteStream {
    private val bufferFactory: BufferFactory = config.bufferFactory
    override val readPolicy: ReadPolicy = config.readPolicy
    override val writePolicy: WritePolicy = config.writePolicy

    override val isOpen: Boolean get() = !readChannel.isClosedForReceive

    override suspend fun read(deadline: Duration): ReadResult =
        try {
            val buffer =
                if (deadline.isFinite()) {
                    withTimeout(deadline) { readChannel.receive() }
                } else {
                    readChannel.receive()
                }
            ReadResult.Data(buffer)
        } catch (_: ClosedReceiveChannelException) {
            ReadResult.End
        } catch (e: CancellationException) {
            if (readChannel.isClosedForReceive) {
                ReadResult.End
            } else {
                throw e
            }
        }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten {
        val remaining = buffer.remaining()
        val copy = bufferFactory.allocate(remaining)
        copy.write(buffer)
        copy.resetForRead()
        try {
            writeChannel.send(copy)
        } catch (_: ClosedSendChannelException) {
            throw SocketClosedException.General("Stream is closed")
        }
        return BytesWritten(remaining)
    }

    override suspend fun close() {
        readChannel.cancel()
        writeChannel.close()
    }
}
