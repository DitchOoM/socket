package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a [com.ditchoom.io.BidiStreams] of a carrier with 0-RTT does with a stream that arrived before the handshake completed.
 * The fixture starts before the handshake completes. A carrier whose streams exist only after it (WebTransport: a session is
 * established by a request the server answers once the handshake is confirmed) has no such stream and runs [BidiStreamsContract] only.
 *
 * - one opened before the handshake arrives [Arrival.Early]: a handle with no read verbs, whose stream is handed out only by
 *   [Arrival.Early.confirmed] (after the handshake) or [Arrival.Early.acceptReplay] (at once, the app vouching);
 * - both of those answer the same stream, and bytes sent early are read in full from it;
 * - a connection that ends first fails `confirmed()` with its end.
 *
 * As [BidiStreamsContract]: a stream is used inside its `each` block and every case writes before it expects an arrival.
 */
abstract class EarlyBidiStreamsContract<S : BidiStream>(
    private val factory: ContractFactory<BidiConnection<S>>,
) {
    /** When an early stream's `confirmed()` answered, against the test's own mark of completing the handshake. */
    private enum class Answer { BeforeTheHandshake, AfterTheHandshake }

    /** What an early stream's handler saw: when `confirmed()` answered, and the text read. */
    private class Answered(
        val answer: Answer,
        val text: String,
    )

    private suspend fun BidiConnection<S>.openWritten(text: String) {
        val opened = assertIs<StreamOpen.Opened<S>>(local.open())
        opened.stream.write { writeText(text) }.mustSucceed()
        opened.stream.closeWrite().mustSucceed()
    }

    @Test
    @JupiterTest
    fun anEarlyStreamIsNotHandedOutUntilTheHandshakeCompletes() =
        runContractTest(factory) {
            val connection = factory.create()
            val arrived = CompletableDeferred<Unit>()
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<S, Answered>({ connection.remote.acceptEach(it) }) { arrival ->
                    val early = assertIs<Arrival.Early<S>>(arrival)
                    arrived.complete(Unit)
                    val stream = early.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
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
            val connection = factory.create()
            val accepting =
                acceptingEach<S, ReadToEnd>({ connection.remote.acceptEach(it) }) { arrival ->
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
            val connection = factory.create()
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<S, Boolean>({ connection.remote.acceptEach(it) }) { arrival ->
                    val early = assertIs<Arrival.Early<S>>(arrival)
                    val replayed = early.acceptReplay(ReplaySafe.Idempotent)
                    handshook.await()
                    val confirmed = early.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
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
            val connection = factory.create()
            val arrived = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<S, Failure>({ connection.remote.acceptEach(it) }) { arrival ->
                    val early = assertIs<Arrival.Early<S>>(arrival)
                    arrived.complete(Unit)
                    early.confirmed().failureOrFail()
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
