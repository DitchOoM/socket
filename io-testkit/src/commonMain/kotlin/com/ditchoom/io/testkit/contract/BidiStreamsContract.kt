package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What every [com.ditchoom.io.BidiStreams] does, 0-RTT included. The fixture starts before the handshake completes.
 *
 * - a stream opened after the handshake arrives [Arrival.Confirmed] and reads;
 * - one opened before it arrives [Arrival.Early]: a handle with no read verbs, whose stream is handed out only by
 *   [Arrival.Early.confirmed] (after the handshake) or [Arrival.Early.acceptReplay] (at once, the app vouching);
 * - both of those answer the same stream, and bytes sent early are read in full from it;
 * - a connection that ends first fails `confirmed()` with its end, fails later opens, and ends the accept loop with it.
 *
 * A stream lives as long as the `each` block it was handed to (the owner's scope-only rule), so every case here uses an accepted
 * stream INSIDE `each`, and reports what it saw through a channel; none keeps a stream to read it after the block returned.
 * A stream a peer opened is invisible to the other side until a byte of it arrives (a QUIC peer cannot see a stream never
 * written), so every case writes before it expects an arrival. The two sides of a connection end differently: the one that closed
 * it sees [End.WeClosed], the other [End.PeerClosed], and each case asserts the side's own end, after the event reached it.
 */
abstract class BidiStreamsContract<S : BidiStream>(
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
    fun aStreamOpenedAfterTheHandshakeArrivesConfirmedAndReads() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting =
                acceptingEach<S, ReadToEnd>({ connection.remote.acceptEach(it) }) {
                    assertIs<Arrival.Confirmed<S>>(it).stream.readToEnd()
                }
            connection.openWritten("hello")
            val read = accepting.results.receive()
            assertEquals("hello", read.text)
            assertSame(End.PeerFinished, read.end)
            connection.endConnection()
            assertIs<End.PeerClosed>(accepting.ended.await())
        }

    @Test
    @JupiterTest
    fun anEarlyStreamIsNotHandedOutUntilTheHandshakeCompletes() =
        runContractTest {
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
        runContractTest {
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
        runContractTest {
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
        runContractTest {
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

    @Test
    @JupiterTest
    fun afterTheConnectionEndedAnOpenFailsWithItsEnd() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = acceptingEach<S, Unit>({ connection.remote.acceptEach(it) }) { }
            connection.endConnection()
            // The closing side knows at once; the other side after the event reached it, which its accept loop's end is.
            val local = assertIs<StreamOpen.NotOpened.ConnectionEnded>(connection.local.open())
            assertIs<End.WeClosed>(local.end)
            assertIs<End.PeerClosed>(accepting.ended.await())
            val remote = assertIs<StreamOpen.NotOpened.ConnectionEnded>(connection.remote.open())
            assertIs<End.PeerClosed>(remote.end)
        }

    @Test
    @JupiterTest
    fun theAcceptLoopEndsWithTheConnectionsEnd() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting =
                acceptingEach<S, ReadToEnd>({ connection.remote.acceptEach(it) }) {
                    assertIs<Arrival.Confirmed<S>>(it).stream.readToEnd()
                }
            // A stream went through the loop and the loop is still running: it ends with the connection and not before.
            connection.openWritten("through")
            assertEquals("through", accepting.results.receive().text)
            assertTrue(accepting.ended.isActive, "the accept loop returned while the connection lived")
            connection.endConnection()
            assertIs<End.PeerClosed>(accepting.ended.await())
        }

    @Test
    @JupiterTest
    fun streamsArriveInTheOrderThePeerOpenedThem() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            var arrivals = 0
            val accepting =
                acceptingEach<S, Pair<Int, String>>({ connection.remote.acceptEach(it) }) {
                    // The handlers start in the order the loop hands the streams out (one thread): its count is the arrival order.
                    val nth = arrivals++
                    nth to assertIs<Arrival.Confirmed<S>>(it).stream.readToEnd().text
                }
            val names = listOf("a", "b", "c")
            for (name in names) connection.openWritten(name)
            repeat(names.size) {
                val (nth, text) = accepting.results.receive()
                assertEquals(names[nth], text, "the stream that arrived number $nth is not the one opened number $nth")
            }
            connection.endConnection()
            accepting.ended.await()
        }
}
