@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.ConcurrentReceiveException
import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.DatagramRefusal
import com.ditchoom.quic.quiche.QuicDatagramRefused
import com.ditchoom.quic.quiche.QuicDatagramTooLarge

/**
 * A send as the core's tests read it: what the queue answered, as the typed exception the tests assert on. A datagram that is
 * not queued raises the typed refusal; one past the close point or on an ended connection raises how the connection ended.
 */
internal fun CoreDatagramChannel.sendRaising(payload: ReadBuffer) {
    when (val answer = offer(payload)) {
        DatagramAnswer.Queued -> Unit
        is DatagramAnswer.QueueFull -> raise(Raised.Thrown(QuicDatagramRefused(DatagramRefusal.QueueFull)), QuicCloseCircumstance.Ended)
        is DatagramAnswer.TooLarge ->
            raise(
                Raised.Thrown(QuicDatagramTooLarge(payload.remaining(), answer.maxBytes.inWholeBytes.toInt())),
                QuicCloseCircumstance.Ended,
            )
        DatagramAnswer.NotNegotiated ->
            raise(
                Raised.Thrown(QuicDatagramRefused(DatagramRefusal.NotNegotiated)),
                QuicCloseCircumstance.Ended,
            )
        DatagramAnswer.FlowClosed -> raise(Raised.Thrown(QuicDatagramRefused(DatagramRefusal.NotNegotiated)), QuicCloseCircumstance.Ended)
        is DatagramAnswer.ClosePassed -> raise(Raised.PastClose(answer.end), QuicCloseCircumstance.Ended)
        is DatagramAnswer.ConnectionEnded -> raiseEnded(answer.end, QuicCloseCircumstance.Ended)
    }
}

/** What one datagram receive came to, as the core's tests read it: the datagram copied out, or why none came. */
internal sealed interface SingleDatagramReceive {
    /** A datagram arrived in [buffer], which is the test's from here on. */
    class Received(
        val buffer: PlatformBuffer,
    ) : SingleDatagramReceive

    /** The endpoint answered `Closed` with [reason]: no datagram will arrive. */
    class Closed(
        val reason: DatagramCloseReason,
    ) : SingleDatagramReceive

    /** Another receive of the endpoint was under way. */
    data object Overlapped : SingleDatagramReceive
}

/** One datagram, copied out of the lent view, or why none came. */
internal suspend fun CoreDatagramChannel.receiveDatagram(): SingleDatagramReceive =
    try {
        when (val received = receive { it.copy(BufferFactory.Default) }) {
            is DatagramReceipt.Received -> SingleDatagramReceive.Received(received.value)
            is DatagramReceipt.Closed -> SingleDatagramReceive.Closed(received.reason)
        }
    } catch (_: ConcurrentReceiveException) {
        SingleDatagramReceive.Overlapped
    }
