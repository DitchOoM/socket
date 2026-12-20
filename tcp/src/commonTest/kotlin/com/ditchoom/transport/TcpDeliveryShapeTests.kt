package com.ditchoom.transport

import com.ditchoom.tcp.TcpDelivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** TCP reports five words: no `Completed`, no `Refused`. Both `when`s have no `else`, so they stay exhaustive. */
class TcpDeliveryShapeTests {
    private fun coarse(d: TcpDelivery): String =
        when (d) {
            is TcpDelivery.Pending -> "pending"
            is TcpDelivery.Delivered -> "delivered"
            is TcpDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: TcpDelivery): String =
        when (d) {
            TcpDelivery.Queued -> "queued"
            TcpDelivery.Sent -> "sent"
            TcpDelivery.Acked -> "acked"
            TcpDelivery.NotSent -> "notSent"
            TcpDelivery.SentNoAck -> "sentNoAck"
        }

    @Test
    fun everyLeafMatchesAtBothLevels() {
        val all = listOf(TcpDelivery.Queued, TcpDelivery.Sent, TcpDelivery.Acked, TcpDelivery.NotSent, TcpDelivery.SentNoAck)
        assertEquals(listOf("pending", "pending", "delivered", "undelivered", "undelivered"), all.map { coarse(it) })
        assertEquals(listOf("queued", "sent", "acked", "notSent", "sentNoAck"), all.map { fine(it) })
    }

    @Test
    fun leavesAreGroupedByTheSharedLevels() {
        assertTrue(TcpDelivery.Queued is TcpDelivery.Pending)
        assertTrue(TcpDelivery.Acked is TcpDelivery.Delivered)
        assertTrue(TcpDelivery.NotSent is TcpDelivery.Undelivered)
    }
}
