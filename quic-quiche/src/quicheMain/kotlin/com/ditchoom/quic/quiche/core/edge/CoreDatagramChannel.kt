@file:OptIn(ExperimentalAtomicApi::class, ExperimentalIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.EncodedDatagrams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.DatagramSender
import com.ditchoom.quic.quiche.core.conn.EndWork
import com.ditchoom.quic.quiche.core.conn.Feed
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
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A core connection's RFC 9221 datagrams, as the one datagram endpoint every transport shares ([Datagrams.OnePeer], one peer: the
 * connection's remote end). [send] never suspends and never throws a refusal: it copies the datagram into the connection's send
 * queue, from native memory by address and from any other memory through the buffer, or answers why not as a
 * [DatagramSend.Dropped]. [EncodedDatagrams.send] encode a value straight into the queue. Receives are one datagram
 * a step ([BatchReceives]); a connection's datagrams have one receiver at a time.
 *
 * Why a send is dropped, from where quiche says it (`quiche_conn_dgram_send`, as [DatagramSender] hands a datagram over): the
 * queue's own bound, or quiche's `QUICHE_ERR_DONE` (its send queue is full), is [DatagramSend.Dropped.Full]; a datagram over
 * `quiche_conn_dgram_max_writable_len`, or `QUICHE_ERR_BUFFER_TOO_SHORT`, is [DatagramSend.Dropped.TooBig]; a connection that ended,
 * or passed its close point, is [DatagramSend.Dropped.Closed].
 *
 * The connection hands this out only as [com.ditchoom.io.datagram.DatagramNegotiation.Negotiated] (see [CoreQuicConnection]): a
 * connection whose datagrams are not negotiated (`QUICHE_ERR_INVALID_STATE`, `quiche_conn_dgram_max_writable_len` answering -1) has
 * no public endpoint, so no caller sends on one and reads a zero [maxPayload] or a `TooBig` that no smaller datagram escapes. The
 * core's own tests reach this class directly, and there [DatagramAnswer.NotNegotiated] still names that state.
 */
@Published
internal class CoreDatagramChannel(
    private val connection: CoreConnection,
    private val conn: Conn,
    private val edge: EdgeState,
    private val factory: BufferFactory,
    override val peer: SocketAddress,
) : Datagrams.OnePeer,
    EncodedDatagrams {
    private val receiving = AtomicInt(RECEIVER_FREE)
    private val receives = BatchReceives(connection, conn, receiving, peer)
    private val full = DatagramAnswer.QueueFull { awaitRoom() }

    /** A datagram queued is recorded with the bytes queued, and the connection handed the queue's feed if it must be. */
    private val queuing = Queuing.Recorded(conn)

    override val isOpen: Boolean get() = edge.end() is EdgeEnd.Open && !receives.flowClosed()

    override val delivery: DatagramDelivery get() = DatagramDelivery.Deduplicated

    override val maxPayload: ByteCount get() = conn.datagrams().maxBytes().bytes

    override fun send(payload: ReadBuffer): DatagramSend = dropOrSent(offer(payload))

    override fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend = dropOrSent(offer(value, encoder))

    /** [send] in the detail the core's tests read. */
    fun offer(payload: ReadBuffer): DatagramAnswer =
        opened { out, max ->
            val length = payload.remaining()
            if (length > max) return@opened tooLarge(out, length, max)
            if (payload.nativeMemoryAccess == null) factory.copiedAcross(length)
            answer(out, out.queue.offer(payload, length, queuing), max)
        }

    /** [EncodedDatagrams.send] in the detail the core's tests read. */
    fun <T> offer(
        value: T,
        encoder: Encoder<T>,
    ): DatagramAnswer =
        opened { out, max ->
            encoder.stated(value).fold({ bytes -> if (bytes > max) return@opened tooLarge(out, bytes, max) }, {})
            answer(out, out.queue.offer(value, encoder, max, queuing), max)
        }

    /** The answer to a datagram of [needed] bytes where [max] fit; the connection hears that a larger path is wanted. */
    private fun tooLarge(
        out: DatagramSender,
        needed: Int,
        max: Int,
    ): DatagramAnswer {
        if (out.refused() == Feed.Hand) conn.submit(out.queue.feedWork, CallerPlace.HandToLoop)
        return DatagramAnswer.TooLarge(needed.bytes, max.bytes)
    }

    private fun dropOrSent(answer: DatagramAnswer): DatagramSend =
        when (answer) {
            is DatagramAnswer.Queued -> DatagramSend.Sent
            is DatagramAnswer.QueueFull -> DatagramSend.Dropped.Full
            is DatagramAnswer.TooLarge -> DatagramSend.Dropped.TooBig
            // Unreachable through a public connection, which hands this endpoint out only once negotiated: no endpoint exists to send on.
            is DatagramAnswer.NotNegotiated -> DatagramSend.Dropped.Closed
            is DatagramAnswer.ConnectionEnded -> DatagramSend.Dropped.Closed
            is DatagramAnswer.ClosePassed -> DatagramSend.Dropped.Closed
            is DatagramAnswer.FlowClosed -> DatagramSend.Dropped.Closed
        }

    /** [open] with the send queue and the largest datagram it takes now, or why the channel takes none. */
    private inline fun opened(open: (DatagramSender, Int) -> DatagramAnswer): DatagramAnswer {
        if (receives.flowClosed()) return DatagramAnswer.FlowClosed
        val out =
            when (val datagrams = conn.datagrams()) {
                is com.ditchoom.quic.quiche.core.conn.Datagrams.Off -> return DatagramAnswer.NotNegotiated
                is com.ditchoom.quic.quiche.core.conn.Datagrams.On -> datagrams.out
            }
        when (val life = conn.life()) {
            is Life.Running -> Unit
            is Life.Closing -> return DatagramAnswer.ClosePassed(endOf(life))
            is Life.Over -> return ended(endOf(life))
        }
        val room = out.room()
        return when (room.negotiation()) {
            Negotiation.Negotiated -> open(out, room.maxBytes())
            Negotiation.None -> DatagramAnswer.NotNegotiated
        }
    }

    /** What the send queue's answer to an offer of at most [max] bytes is to the sender; [queuing] recorded a queued one. */
    private fun answer(
        out: DatagramSender,
        offered: Offered,
        max: Int,
    ): DatagramAnswer =
        when (offered) {
            is Offered.Queued -> DatagramAnswer.Queued
            is Offered.TooLarge -> tooLarge(out, offered.needed, max)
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

    private fun ended(end: ConnEnd): DatagramAnswer = DatagramAnswer.ConnectionEnded(publicEndOf(end))

    /** Suspends until the send queue is at its low-water mark or the channel became unavailable; allocates only to wait. */
    suspend fun awaitRoom() {
        val out =
            when (val datagrams = conn.datagrams()) {
                is com.ditchoom.quic.quiche.core.conn.Datagrams.Off -> return
                is com.ditchoom.quic.quiche.core.conn.Datagrams.On -> datagrams.out
            }
        if (out.queue.size() <= out.queue.lowWater || out.queue.life() is QueueLife.Closed) return
        val place = connection.placeOf(currentCoroutineContext())
        suspendCancellableCoroutine { caller ->
            val wait = RoomWait(caller)
            conn.submit(wait, place)
            caller.invokeOnCancellation { conn.submit(RoomWithdraw(wait), CallerPlace.HandToLoop) }
        }
    }

    /** Counted with the sends of the same connection: it has one run, however many callers. */
    override val inARow get() = connection.sentInline

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        // A datagram the connection already lent is answered without suspending: the step then makes no continuation. The one
        // suspension left is the last thing this function does, so it makes none either.
        if (receives.deliverHeld(handler)) return ReceiveStep.Delivered
        return receives.step(handler)
    }

    /** Ends the datagram flow only: later sends answer `Dropped.Closed`, and a receive under way and every later one answers `Closed`. The connection goes on. */
    override fun close() = receives.close()
}
