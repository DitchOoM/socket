package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Delivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A QUIC stream reports five words and a datagram three: no datagram `Acked`, and neither has `Completed` or `Refused`.
 * No `when` has an `else`.
 */
class QuicDeliveryShapeTests {
    private fun coarse(d: QuicStreamDelivery): String =
        when (d) {
            is QuicStreamDelivery.Pending -> "pending"
            is QuicStreamDelivery.Delivered -> "delivered"
            is QuicStreamDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: QuicStreamDelivery): String =
        when (d) {
            QuicStreamDelivery.Queued -> "queued"
            QuicStreamDelivery.Sent -> "sent"
            QuicStreamDelivery.Acked -> "acked"
            QuicStreamDelivery.NotSent -> "notSent"
            QuicStreamDelivery.SentNoAck -> "sentNoAck"
        }

    private fun coarse(d: QuicDatagramDelivery): String =
        when (d) {
            is QuicDatagramDelivery.Pending -> "pending"
            is QuicDatagramDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: QuicDatagramDelivery): String =
        when (d) {
            QuicDatagramDelivery.Queued -> "queued"
            QuicDatagramDelivery.Sent -> "sent"
            QuicDatagramDelivery.NotSent -> "notSent"
        }

    @Test
    fun streamMatchesAtBothLevels() {
        val all =
            listOf(
                QuicStreamDelivery.Queued,
                QuicStreamDelivery.Sent,
                QuicStreamDelivery.Acked,
                QuicStreamDelivery.NotSent,
                QuicStreamDelivery.SentNoAck,
            )
        assertEquals(listOf("pending", "pending", "delivered", "undelivered", "undelivered"), all.map { coarse(it) })
        assertEquals(listOf("queued", "sent", "acked", "notSent", "sentNoAck"), all.map { fine(it) })
    }

    @Test
    fun datagramMatchesAtBothLevels() {
        val all = listOf(QuicDatagramDelivery.Queued, QuicDatagramDelivery.Sent, QuicDatagramDelivery.NotSent)
        assertEquals(listOf("pending", "pending", "undelivered"), all.map { coarse(it) })
        assertEquals(listOf("queued", "sent", "notSent"), all.map { fine(it) })
    }

    @Test
    fun sendResultsUseTheSharedWords() {
        // The send call answers Queued (it entered our queue) or NotSent, never Sent: a send is not the wire.
        assertTrue(widen(DatagramSend.Queued) is Delivery.Pending.Queued)
        assertTrue(widen(Gone.NotNegotiated as DatagramSend) is Delivery.Undelivered.NotSent)
        assertTrue(widen(NeverThis.TooLarge(ByteCount.ZERO, ByteCount.ZERO) as DatagramSend) is Delivery.Undelivered.NotSent)
    }

    private fun widen(d: Delivery): Delivery = d
}
