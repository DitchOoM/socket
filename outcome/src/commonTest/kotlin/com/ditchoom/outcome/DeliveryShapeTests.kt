package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The shared delivery words are a closed set. Every `when` here has no `else`, so adding a case stops this file compiling.
 * A protocol with fewer words declares its own sealed type in its own module (it cannot extend [Delivery]).
 */
class DeliveryShapeTests {
    private fun coarse(d: Delivery): String =
        when (d) {
            is Delivery.Pending -> "pending"
            is Delivery.Delivered -> "delivered"
            is Delivery.Undelivered -> "undelivered"
        }

    private fun fine(d: Delivery): String =
        when (d) {
            Delivery.Pending.Queued -> "queued"
            Delivery.Pending.Sent -> "sent"
            Delivery.Delivered.Acked -> "acked"
            Delivery.Delivered.Completed -> "completed"
            Delivery.Undelivered.NotSent -> "notSent"
            Delivery.Undelivered.SentNoAck -> "sentNoAck"
            is Delivery.Undelivered.Refused -> "refused"
        }

    @Test
    fun matchesAtBothLevels() {
        val refused = Delivery.Undelivered.Refused(SampleRefusal)
        val all =
            listOf(
                Delivery.Pending.Queued,
                Delivery.Pending.Sent,
                Delivery.Delivered.Acked,
                Delivery.Delivered.Completed,
                Delivery.Undelivered.NotSent,
                Delivery.Undelivered.SentNoAck,
                refused,
            )
        assertEquals(
            listOf("queued", "sent", "acked", "completed", "notSent", "sentNoAck", "refused"),
            all.map { fine(it) },
        )
        assertEquals(
            listOf("pending", "pending", "delivered", "delivered", "undelivered", "undelivered", "undelivered"),
            all.map { coarse(it) },
        )
        assertSame(SampleRefusal, refused.reason)
    }

    @Test
    fun refusedIsAValueOfItsReason() {
        assertEquals(Delivery.Undelivered.Refused(SampleRefusal), Delivery.Undelivered.Refused(SampleRefusal))
    }

    @OptIn(ProtocolAuthor::class)
    private object SampleRefusal : Failure {
        override val kind: FailureKind get() = FailureKind.declined
    }
}
