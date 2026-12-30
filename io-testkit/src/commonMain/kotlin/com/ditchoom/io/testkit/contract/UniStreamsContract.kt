package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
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

    @Test
    @JupiterTest
    fun theOpenerOnlyWritesAndTheAccepterOnlyReads() =
        runContractTest(factory) {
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
    fun afterTheConnectionEndedOpenUniFailsWithItsEnd() =
        runContractTest(factory) {
            val connection = factory.create()
            connection.completeHandshake()
            val accepting = acceptingEach<In, Unit>({ connection.remote.acceptUniEach(it) }) { }
            connection.endConnection()
            val local = assertIs<StreamNotOpened.ConnectionEnded>(connection.local.openUni())
            assertIs<End.WeClosed>(local.end)
            assertIs<End.PeerClosed>(accepting.ended.await())
            val remote = assertIs<StreamNotOpened.ConnectionEnded>(connection.remote.openUni())
            assertIs<End.PeerClosed>(remote.end)
        }
}
