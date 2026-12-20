@file:OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceiveResult
import com.ditchoom.io.datagram.DatagramReceiver
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.DatagramReceive
import com.ditchoom.quic.DatagramRoomWait
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.Gone
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicDatagramBatch
import com.ditchoom.quic.QuicDatagrams
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.DatagramRefusal
import com.ditchoom.quic.quiche.QuicDatagramRefused
import com.ditchoom.quic.quiche.QuicDatagramTooLarge
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.DATAGRAM_ROOM
import com.ditchoom.quic.quiche.core.conn.DatagramSender
import com.ditchoom.quic.quiche.core.conn.Datagrams
import com.ditchoom.quic.quiche.core.conn.EndWork
import com.ditchoom.quic.quiche.core.conn.Feed
import com.ditchoom.quic.quiche.core.conn.HeldDatagram
import com.ditchoom.quic.quiche.core.conn.HeldDatagrams
import com.ditchoom.quic.quiche.core.conn.Negotiation
import com.ditchoom.quic.quiche.core.conn.Offered
import com.ditchoom.quic.quiche.core.conn.QueueLife
import com.ditchoom.quic.quiche.core.conn.Queuing
import com.ditchoom.quic.quiche.core.conn.RoomWait
import com.ditchoom.quic.quiche.core.conn.RoomWithdraw
import com.ditchoom.quic.quiche.core.conn.maxBytes
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.endOf
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.BufferMemory
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramCapability
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A core connection's RFC 9221 datagrams. [send] never suspends and never throws a refusal: it copies the datagram into
 * the connection's send queue, from native memory by address and from any other memory through the buffer, or encodes a
 * value straight into it, or answers why not, as a [DatagramSend]. [receiveDatagram] takes the next datagram that arrived, after the end those held at it
 * until none is left; a connection's datagrams have one receiver at a time. The transport channel's calls are kept on top of these, with the typed exceptions they raised.
 */
