@file:OptIn(ExperimentalAtomicApi::class, ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.Datagrams
import com.ditchoom.quic.quiche.core.conn.HeldDatagrams
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlinx.coroutines.currentCoroutineContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A connection's datagram receiver is free; [RECEIVER_TAKEN] while one receive runs. */
internal const val RECEIVER_FREE = 0
internal const val RECEIVER_TAKEN = 1

/**
 * The receives of one connection's datagrams, one datagram a step. A step takes the receiver ([receiving]) and gives it back when
 * it returns. The connection lends every datagram it holds as one batch ([LentBatch]); the steps that follow are answered from the
 * batch, one datagram each, without suspending, allocating or going back to the connection, and between two steps the receiver
 * holds nothing: a receiver that never comes back leaks no memory. Only a step that finds the batch read out asks the connection
 * for the next, and parks when it holds none (one operation and its answer word per park). Once the connection ended a step takes
 * the datagrams held at the end, one at a time, and once none is left answers with the end.
 */
@CallerSide
internal class BatchReceives(
    private val connection: CoreConnection,
    private val conn: Conn,
    private val receiving: AtomicInt,
    private val peer: SocketAddress,
) {
    private val batch = LentBatch()
    private val lender = DatagramLender()
    private val parked = AtomicReference<ParkedReceive>(ParkedReceive.None)
    private val closedNormally = DatagramReceipt.Closed()

    private val flow = AtomicReference<Flow>(Flow.Open)

    /** Whether the datagram flow was closed by its owner. */
    fun flowClosed(): Boolean =
        when (flow.load()) {
            Flow.Open -> false
            Flow.Closed -> true
        }

    /** The datagram flow's owner closed it: a parked receive answers [DatagramReceipt.Closed], and so does every later one. */
    fun close() {
        flow.store(Flow.Closed)
        when (val held = parked.load()) {
            is BatchOp -> held.flowClosed()
            is ParkedReceive.None -> Unit
        }
    }

    /**
     * The next datagram of the batch the connection already lent, to [handler], without suspending: false when the batch holds
     * none (or the receiver, the flow or the datagrams are not in the plain state), and [step] then decides. A step answered here
     * makes no continuation, no operation and no answer word.
     */
    fun deliverHeld(handler: DatagramHandler): Boolean {
        when (conn.datagrams()) {
            is Datagrams.Off -> return false
            is Datagrams.On -> Unit
        }
        if (batch.unread() == 0) return false
        if (!receiving.compareAndSet(RECEIVER_FREE, RECEIVER_TAKEN)) return false
        try {
            if (flowClosed() || batch.unread() == 0 || !batch.takeNext()) return false
            deliver(handler)
            return true
        } finally {
            receiving.store(RECEIVER_FREE)
        }
    }

    /** One datagram, [handler] run on it, or why none comes. */
    suspend fun step(handler: DatagramHandler): ReceiveStep {
        when (conn.datagrams()) {
            is Datagrams.Off -> return closedNormally
            is Datagrams.On -> Unit
        }
        if (!receiving.compareAndSet(RECEIVER_FREE, RECEIVER_TAKEN)) return ReceiveStep.Overlapped
        try {
            while (true) {
                if (flowClosed()) return closedNormally
                if (batch.unread() > 0 && batch.takeNext()) return deliver(handler)
                when (val now = connection.edge.end()) {
                    is EdgeEnd.Ended -> return heldStep(now.held.datagrams, now.end, handler)
                    is EdgeEnd.Open -> Unit
                }
                val context = currentCoroutineContext()
                val op = BatchOp(batch, conn)
                parked.store(op)
                if (flowClosed()) op.flowClosed()
                val answer =
                    try {
                        conn.ops.submitted(op.mark, 0L) { conn.placed(op, connection.placeOf(context)) }
                        op.hand.await(context) { op.cancelled() }.also { conn.ops.took(op.mark, it) }
                    } finally {
                        parked.store(ParkedReceive.None)
                    }
                when (answer) {
                    is BatchAnswer.Taken -> {
                        batch.show()
                        // False: the connection ended since the lend and handed the datagrams on; the next round finds the end.
                        if (batch.takeNext()) return deliver(handler)
                    }
                    is BatchAnswer.Ended -> return heldStep(heldAtEnd(), answer.end, handler)
                    is BatchAnswer.Failed -> return raiseFailure(answer.failure, answer.during)
                    is BatchAnswer.Cancelled -> return raiseCancelled(context)
                    is BatchAnswer.FlowClosed -> return closedNormally
                }
            }
        } finally {
            receiving.store(RECEIVER_FREE)
        }
    }

    /** The datagram [LentBatch.takeNext] took, to [handler]; what is left of the batch waits, or is let go if [handler] throws. */
    private fun deliver(handler: DatagramHandler): ReceiveStep {
        var returned = false
        try {
            val step = lender.lend(batch.taken(), peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
            returned = true
            return step
        } finally {
            if (!returned || batch.unread() == 0) batch.hide() else batch.pause()
        }
    }

    /** The oldest datagram [held] at the [end] to [handler], or the end once none is left. */
    private fun heldStep(
        held: HeldDatagrams,
        end: ConnEnd,
        handler: DatagramHandler,
    ): ReceiveStep {
        batch.clear()
        val count = held.takeUpTo(1, batch::add)
        if (count == 0) return DatagramReceipt.Closed(publicEndOf(end).quicError)
        batch.show()
        try {
            return lender.lend(batch[0], peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        } finally {
            batch.freeHeld()
        }
    }

    /** The datagrams held when the connection ended: published before any receive learns of the end. */
    private fun heldAtEnd(): HeldDatagrams =
        when (val now = connection.edge.end()) {
            is EdgeEnd.Ended -> now.held.datagrams
            is EdgeEnd.Open -> HeldDatagrams.None
        }
}

/** Whether the flow's owner closed the datagram flow. */
private sealed interface Flow {
    data object Open : Flow

    data object Closed : Flow
}
