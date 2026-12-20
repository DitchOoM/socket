@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.http.h3.webtransport.trySend
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.quic.EncodedDatagrams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.quicError
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A connection's datagrams a test scripts with [arrive] and [endWith], and whose sends it reads in [sent]. A receive hands the
 * block the very buffers [arrive] was given, so a test can tell a copy from a lend. [nextSend] is what every send answers.
 */
@OptIn(ExperimentalAtomicApi::class)
internal open class FakeDatagrams(
    /** What every send answers; [DatagramSend.Sent] queues the datagram into [sent]. */
    var nextSend: DatagramSend = DatagramSend.Sent,
    /** The most one datagram carries. */
    override var maxPayload: ByteCount = 1_200.bytes,
) : Datagrams.OnePeer,
    EncodedDatagrams {
    private val inbox = Channel<ReadBuffer>(Channel.UNLIMITED)
    private val receiving = AtomicInt(0)
    protected val lender = DatagramLender()
    private var ending: DatagramCloseReason? = null
    private val queued = mutableListOf<List<Byte>>()

    override val peer: SocketAddress = SocketAddress(IpAddress("10.0.0.2"), Port(443))
    override val isOpen: Boolean get() = ending == null
    override val delivery: DatagramDelivery = DatagramDelivery.Deduplicated

    /** Each datagram a send queued, oldest first. */
    val sent: List<List<Byte>> get() = queued.toList()

    /** A datagram arrives at the connection: a later receive is lent exactly [datagram]. */
    fun arrive(datagram: ReadBuffer) {
        inbox.trySend(datagram)
    }

    /** The connection ends with [reason]: a receive answers it once the datagrams that arrived are taken. */
    fun endWith(reason: DatagramCloseReason) {
        ending = reason
        inbox.close()
    }

    /** The connection ends with [end]: a receive answers its [quicError] once the datagrams that arrived are taken. */
    fun endWith(end: QuicConnectionEnd) = endWith(end.quicError)

    override fun send(payload: ReadBuffer): DatagramSend {
        val answer = nextSend
        if (answer === DatagramSend.Sent) queued.add(bytesOf(payload))
        return answer
    }

    override fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend {
        val encoded = FixtureBuffers.allocate(ENCODE_ROOM.bytes)
        encoder.encode(encoded, value, EncodeContext.Empty)
        encoded.resetForRead()
        return send(encoded)
    }

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (!receiving.compareAndSet(0, 1)) return ReceiveStep.Overlapped
        try {
            val next = inbox.receiveCatching()
            if (!next.isSuccess) return DatagramReceipt.Closed(ending ?: error("closed without a reason"))
            return lender.lend(next.getOrThrow(), peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        } finally {
            receiving.store(0)
        }
    }

    override fun close() {
        if (ending == null) endWith(DatagramCloseReason.Normal)
    }

    private fun bytesOf(buffer: ReadBuffer): List<Byte> {
        val at = buffer.position()
        val bytes = List(buffer.remaining()) { buffer.readByte() }
        buffer.position(at)
        return bytes
    }

    private companion object {
        const val ENCODE_ROOM = 4_096
    }
}
