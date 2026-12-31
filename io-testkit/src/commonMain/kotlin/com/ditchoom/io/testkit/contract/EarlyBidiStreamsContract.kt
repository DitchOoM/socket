package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What the connection of a server that accepts 0-RTT does with a stream that arrived before the handshake completed.
 * The fixture starts before the handshake completes. A carrier whose streams exist only after it (WebTransport: a session is
 * established by a request the server answers once the handshake is confirmed) has no such stream and runs [BidiStreamsContract] only.
 *
 * - `acceptEach` hands it over once the handshake completed, never when the connection ended first, and holds back no other stream for it;
 * - `acceptEachEarly` hands it over at once as [Arrival.Early]: a handle with no read verbs, whose stream is handed out only by
 *   [Arrival.Early.confirmed] (after the handshake) or [Arrival.Early.acceptReplay] (at once, the app vouching);
 * - both of those answer the same stream, and bytes sent early are read in full from it;
 * - a connection that ends first fails `confirmed()` with its end.
 *
 * As [BidiStreamsContract]: a stream is used inside its `each` block and every case writes before it expects an arrival.
 */
abstract class EarlyBidiStreamsContract<S : BidiStream>(
    private val factory: ContractFactory<EarlyBidiConnection<S>>,
) {
    /** When an early stream's `confirmed()` answered, against the test's own mark of completing the handshake. */
    private enum class Answer { BeforeTheHandshake, AfterTheHandshake }

    /** What an early stream's handler saw: when `confirmed()` answered, and the text read. */
    private class Answered(
        val answer: Answer,
        val text: String,
    )

    private suspend fun BidiConnection<S>.openWritten(text: String) {
        val opened = local.open().getOrElse { fail("no stream: $it") }
        opened.write { writeText(text) }.mustSucceed()
        opened.closeWrite().mustSucceed()
    }

    @Test
    @JupiterTest
    fun acceptEachHoldsAnEarlyStreamUntilTheHandshakeCompletes() =
        runContractTest(factory) {
            val connection = factory.create().connection
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<S, Answered>({ connection.remote.acceptEach(it) }) { stream ->
                    Answered(if (handshook.isCompleted) Answer.AfterTheHandshake else Answer.BeforeTheHandshake, stream.readToEnd().text)
                }
            connection.openWritten("early")
            // The mark is set before the handshake completes: a block that ran earlier saw it unset.
            handshook.complete(Unit)
            connection.completeHandshake()
            val answered = accepting.results.receive()
            assertSame(Answer.AfterTheHandshake, answered.answer, "acceptEach handed over a stream that can be a replay")
            assertEquals("early", answered.text)
            connection.endConnection()
            accepting.ended.await()
        }

    @Test
    @JupiterTest
    fun acceptEachRunsNoBlockForAStreamWhoseHandshakeNeverCompletes() =
        runContractTest(factory) {
            val connection = factory.create().connection
            val accepting = acceptingEach<S, Unit>({ connection.remote.acceptEach(it) }) { }
            connection.openWritten("never confirmed")
            connection.endConnection()
            val loopEnd = accepting.ended.await()
            assertTrue(connection.endSeenBeforeHandshake.isInstance(loopEnd), "the accept loop ended with $loopEnd")
            assertTrue(accepting.results.receiveCatching().isClosed, "a block ran for a stream that was never confirmed")
        }

    @Test
    @JupiterTest
    fun anEarlyStreamIsNotHandedOutUntilTheHandshakeCompletes() =
        runContractTest(factory) {
            val early = factory.create()
            val connection = early.connection
            val arrived = CompletableDeferred<Unit>()
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<Arrival<S>, Answered>({ early.acceptEachEarly(it) }) { arrival ->
                    val handle = assertIs<Arrival.Early<S>>(arrival)
                    arrived.complete(Unit)
                    val stream = handle.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
                    Answered(if (handshook.isCompleted) Answer.AfterTheHandshake else Answer.BeforeTheHandshake, stream.readToEnd().text)
                }
            connection.openWritten("early")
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

    @Test
    @JupiterTest
    fun acceptReplayHandsOutTheStreamAtOnceAndItReadsTheEarlyBytes() =
        runContractTest(factory) {
            val early = factory.create()
            val connection = early.connection
            val accepting =
                acceptingEach<Arrival<S>, ReadToEnd>({ early.acceptEachEarly(it) }) { arrival ->
                    assertIs<Arrival.Early<S>>(arrival).acceptReplay(ReplaySafe.Idempotent).readToEnd()
                }
            connection.openWritten("replayable")
            assertEquals("replayable", accepting.results.receive().text)
            connection.endConnection()
            accepting.ended.await()
        }

    @Test
    @JupiterTest
    fun confirmedAndAcceptReplayAnswerTheSameStream() =
        runContractTest(factory) {
            val early = factory.create()
            val connection = early.connection
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<Arrival<S>, Boolean>({ early.acceptEachEarly(it) }) { arrival ->
                    val handle = assertIs<Arrival.Early<S>>(arrival)
                    val replayed = handle.acceptReplay(ReplaySafe.Idempotent)
                    handshook.await()
                    val confirmed = handle.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
                    replayed === confirmed
                }
            connection.openWritten("same")
            handshook.complete(Unit)
            connection.completeHandshake()
            assertTrue(accepting.results.receive(), "confirmed() answered another stream than acceptReplay()")
            connection.endConnection()
            accepting.ended.await()
        }

    @Test
    @JupiterTest
    fun aConnectionThatEndsBeforeTheHandshakeFailsConfirmed() =
        runContractTest(factory) {
            val early = factory.create()
            val connection = early.connection
            val arrived = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<Arrival<S>, Failure>({ early.acceptEachEarly(it) }) { arrival ->
                    val handle = assertIs<Arrival.Early<S>>(arrival)
                    arrived.complete(Unit)
                    handle.confirmed().failureOrFail()
                }
            connection.openWritten("never confirmed")
            arrived.await()
            connection.endConnection()
            val seen = accepting.results.receive()
            assertTrue(connection.endSeenBeforeHandshake.isInstance(seen), "confirmed() failed with $seen")
            val loopEnd = accepting.ended.await()
            assertTrue(connection.endSeenBeforeHandshake.isInstance(loopEnd), "the accept loop ended with $loopEnd")
        }
}
