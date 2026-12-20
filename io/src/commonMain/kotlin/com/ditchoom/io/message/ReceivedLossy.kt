@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.LentDsl
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.datagram.ConcurrentReceiveException
import com.ditchoom.io.datagram.DatagramReceiveResult
import com.ditchoom.io.datagram.ReceiveOnce
import com.ditchoom.io.datagram.ReceiveStep

/**
 * One message of a [LossyChannel], lent to the block of [receive] / [receiveEach]: valid only while the block runs, and it throws
 * [LentAfterScope] after it. It has no peer: a data channel has one far end and no socket address, so there is nothing to name.
 * [copy] (garbage-collected memory, nothing to close) or [retain] (segments the caller must close) keeps the bytes.
 *
 * One instance per channel serves every message it receives, so a receive allocates nothing per message.
 */
@LentDsl
@ExperimentalIoApi
class ReceivedLossy
    @InternalIoApi
    constructor() {
        private var lease: Long = NOT_LENT

        /** The message bytes, lent: read them in place. One message is one datagram of the channel, whole. */
        val payload: Lent get() = lent { Lent(lease) }

        /** Reads the message into a buffer of the caller's own, ready to read; garbage collected, so there is nothing to close. */
        fun copy(factory: BufferFactory = BufferFactory.Default): PlatformBuffer = payload.copy(factory)

        /** Keeps the message past the block as segments the caller owns and must close. */
        fun retain(): ByteSegments = payload.retain()

        /** The bytes themselves, for the library's own parsers; nothing guards a use of them after the block. */
        @InternalIoApi
        fun unguarded(): ReadBuffer = payload.unguarded()

        /** Engine side: the next message, under [lease], until [end]. */
        @InternalIoApi
        fun lend(lease: Long) {
            this.lease = lease
        }

        /** Engine side: the block ended. */
        @InternalIoApi
        fun end() {
            lease = NOT_LENT
        }

        private inline fun <T> lent(read: () -> T): T {
            // 0 is no lease at all, and a slot of the lease table that was never lent holds 0 as well: the table cannot tell, so ask here.
            if (lease == NOT_LENT) throw LentAfterScope()
            Leases.check(lease)
            return read()
        }

        private companion object {
            const val NOT_LENT = 0L
        }
    }

/** What a lossy channel hands each received message to, once, on the thread the receive resumed on. */
@InternalIoApi
fun interface LossyHandler {
    fun handle(message: ReceivedLossy)
}

/** Lends a lossy channel's receive memory to a handler as a [ReceivedLossy]: one per channel, so a receive allocates nothing. */
@InternalIoApi
class LossyLender {
    private val stripe = Leases.stripe()
    private val view = ReceivedLossy()

    /** Runs [handler] on [bytes] (the message's readable window); the lease ends however it returns. */
    fun lend(
        bytes: ReadBuffer,
        handler: LossyHandler,
    ): ReceiveStep {
        val lease = Leases.lend(bytes, stripe)
        view.lend(lease)
        try {
            handler.handle(view)
        } finally {
            view.end()
            Leases.end(lease)
        }
        return ReceiveStep.Delivered
    }
}

/**
 * Suspends until a message arrived, runs [block] once on it, and answers what it made, or [DatagramReceiveResult.Closed] once the channel
 * ends. The message is valid only inside [block]. Confine receives to one coroutine.
 */
@OptIn(InternalIoApi::class)
suspend inline fun <R : Any> LossyChannel.receive(crossinline block: (ReceivedLossy) -> R): DatagramReceiveResult<R> {
    val once = ReceiveOnce<R>()
    val handler = LossyHandler { message -> once.put(block(message)) }
    return when (val step = receiveStep(handler)) {
        ReceiveStep.Delivered -> DatagramReceiveResult.Received(once.take())
        is DatagramReceiveResult.Closed -> step
        ReceiveStep.Overlapped -> throw ConcurrentReceiveException()
    }
}

/** Receives message after message until the channel ends and answers why: [each] runs on each, in order. Allocates nothing per message. */
@OptIn(InternalIoApi::class)
suspend inline fun LossyChannel.receiveEach(crossinline each: (ReceivedLossy) -> Unit): DatagramReceiveResult.Closed {
    val handler = LossyHandler { message -> each(message) }
    while (true) {
        when (val step = receiveStep(handler)) {
            ReceiveStep.Delivered -> Unit
            is DatagramReceiveResult.Closed -> return step
            ReceiveStep.Overlapped -> throw ConcurrentReceiveException()
        }
    }
}
