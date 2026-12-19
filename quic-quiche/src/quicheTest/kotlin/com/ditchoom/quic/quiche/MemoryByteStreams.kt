package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.quiche.OwnedStream
import com.ditchoom.quic.receive
import com.ditchoom.quic.send
import com.ditchoom.quic.write
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/** A connected in-memory pair of byte streams: what one writes the other reads. */
internal object MemoryByteStreams {
    fun createPair(config: TransportConfig = TransportConfig.Default.leaked()): Pair<OwnedStream, OwnedStream> {
        val aToB = Channel<ReadBuffer>(Channel.UNLIMITED)
        val bToA = Channel<ReadBuffer>(Channel.UNLIMITED)
        return MemoryByteStream(bToA, aToB, config) to MemoryByteStream(aToB, bToA, config)
    }
}

private class MemoryByteStream(
    private val readChannel: Channel<ReadBuffer>,
    private val writeChannel: Channel<ReadBuffer>,
    private val config: TransportConfig = TransportConfig.Default.leaked(),
) : OwnedStream {
    private val bufferFactory: BufferFactory = config.bufferFactory
    override val readPolicy: Deadline = config.readPolicy
    override val writePolicy: Deadline = config.writePolicy

    override val isOpen: Boolean get() = !readChannel.isClosedForReceive

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer> =
        try {
            val buffer =
                if (deadline.isFinite()) {
                    withTimeout(deadline) { readChannel.receive() }
                } else {
                    readChannel.receive()
                }
            Outcome.ok(buffer)
        } catch (_: ClosedReceiveChannelException) {
            Outcome.failed(End.PeerFinished)
        } catch (e: CancellationException) {
            if (readChannel.isClosedForReceive) {
                Outcome.failed(End.PeerFinished)
            } else {
                throw e
            }
        }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val remaining = buffer.remaining()
        val copy = bufferFactory.allocate(remaining.bytes)
        copy.write(buffer)
        copy.resetForRead()
        try {
            writeChannel.send(copy)
        } catch (_: ClosedSendChannelException) {
            throw TransportException(ClosedFault.Closed)
        }
        return WriteResult.Wrote.of(remaining, 0)
    }

    override suspend fun close() {
        readChannel.cancel()
        writeChannel.close()
    }
}
