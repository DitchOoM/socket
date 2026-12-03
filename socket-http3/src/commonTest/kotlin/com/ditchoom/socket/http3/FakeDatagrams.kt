package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.socket.quic.DatagramReceive
import com.ditchoom.socket.quic.DatagramSend
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicDatagramBatch
import com.ditchoom.socket.quic.QuicDatagrams
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A 5.0 [QuicDatagrams] whose arrivals a test scripts with [arrive] and [endWith], and whose sends it reads in [sent]. A
 * receive hands the block the very buffers [arrive] was given, as the core hands its own queue's, so a test can tell a
 * copy from a lend. [nextSend] is what every send answers.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FakeDatagrams(
    /** What every send answers; [DatagramSend.Sent] queues the datagram into [sent]. */
    var nextSend: DatagramSend = DatagramSend.Sent,
) : QuicDatagrams {
    private val inbox = Channel<ReadBuffer>(Channel.UNLIMITED)
    private val receiving = AtomicInt(0)
    private var ending: QuicConnectionEnd? = null
    private val queued = mutableListOf<List<Byte>>()

    /** Each datagram a send queued, its prefix then its payload joined, oldest first. */
    val sent: List<List<Byte>> get() = queued.toList()

    /** A datagram arrives at the connection: a later receive's block is lent exactly [datagram]. */
    fun arrive(datagram: ReadBuffer) {
        inbox.trySend(datagram)
    }

    /** The connection ends with [end]: a receive answers it once the datagrams that arrived are taken. */
    fun endWith(end: QuicConnectionEnd) {
        ending = end
        inbox.close()
    }

    override fun send(payload: ReadBuffer): DatagramSend = send(EmptyPrefix, payload)

    override fun send(
        prefix: ReadBuffer,
        payload: ReadBuffer,
    ): DatagramSend {
        val answer = nextSend
        if (answer == DatagramSend.Sent) queued.add(bytesOf(prefix) + bytesOf(payload))
        return answer
    }

    override fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend {
        val encoded = BufferFactory.Default.allocate(ENCODE_ROOM)
        encoder.encode(encoded, value, EncodeContext.Empty)
        encoded.resetForRead()
        return send(encoded)
    }

    override suspend fun <R> receive(block: (QuicDatagramBatch) -> R): DatagramReceive<R> {
        if (!receiving.compareAndSet(0, 1)) return DatagramReceive.NotReceived.ReceiverBusy
        try {
            val first = inbox.receiveCatching()
            val taken = mutableListOf<ReadBuffer>()
            when {
                first.isSuccess -> taken.add(first.getOrThrow())
                else -> return DatagramReceive.NotReceived.Unavailable.ConnectionEnded(ending ?: error("closed without an end"))
            }
            while (true) {
                val more: ChannelResult<ReadBuffer> = inbox.tryReceive()
                if (!more.isSuccess) break
                taken.add(more.getOrThrow())
            }
            val batch =
                object : QuicDatagramBatch {
                    override val size: Int = taken.size

                    override fun get(index: Int): ReadBuffer = taken[index]
                }
            return DatagramReceive.Batch(block(batch), taken.size)
        } finally {
            receiving.store(0)
        }
    }

    private fun bytesOf(buffer: ReadBuffer): List<Byte> {
        val at = buffer.position()
        val bytes = List(buffer.remaining()) { buffer.readByte() }
        buffer.position(at)
        return bytes
    }

    private companion object {
        val EmptyPrefix: ReadBuffer = BufferFactory.Default.allocate(0)
        const val ENCODE_ROOM = 4_096
    }
}
