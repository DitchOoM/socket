package com.ditchoom.quic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A QUIC stream reports five words: no `Completed`, no `Refused`.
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
}
