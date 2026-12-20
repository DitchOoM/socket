package com.ditchoom.outcome

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class FailureFactsTests {
    private data class Leaf(
        override val state: FailureFacts.State,
        override val cause: FailureFacts.Cause,
        override val retry: FailureFacts.Retry,
    ) : FailureFacts

    private class Ours(
        override val failure: FailureFacts,
    ) : Exception(),
        FailureException

    private val leaf = Leaf(FailureFacts.State.NeverOpened, FailureFacts.Cause.Peer, FailureFacts.Retry.Transient)

    @Test
    fun anExceptionOfOursAnswersItsFacts() {
        assertEquals(FactsOf.Ours(leaf), Ours(leaf).failureFacts())
    }

    @Test
    fun aForeignThrowableIsNotOurs() {
        assertEquals(FactsOf.NotOurs, IllegalStateException("x").failureFacts())
    }

    @Test
    fun aCancellationIsNeverOurs() {
        assertEquals(FactsOf.NotOurs, CancellationException("x").failureFacts())
    }

    @Test
    fun deliveryWordsAreTheSharedVocabulary() {
        assertIs<DeliveryAtFailure>(Delivery.Undelivered.NotSent)
        assertIs<DeliveryAtFailure>(Delivery.Undelivered.SentNoAck)
        assertIs<DeliveryAtFailure>(Delivery.Delivered.Acked)

        // Exhaustive without an else: the failure-time words are exactly these three.
        fun word(d: DeliveryAtFailure): String =
            when (d) {
                Delivery.Undelivered.NotSent -> "not sent"
                Delivery.Undelivered.SentNoAck -> "sent, no ack"
                Delivery.Delivered.Acked -> "acked"
            }
        assertEquals("not sent", word(Delivery.Undelivered.NotSent))
    }

    @Test
    fun aRetryWhenMatchesExhaustively() {
        val retries: List<FailureFacts.Retry> =
            listOf(
                FailureFacts.Retry.Transient,
                FailureFacts.Retry.OnNetworkChange,
                FailureFacts.Retry.PeerSaid.After(3.seconds),
                FailureFacts.Retry.PeerSaid.Elsewhere,
                FailureFacts.Retry.NotAsIs,
            )
        val words =
            retries.map {
                when (it) {
                    FailureFacts.Retry.Transient -> "t"
                    FailureFacts.Retry.OnNetworkChange -> "n"
                    is FailureFacts.Retry.PeerSaid.After -> "a"
                    FailureFacts.Retry.PeerSaid.Elsewhere -> "e"
                    FailureFacts.Retry.NotAsIs -> "x"
                }
            }
        assertEquals(listOf("t", "n", "a", "e", "x"), words)
    }
}
