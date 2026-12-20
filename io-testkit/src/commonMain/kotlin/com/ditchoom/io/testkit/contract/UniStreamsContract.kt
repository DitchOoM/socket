package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * What every [com.ditchoom.io.UniStreams] does. The direction is the type, and the contract holds the engine to it:
 *
 * - what the opener gets is a [SendStream] only, and what the accepter gets a [ReceiveStream] only: neither is also the other;
 * - bytes written by the opener are read by the accepter, then `PeerFinished` after `closeWrite`;
 * - an early uni stream is gated exactly as a bidirectional one: no stream until the handshake completes or the app accepts;
 * - a connection that ended fails `openUni` with its end.
 */
abstract class UniStreamsContract<Out : SendStream, In : ReceiveStream>(
    private val factory: ContractFactory<UniConnection<Out, In>>,
) {
    private val over: End = End.WeClosed(EndCode.None)

    @Test
    @JupiterTest
    fun theOpenerOnlyWritesAndTheAccepterOnlyReads() =
        runTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = accepting { each -> connection.remote.acceptUniEach(each) }
            val out = assertIs<StreamOpen.Opened<Out>>(connection.local.openUni()).stream
            out.write { writeText("one way") }.mustSucceed()
            out.closeWrite().mustSucceed()
            val inbound = assertIs<Arrival.Confirmed<In>>(accepting.arrivals.receive()).stream
            val sender: Any = out
            val receiver: Any = inbound
            assertFalse(sender is ReceiveStream, "an opened uni stream has read verbs")
            assertFalse(receiver is SendStream, "an accepted uni stream has write verbs")
            val read = inbound.readToEnd()
            assertEquals("one way", read.text)
            assertSame(End.PeerFinished, read.end)
            connection.endConnection(over)
        }

    @Test
    @JupiterTest
    fun anEarlyUniStreamIsGatedLikeABidiOne() =
        runTest {
            val connection = factory.create()
            val accepting = accepting { each -> connection.remote.acceptUniEach(each) }
            val out = assertIs<StreamOpen.Opened<Out>>(connection.local.openUni()).stream
            out.write { writeText("early") }.mustSucceed()
            out.closeWrite().mustSucceed()
            val early = assertIs<Arrival.Early<In>>(accepting.arrivals.receive())
            val confirmed = async { early.confirmed() }
            repeat(PATIENCE) { yield() }
            assertFalse(confirmed.isCompleted, "confirmed() answered before the handshake completed")
            connection.completeHandshake()
            val inbound = confirmed.await().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
            assertEquals("early", inbound.readToEnd().text)
            connection.endConnection(over)
        }

    @Test
    @JupiterTest
    fun afterTheConnectionEndedOpenUniFailsWithItsEnd() =
        runTest {
            val connection = factory.create()
            connection.endConnection(over)
            val ended = assertIs<StreamOpen.NotOpened.ConnectionEnded>(connection.local.openUni())
            assertSame(over, ended.end)
        }

    private companion object {
        const val PATIENCE = 20
    }
}
