package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
 */
abstract class BidiStreamsContract<S : BidiStream>(
    private val factory: ContractFactory<BidiConnection<S>>,
) {
    private val over: End = End.WeClosed(EndCode.None)

    @Test
    @JupiterTest
    fun aStreamOpenedAfterTheHandshakeArrivesConfirmedAndReads() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = accepting { each -> connection.remote.acceptEach(each) }
            val opened = assertIs<StreamOpen.Opened<S>>(connection.local.open())
            opened.stream.write { writeText("hello") }.mustSucceed()
            opened.stream.closeWrite().mustSucceed()
            val arrival = accepting.arrivals.receive()
            val stream = assertIs<Arrival.Confirmed<S>>(arrival).stream
            val read = stream.readToEnd()
            assertEquals("hello", read.text)
            assertSame(End.PeerFinished, read.end)
            connection.endConnection(over)
        }

    @Test
    @JupiterTest
    fun anEarlyStreamIsNotHandedOutUntilTheHandshakeCompletes() =
        runContractTest {
            val connection = factory.create()
            val accepting = accepting { each -> connection.remote.acceptEach(each) }
            val opened = assertIs<StreamOpen.Opened<S>>(connection.local.open())
            opened.stream.write { writeText("early") }.mustSucceed()
            opened.stream.closeWrite().mustSucceed()
            val early = assertIs<Arrival.Early<S>>(accepting.arrivals.receive())
            val confirmed = async { early.confirmed() }
            repeat(PATIENCE) { yield() }
            assertFalse(confirmed.isCompleted, "confirmed() answered before the handshake completed")
            connection.completeHandshake()
            val stream = confirmed.await().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
            assertEquals("early", stream.readToEnd().text)
            connection.endConnection(over)
        }

    @Test
    @JupiterTest
    fun acceptReplayHandsOutTheStreamAtOnceAndItReadsTheEarlyBytes() =
        runContractTest {
            val connection = factory.create()
            val accepting = accepting { each -> connection.remote.acceptEach(each) }
            val opened = assertIs<StreamOpen.Opened<S>>(connection.local.open())
            opened.stream.write { writeText("replayable") }.mustSucceed()
            opened.stream.closeWrite().mustSucceed()
            val early = assertIs<Arrival.Early<S>>(accepting.arrivals.receive())
            val stream = early.acceptReplay(ReplaySafe.Idempotent)
            assertEquals("replayable", stream.readToEnd().text)
            connection.endConnection(over)
        }

    @Test
    @JupiterTest
    fun confirmedAndAcceptReplayAnswerTheSameStream() =
        runContractTest {
            val connection = factory.create()
            val accepting = accepting { each -> connection.remote.acceptEach(each) }
            assertIs<StreamOpen.Opened<S>>(connection.local.open())
            val early = assertIs<Arrival.Early<S>>(accepting.arrivals.receive())
            val replayed = early.acceptReplay(ReplaySafe.Idempotent)
            connection.completeHandshake()
            val confirmed = early.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
            assertSame(replayed, confirmed)
            connection.endConnection(over)
        }

    @Test
    @JupiterTest
    fun aConnectionThatEndsBeforeTheHandshakeFailsConfirmed() =
        runContractTest {
            val connection = factory.create()
            val accepting = accepting { each -> connection.remote.acceptEach(each) }
            assertIs<StreamOpen.Opened<S>>(connection.local.open())
            val early = assertIs<Arrival.Early<S>>(accepting.arrivals.receive())
            connection.endConnection(over)
            assertSame(over, early.confirmed().failureOrFail())
        }

    @Test
    @JupiterTest
    fun afterTheConnectionEndedAnOpenFailsWithItsEnd() =
        runContractTest {
            val connection = factory.create()
            connection.endConnection(over)
            val result = connection.local.open()
            val ended = assertIs<StreamOpen.NotOpened.ConnectionEnded>(result)
            assertSame(over, ended.end)
        }

    @Test
    @JupiterTest
    fun theAcceptLoopEndsWithTheConnectionsEnd() =
        runContractTest {
            val connection = factory.create()
            val loop = async { connection.remote.acceptEach { } }
            repeat(PATIENCE) { yield() }
            assertTrue(loop.isActive, "the accept loop returned while the connection lived")
            connection.endConnection(over)
            assertSame(over, loop.await())
        }

    @Test
    @JupiterTest
    fun streamsArriveInTheOrderThePeerOpenedThem() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = accepting { each -> connection.remote.acceptEach(each) }
            for (name in listOf("a", "b", "c")) {
                val opened = assertIs<StreamOpen.Opened<S>>(connection.local.open())
                opened.stream.write { writeText(name) }.mustSucceed()
                opened.stream.closeWrite().mustSucceed()
            }
            val seen = StringBuilder()
            repeat(3) { seen.append(assertIs<Arrival.Confirmed<S>>(accepting.arrivals.receive()).stream.readToEnd().text) }
            assertEquals("abc", seen.toString())
            connection.endConnection(over)
        }

    private companion object {
        const val PATIENCE = 20
    }
}