@Published
internal class CoreDatagramChannel(
    private val connection: CoreConnection,
    private val conn: Conn,
    private val edge: EdgeState,
    private val factory: BufferFactory,
    val peer: SocketAddress,
) : DatagramReceiver,
    QuicDatagrams {
    private val receiving = AtomicInt(RECEIVER_FREE)
    private val full = NotNow.QueueFull(DatagramRoomWait { awaitRoom() })

    /** A datagram queued is recorded with the bytes queued, and the connection handed the queue's feed if it must be. */
    private val queuing = Queuing.Recorded(conn)

    val isOpen: Boolean get() = edge.end() is EdgeEnd.Open

    val localAddress: LocalAddress = LocalAddress.Unknown

    /** quiche reads a datagram's raw address: a buffer handed to [write] must expose one. */
    val capabilities: DatagramCapabilities = DatagramCapabilities { set(DatagramCapability.SendBuffers, BufferMemory.NativeOnly) }

    val maxWritableSize: ByteCount get() = conn.datagrams().maxBytes().bytes

    override fun send(payload: ReadBuffer): DatagramSend =
        opened { out, max ->
            val length = payload.remaining()
            if (length > max) return@opened NeverThis.TooLarge(length.bytes, max.bytes)
            if (payload.nativeMemoryAccess == null) factory.copiedAcross(length)
            answer(out, out.queue.offer(payload, length, queuing), max)
        }

    override fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend =
        opened { out, max ->
            encoder.stated(value).fold({ bytes -> if (bytes > max) return@opened NeverThis.TooLarge(bytes.bytes, max.bytes) }, {})
            answer(out, out.queue.offer(value, encoder, max, queuing), max)
        }

    /** [open] with the send queue and the largest datagram it takes now, or why the channel takes none. */
    private inline fun opened(open: (DatagramSender, Int) -> DatagramSend): DatagramSend {
        val out =
            when (val datagrams = conn.datagrams()) {
                is Datagrams.Off -> return Gone.NotNegotiated
                is Datagrams.On -> datagrams.out
            }
        when (val life = conn.life()) {
            is Life.Running -> Unit
            is Life.Closing -> return ended(endOf(life))
            is Life.Over -> return ended(endOf(life))
        }
        val room = out.room()
        return when (room.negotiation()) {
            Negotiation.Negotiated -> open(out, room.maxBytes())
            Negotiation.None -> Gone.NotNegotiated
        }
    }

    /** What the send queue's answer to an offer of at most [max] bytes is to the sender; [queuing] recorded a queued one. */
    private fun answer(
        out: DatagramSender,
        offered: Offered,
        max: Int,
    ): DatagramSend =
        when (offered) {
            is Offered.Queued -> DatagramSend.Queued
            is Offered.TooLarge -> NeverThis.TooLarge(offered.needed.bytes, max.bytes)
            is Offered.Full -> {
                conn.counts.datagramRefusedQueueFull()
                full
            }
            is Offered.Contended -> {
                conn.counts.datagramRefusedQueueFull()
                // A place this offer let go may have brought the queue to its low-water mark: the connection wakes its waiters.
                if (out.queue.wantsFeed() == Feed.Hand) conn.submit(out.queue.feedWork, CallerPlace.HandToLoop)
                full
            }
            is QueueLife.Closed -> ended(offered.end)
            is Offered.NoMemory -> {
                // The connect checked its factory makes memory with an address; one that fails cannot carry datagrams.
                val end = ConnEnd.ProcessingFailed(Thrown(offered.failure))
                conn.submit(EndWork(end), CallerPlace.HandToLoop)
                ended(end)
            }
        }

    private fun ended(end: ConnEnd): DatagramSend = Gone.ConnectionEnded(publicEndOf(end))

    /** Suspends until the send queue is at its low-water mark or the channel became unavailable; allocates only to wait. */
    suspend fun awaitRoom() {
        val out =
            when (val datagrams = conn.datagrams()) {
                is Datagrams.Off -> return
                is Datagrams.On -> datagrams.out
            }
        if (out.queue.size() <= out.queue.lowWater || out.queue.life() is QueueLife.Closed) return
        val place = connection.placeOf(currentCoroutineContext())
        suspendCancellableCoroutine { caller ->
            val wait = RoomWait(caller)
            conn.submit(wait, place)
            caller.invokeOnCancellation { conn.submit(RoomWithdraw(wait), CallerPlace.HandToLoop) }
        }
    }

    /**
     * [send] in the exception form udp's channel had: a datagram that is not queued raises the typed refusal, and one past the close
     * point or on an ended connection raises how the connection ended. The one-peer UDP channel's `send` before it answered
     * `DatagramSend`; kept for the callers that want the raise (the core's own tests), until the QUIC datagram channel is reconciled
     * with the shared one.
     */
    suspend fun sendRaising(
        payload: ReadBuffer,
        options: DatagramSendOptions = DatagramSendOptions.Default,
    ) {
        when (val sent = send(payload)) {
            is DatagramSend.Queued -> Unit
            is NotNow.QueueFull -> refused(QuicDatagramRefused(DatagramRefusal.QueueFull))
            is NeverThis.TooLarge -> refused(QuicDatagramTooLarge(payload.remaining(), sent.maxBytes.toIntClamped()))
            is Gone.NotNegotiated -> refused(QuicDatagramRefused(DatagramRefusal.NotNegotiated))
            is Gone.ConnectionEnded ->
                when (val life = conn.life()) {
                    // Past the close point nothing more is sent, datagrams included.
                    is Life.Closing -> raise(Raised.PastClose(endOf(life)), QuicCloseCircumstance.Ended)
                    is Life.Running, is Life.Over -> raiseEnded(sent.end, QuicCloseCircumstance.Ended)
                }
        }
    }

    private fun refused(why: Exception): Nothing = raise(Raised.Thrown(why), QuicCloseCircumstance.Ended)

    /** The next datagram, or why none comes; a second receive while one is under way is [SingleDatagramReceive.NotReceived.ReceiverBusy]. */
    suspend fun receiveDatagram(): SingleDatagramReceive {
        when (conn.datagrams()) {
            is Datagrams.Off -> return SingleDatagramReceive.NotReceived.Unavailable.NotNegotiated
            is Datagrams.On -> Unit
        }
        if (!receiving.compareAndSet(RECEIVER_FREE, RECEIVER_TAKEN)) return SingleDatagramReceive.NotReceived.ReceiverBusy
        try {
            return received()
        } finally {
            receiving.store(RECEIVER_FREE)
        }
    }

    private val batches = BatchReceives(connection, conn, receiving)

    @InternalQuicApi
    override suspend fun <R> receiveBatch(block: (QuicDatagramBatch) -> R): DatagramReceive<R> = batches.once(block)

    @InternalQuicApi
    override suspend fun receiveBuffers(each: (ReadBuffer) -> Unit): DatagramReceive.NotReceived = batches.each(each)

    private suspend fun received(): SingleDatagramReceive {
        when (val now = edge.end()) {
            is EdgeEnd.Ended -> return heldOne(now.held.datagrams, now.end)
            is EdgeEnd.Open -> Unit
        }
        val context = currentCoroutineContext()
        val buffer = factory.allocate(DATAGRAM_ROOM.bytes)
        buffer.position(0)
        buffer.setLimit(DATAGRAM_ROOM)
        val address =
            when (val at = NativeBytes.addressOf(buffer)) {
                is ReadAddress.At -> at.address
                is ReadAddress.NotAddressable -> {
                    buffer.freeNativeMemory()
                    raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended)
                }
            }
        val op = DatagramReceiveOp(ReceiveAnswer.Arrived(buffer), address, conn, context)
        conn.ops.submitted(op.mark, 0L) { conn.placed(op, connection.placeOf(context)) }
        return when (val answer = op.answer()) {
            is ReceiveAnswer.Arrived -> SingleDatagramReceive.Received(answer.buffer)
            is ReceiveAnswer.Ended ->
                when (val now = edge.end()) {
                    is EdgeEnd.Ended -> heldOne(now.held.datagrams, answer.end)
                    is EdgeEnd.Open -> heldOne(HeldDatagrams.None, answer.end)
                }
            is ReceiveAnswer.Failed -> raiseFailure(answer.failure, answer.during)
            is ReceiveAnswer.Cancelled -> raiseCancelled(context)
        }
    }

    /** The oldest datagram [held] at the [end], or the end once none is left. */
    private fun heldOne(
        held: HeldDatagrams,
        end: ConnEnd,
    ): SingleDatagramReceive =
        when (val taken = held.takeOne()) {
            is HeldDatagram.Taken -> SingleDatagramReceive.Received(taken.buffer)
            is HeldDatagram.NoneLeft -> SingleDatagramReceive.NotReceived.Unavailable.ConnectionEnded(publicEndOf(end))
        }

    private val lender = DatagramLender()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep =
        when (val received = receiveDatagram()) {
            is SingleDatagramReceive.Received ->
                try {
                    lender.lend(received.buffer, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
                } finally {
                    received.buffer.freeIfNeeded()
                }
            is SingleDatagramReceive.NotReceived.Unavailable.ConnectionEnded -> DatagramReceiveResult.Closed(closedBy(received.end))
            is SingleDatagramReceive.NotReceived.Unavailable.NotNegotiated -> refused(QuicDatagramRefused(DatagramRefusal.NotNegotiated))
            is SingleDatagramReceive.NotReceived.ReceiverBusy -> refused(QuicDatagramRefused(DatagramRefusal.ReceiverBusy))
        }

    /** How [end] reads as the error a closed datagram flow reports: a close with no error of its own is [QuicError.NoError]. */
    private fun closedBy(end: QuicConnectionEnd): QuicError = end.quicError

    /** The connection owns the datagram flow's lifecycle; closing the channel alone does nothing. */
    fun close() = Unit
}
