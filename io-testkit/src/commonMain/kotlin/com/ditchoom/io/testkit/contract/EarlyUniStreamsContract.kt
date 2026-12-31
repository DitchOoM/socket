package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * What the connection of a server that accepts 0-RTT does with a receive-only stream that arrived early: gated exactly as a
 * bidirectional one ([EarlyBidiStreamsContract]), no stream until the handshake completes or the app accepts. A carrier with
 * no early streams runs [UniStreamsContract] only.
 */
abstract class EarlyUniStreamsContract<Out : SendStream, In : ReceiveStream>(
    private val factory: ContractFactory<EarlyUniConnection<Out, In>>,
) {
    /** When an early stream's `confirmed()` answered, against the test's own mark of completing the handshake. */
    private enum class Answer { BeforeTheHandshake, AfterTheHandshake }

    private class Answered(
        val answer: Answer,
        val text: String,
    )

    @Test
    @JupiterTest
    fun anEarlyUniStreamIsGatedLikeABidiOne() =
        runContractTest(factory) {
            val early = factory.create()
            val connection = early.connection
            val arrived = CompletableDeferred<Unit>()
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<Arrival<In>, Answered>({ early.acceptUniEachEarly(it) }) { arrival ->
                    val handle = assertIs<Arrival.Early<In>>(arrival)
                    arrived.complete(Unit)
                    val inbound = handle.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
                    Answered(if (handshook.isCompleted) Answer.AfterTheHandshake else Answer.BeforeTheHandshake, inbound.readToEnd().text)
                }
            val out = connection.local.openUni().getOrElse { fail("no stream: $it") }
            out.write { writeText("early") }.mustSucceed()
            out.closeWrite().mustSucceed()
            arrived.await()
            // The mark is set before the handshake completes: a confirmed() that answered earlier saw it unset.
            handshook.complete(Unit)
            connection.completeHandshake()
            val answered = accepting.results.receive()
            assertSame(Answer.AfterTheHandshake, answered.answer, "confirmed() answered before the handshake completed")
            assertEquals("early", answered.text)
            connection.endConnection()
            accepting.ended.await()
        }
}
