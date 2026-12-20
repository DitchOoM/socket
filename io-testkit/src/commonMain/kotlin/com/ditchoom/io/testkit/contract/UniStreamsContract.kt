package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What every [com.ditchoom.io.UniStreams] does. The direction is the type, and the contract holds the engine to it:
 *
 * - what the opener gets is a [SendStream] only, and what the accepter gets a [ReceiveStream] only: neither is also the other;
 * - bytes written by the opener are read by the accepter, then `PeerFinished` after `closeWrite`;
 * - an early uni stream is gated exactly as a bidirectional one: no stream until the handshake completes or the app accepts;
 * - a connection that ended fails `openUni` with its end.
 *
 * As [BidiStreamsContract]: an accepted stream is used inside its `each` block and no longer, every case writes before it
 * expects an arrival, and each side asserts its own end ([End.WeClosed] for the closer, [End.PeerClosed] for the other).
 */
abstract class UniStreamsContract<Out : SendStream, In : ReceiveStream>(
    private val factory: ContractFactory<UniConnection<Out, In>>,
) {
    /** The verbs an accepted uni stream has: the contract holds it to reading only. */
    private enum class Verbs { ReadOnly, AlsoWrites }

    /** What the accepter's handler saw of an inbound stream: its read, and its verbs. */
    private class Inbound(
        val read: ReadToEnd,
        val verbs: Verbs,
    )

    /** When an early stream's `confirmed()` answered, against the test's own mark of completing the handshake. */
    private enum class Answer { BeforeTheHandshake, AfterTheHandshake }

    private class Answered(
        val answer: Answer,
        val text: String,
    )

    @Test
    @JupiterTest
    fun theOpenerOnlyWritesAndTheAccepterOnlyReads() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting =
                acceptingEach<In, Inbound>({ connection.remote.acceptUniEach(it) }) {
                    val inbound = assertIs<Arrival.Confirmed<In>>(it).stream
                    val receiver: Any = inbound
                    Inbound(inbound.readToEnd(), if (receiver is SendStream) Verbs.AlsoWrites else Verbs.ReadOnly)
                }
            val out = assertIs<StreamOpen.Opened<Out>>(connection.local.openUni()).stream
            val sender: Any = out
            assertFalse(sender is ReceiveStream, "an opened uni stream has read verbs")
            out.write { writeText("one way") }.mustSucceed()
            out.closeWrite().mustSucceed()
            val seen = accepting.results.receive()
            assertSame(Verbs.ReadOnly, seen.verbs, "an accepted uni stream has write verbs")
            assertEquals("one way", seen.read.text)
            assertSame(End.PeerFinished, seen.read.end)
            connection.endConnection()
            assertIs<End.PeerClosed>(accepting.ended.await())
        }

    @Test
    @JupiterTest
    fun anEarlyUniStreamIsGatedLikeABidiOne() =
        runContractTest {
            val connection = factory.create()
            val arrived = CompletableDeferred<Unit>()
            val handshook = CompletableDeferred<Unit>()
            val accepting =
                acceptingEach<In, Answered>({ connection.remote.acceptUniEach(it) }) { arrival ->
                    val early = assertIs<Arrival.Early<In>>(arrival)
                    arrived.complete(Unit)
                    val inbound = early.confirmed().fold({ it }, { throw AssertionError("confirmed() failed with $it") })
                    Answered(if (handshook.isCompleted) Answer.AfterTheHandshake else Answer.BeforeTheHandshake, inbound.readToEnd().text)
                }
            val out = assertIs<StreamOpen.Opened<Out>>(connection.local.openUni()).stream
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

    @Test
    @JupiterTest
    fun afterTheConnectionEndedOpenUniFailsWithItsEnd() =
        runContractTest {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = acceptingEach<In, Unit>({ connection.remote.acceptUniEach(it) }) { }
            connection.endConnection()
            val local = assertIs<StreamOpen.NotOpened.ConnectionEnded>(connection.local.openUni())
            assertIs<End.WeClosed>(local.end)
            assertIs<End.PeerClosed>(accepting.ended.await())
            val remote = assertIs<StreamOpen.NotOpened.ConnectionEnded>(connection.remote.openUni())
            assertIs<End.PeerClosed>(remote.end)
        }
}
