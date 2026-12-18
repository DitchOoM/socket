package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The shared delivery words, implemented the way a protocol in another module implements them: one sealed type per
 * protocol, holding only its real leaves. Every `when` here has no `else`, so adding a leaf stops this file compiling,
 * and a protocol's `when` never lists a case it cannot report. MQTT and WebSocket live in their own repositories; the
 * two samples below are the shape their mapping note describes.
 */
class DeliveryShapeTests {
    // WebSocket: no Acked, no Completed, no Refused.
    private sealed interface WsDelivery : Delivery {
        sealed interface Pending :
            WsDelivery,
            Delivery.Pending

        sealed interface Undelivered :
            WsDelivery,
            Delivery.Undelivered

        data object Queued : Pending, Delivery.Pending.Queued

        data object Sent : Pending, Delivery.Pending.Sent

        data object NotSent : Undelivered, Delivery.Undelivered.NotSent

        data object SentNoAck : Undelivered, Delivery.Undelivered.SentNoAck
    }

    // MQTT: every level, one leaf with a reason.
    private sealed interface MqttDelivery : Delivery {
        sealed interface Pending :
            MqttDelivery,
            Delivery.Pending

        sealed interface Delivered :
            MqttDelivery,
            Delivery.Delivered

        sealed interface Undelivered :
            MqttDelivery,
            Delivery.Undelivered

        data object Queued : Pending, Delivery.Pending.Queued

        data object Sent : Pending, Delivery.Pending.Sent

        data object Acked : Delivered, Delivery.Delivered.Acked

        data object Completed : Delivered, Delivery.Delivered.Completed

        data object NotSent : Undelivered, Delivery.Undelivered.NotSent

        data object SentNoAck : Undelivered, Delivery.Undelivered.SentNoAck

        class Refused(
            override val reason: Failure,
        ) : Undelivered,
            Delivery.Undelivered.Refused
    }

    private fun coarse(d: WsDelivery): String =
        when (d) {
            is WsDelivery.Pending -> "pending"
            is WsDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: WsDelivery): String =
        when (d) {
            WsDelivery.Queued -> "queued"
            WsDelivery.Sent -> "sent"
            WsDelivery.NotSent -> "notSent"
            WsDelivery.SentNoAck -> "sentNoAck"
        }

    private fun coarse(d: MqttDelivery): String =
        when (d) {
            is MqttDelivery.Pending -> "pending"
            is MqttDelivery.Delivered -> "delivered"
            is MqttDelivery.Undelivered -> "undelivered"
        }

    private fun fine(d: MqttDelivery): String =
        when (d) {
            MqttDelivery.Queued -> "queued"
            MqttDelivery.Sent -> "sent"
            MqttDelivery.Acked -> "acked"
            MqttDelivery.Completed -> "completed"
            MqttDelivery.NotSent -> "notSent"
            MqttDelivery.SentNoAck -> "sentNoAck"
            is MqttDelivery.Refused -> "refused"
        }

    @Test
    fun webSocketMatchesAtBothLevels() {
        assertEquals("pending", coarse(WsDelivery.Queued))
        assertEquals("undelivered", coarse(WsDelivery.SentNoAck))
        val all = listOf(WsDelivery.Queued, WsDelivery.Sent, WsDelivery.NotSent, WsDelivery.SentNoAck)
        assertEquals(listOf("queued", "sent", "notSent", "sentNoAck"), all.map { fine(it) })
    }

    @Test
    fun mqttMatchesAtBothLevels() {
        val refused = MqttDelivery.Refused(SampleRefusal)
        assertEquals("undelivered", coarse(refused))
        assertEquals("refused", fine(refused))
        assertSame(SampleRefusal, refused.reason)
        assertEquals("delivered", coarse(MqttDelivery.Completed))
        assertEquals("pending", coarse(MqttDelivery.Sent))
    }

    @Test
    fun sharedWordsAreReachableWithoutTheProtocolType() {
        val any = widen(MqttDelivery.Acked)
        assertTrue(any is Delivery.Delivered.Acked)
        assertTrue(any is Delivery.Delivered)
        assertTrue(widen(MqttDelivery.NotSent) is Delivery.Undelivered.NotSent)
        assertTrue(widen(WsDelivery.Sent) !is Delivery.Delivered)
    }

    private fun widen(d: Delivery): Delivery = d

    private object SampleRefusal : Rejected
}
