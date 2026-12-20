package com.ditchoom.http.h3.webtransport

import com.ditchoom.webtransport.WebTransportDatagramSendDelivery
import com.ditchoom.webtransport.WebTransportStreamDelivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** WebTransport streams report five words, datagrams three. No `when` has an `else`. */
class WebTransportDeliveryShapeTests {
    private fun coarse(d: WebTransportStreamDelivery): String =
        when (d) {
            is WebTransportStreamDelivery.Pending -> "pending"
            is WebTransportStreamDelivery.Delivered -> "delivered"
            is WebTransportStreamDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: WebTransportStreamDelivery): String =
        when (d) {
            WebTransportStreamDelivery.Queued -> "queued"
            WebTransportStreamDelivery.Sent -> "sent"
            WebTransportStreamDelivery.Acked -> "acked"
            WebTransportStreamDelivery.NotSent -> "notSent"
            WebTransportStreamDelivery.SentNoAck -> "sentNoAck"
        }

    private fun coarse(d: WebTransportDatagramSendDelivery): String =
        when (d) {
            is WebTransportDatagramSendDelivery.Pending -> "pending"
            is WebTransportDatagramSendDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: WebTransportDatagramSendDelivery): String =
        when (d) {
            WebTransportDatagramSendDelivery.Queued -> "queued"
            WebTransportDatagramSendDelivery.Sent -> "sent"
            WebTransportDatagramSendDelivery.NotSent -> "notSent"
        }

    @Test
    fun streamMatchesAtBothLevels() {
        val all =
            listOf(
                WebTransportStreamDelivery.Queued,
                WebTransportStreamDelivery.Sent,
                WebTransportStreamDelivery.Acked,
                WebTransportStreamDelivery.NotSent,
                WebTransportStreamDelivery.SentNoAck,
            )
        assertEquals(listOf("pending", "pending", "delivered", "undelivered", "undelivered"), all.map { coarse(it) })
        assertEquals(listOf("queued", "sent", "acked", "notSent", "sentNoAck"), all.map { fine(it) })
    }

    @Test
    fun datagramMatchesAtBothLevels() {
        val all =
            listOf(WebTransportDatagramSendDelivery.Queued, WebTransportDatagramSendDelivery.Sent, WebTransportDatagramSendDelivery.NotSent)
        assertEquals(listOf("pending", "pending", "undelivered"), all.map { coarse(it) })
        assertEquals(listOf("queued", "sent", "notSent"), all.map { fine(it) })
    }

    @Test
    fun sendResultsAreQueuedOrNotSent() {
        assertTrue(WebTransportSend.Queued is WebTransportSend)
        assertTrue(WebTransportDatagramSend.Queued is WebTransportDatagramSend)
        assertTrue((WebTransportGone.NotNegotiated as WebTransportDatagramSend) is WebTransportDatagramSend.NotSent)
    }
}
