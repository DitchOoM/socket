package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What every [com.ditchoom.io.BidiStreams] does, whether or not its carrier has 0-RTT (that is [EarlyBidiStreamsContract]):
 *
 * - a stream opened after the handshake arrives [Arrival.Confirmed] and reads;
 * - a connection that ends fails later opens, and ends the accept loop with it;
 * - streams arrive in the order the peer opened them;
 * - how a block ends says how its stream ends: only one that returned, or that asked for the end itself, gives the peer a finish.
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
    private suspend fun BidiConnection<S>.openWritten(text: String) {
        val opened = assertIs<StreamOpen.Opened<S>>(local.open())
        opened.stream.write { writeText(text) }.mustSucceed()
        opened.stream.closeWrite().mustSucceed()
    }

    @Test
    @JupiterTest
    fun aStreamOpenedAfterTheHandshakeArrivesConfirmedAndReads() =
        runContractTest(factory) {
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
    fun afterTheConnectionEndedAnOpenFailsWithItsEnd() =
        runContractTest(factory) {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = acceptingEach<S, Unit>({ connection.remote.acceptEach(it) }) { }
            connection.endConnection()
            // The closing side knows at once; the other side after the event reached it, which its accept loop's end is.
            val local = assertIs<StreamNotOpened.ConnectionEnded>(connection.local.open())
            assertIs<End.WeClosed>(local.end)
            assertIs<End.PeerClosed>(accepting.ended.await())
            val remote = assertIs<StreamNotOpened.ConnectionEnded>(connection.remote.open())
            assertIs<End.PeerClosed>(remote.end)
        }

    @Test
    @JupiterTest
    fun theAcceptLoopEndsWithTheConnectionsEnd() =
        runContractTest(factory) {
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
        runContractTest(factory) {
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

    @Test
    @JupiterTest
    fun aBlockThatReturnedGivesThePeerTheEndOfItsAnswer() =
        runContractTest(factory) {
            val answered = answeredBy { it.write { writeText("whole") }.mustSucceed() }
            assertEquals("whole", answered.text)
            assertSame(End.PeerFinished, answered.end)
        }

    @Test
    @JupiterTest
    fun aBlockThatWasCancelledGivesThePeerNoEndThatLooksWhole() =
        runContractTest(factory) {
            val wrote = CompletableDeferred<Unit>()
            val answered =
                answeredBy(meanwhile = {
                    wrote.await()
                    it.cancel()
                }) {
                    it.write { writeText("half") }.mustSucceed()
                    wrote.complete(Unit)
                    awaitCancellation()
                }
            assertIs<End.PeerReset>(answered.end, "the peer took a cut answer for a whole one")
        }

    @Test
    @JupiterTest
    fun aBlockThatFinishedItsAnswerAndWasCancelledAfterKeepsTheFinish() =
        runContractTest(factory) {
            val wrote = CompletableDeferred<Unit>()
            val answered =
                answeredBy(meanwhile = {
                    wrote.await()
                    it.cancel()
                }) {
                    it.write { writeText("whole") }.mustSucceed()
                    it.closeWrite().mustSucceed()
                    wrote.complete(Unit)
                    awaitCancellation()
                }
            assertEquals("whole", answered.text)
            assertSame(End.PeerFinished, answered.end)
        }

    @Test
    @JupiterTest
    fun aBlockThatThrewGivesThePeerNoEndThatLooksWhole() =
        runContractTest(factory) {
            val answered =
                answeredBy {
                    it.write { writeText("half") }.mustSucceed()
                    throw OfTheBlock()
                }
            assertIs<End.PeerReset>(answered.end, "the peer took a cut answer for a whole one")
        }

    @Test
    @JupiterTest
    fun aBlockThatThrewAfterItFinishedItsAnswerKeepsTheFinish() =
        runContractTest(factory) {
            val answered =
                answeredBy {
                    it.write { writeText("whole") }.mustSucceed()
                    it.closeWrite().mustSucceed()
                    throw OfTheBlock()
                }
            assertEquals("whole", answered.text)
            assertSame(End.PeerFinished, answered.end)
        }

    private class OfTheBlock : IllegalStateException("the application's own")

    /** What the opener of a stream reads of the answer [block] gives, once [meanwhile] has done what it does to the accept. */
    private suspend fun CoroutineScope.answeredBy(
        meanwhile: suspend (accept: Job) -> Unit = {},
        block: suspend (S) -> Unit,
    ): ReadToEnd {
        val connection = factory.create()
        connection.completeHandshake()
        val accept =
            launch {
                try {
                    connection.remote.acceptEach {
                        val stream = assertIs<Arrival.Confirmed<S>>(it).stream
                        assertEquals("ask", stream.readToEnd().text)
                        block(stream)
                    }
                } catch (_: OfTheBlock) {
                    // An engine hands what a block threw to the accept's caller, or reports it and goes on.
                }
            }
        val opened = assertIs<StreamOpen.Opened<S>>(connection.local.open())
        opened.stream.write { writeText("ask") }.mustSucceed()
        opened.stream.closeWrite().mustSucceed()
        meanwhile(accept)
        return opened.stream.readToEnd().also { accept.cancel() }
    }
}
