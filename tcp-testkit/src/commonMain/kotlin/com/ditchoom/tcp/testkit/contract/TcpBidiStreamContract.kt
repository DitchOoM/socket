package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.map
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * What a TCP engine does as a [com.ditchoom.io.BidiStream]: every case of the io [BidiStreamContract] on the pair's two ends, plus
 * what is TCP's own (RFC 9293 section 3.6, the graceful close):
 *
 * - a graceful [com.ditchoom.tcp.TcpConnection.close] after a write drops no byte: the peer reads everything written before it,
 *   and then the end ([End.PeerFinished]), whatever the platform queues in between;
 * - a side that ended its direction with `closeWrite` is read to that end by the peer, which answers only after it (the exchange a
 *   request/response protocol with a half-close makes), and the peer that was ended on still writes to it.
 *
 * An engine subclasses it once, with a factory of connected pairs ([TcpPair]) made by its own code. Runs on the JUnit Platform and
 * on Kotlin/Native alike.
 */
abstract class TcpBidiStreamContract(
    private val pairs: ContractFactory<TcpPair>,
) : BidiStreamContract(pairs.map { it.bidi() }) {
    /** The kernel's buffers grow to several MiB on each side; four pairs of a test, with a cancelled message's copy each, fit a phone's heap. */
    override val longMessage: ByteCount get() = 12.MiB

    @Test
    fun aGracefulCloseDropsNoByteWrittenBeforeIt() =
        runTcpContract(pairs) {
            val pair = pairs.create()
            pair.client.write { writeText("last words") }.mustSucceed()
            // close() waits (bounded) for the peer's end, so it runs beside the peer's reading.
            val closing = async { pair.client.close() }
            val read = pair.accepted.readToEnd()
            assertEquals("last words", read.text)
            assertSame(End.PeerFinished, read.end)
            pair.accepted.close()
            closing.await()
        }

    @Test
    fun aPeerThatAnswersOnlyAfterReadingOurEndIsAnswered() =
        runTcpContract(pairs) {
            val pair = pairs.create()
            pair.client.write { writeText("ping") }.mustSucceed()
            pair.client.closeWrite().mustSucceed()
            // The answer can only follow the end: the peer reads to our end first.
            val asked = pair.accepted.readToEnd()
            assertEquals("ping", asked.text)
            assertSame(End.PeerFinished, asked.end)
            pair.accepted.write { writeText("pong:${asked.text}") }.mustSucceed()
            pair.accepted.closeWrite().mustSucceed()
            val answered = pair.client.readToEnd()
            assertEquals("pong:ping", answered.text)
            assertSame(End.PeerFinished, answered.end)
        }

    @Test
    fun anAcceptedSideThatEndedItsDirectionStillReadsWhatTheClientWritesAfterwards() =
        runTcpContract(pairs) {
            val pair = pairs.create()
            pair.accepted.write { writeText("hello") }.mustSucceed()
            pair.accepted.closeWrite().mustSucceed()
            assertEquals("hello", pair.client.readToEnd().text)
            pair.client.write { writeText("back") }.mustSucceed()
            pair.client.closeWrite().mustSucceed()
            val read = pair.accepted.readToEnd()
            assertEquals("back", read.text)
            assertSame(End.PeerFinished, read.end)
        }
}
