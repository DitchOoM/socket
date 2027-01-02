package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.MessageShape
import com.ditchoom.io.testkit.contract.map
import com.ditchoom.io.testkit.contract.writeMessage
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.tcp.TcpConnectionLife
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a TCP engine does as a [com.ditchoom.io.BidiStream]: every case of the io [BidiStreamContract] on the pair's two ends, plus
 * what is TCP's own (RFC 9293 section 3.6, the graceful close):
 *
 * - a graceful [com.ditchoom.tcp.TcpConnection.close] after a write drops no byte: the peer reads everything written before it,
 *   and then the end ([End.PeerFinished]), whatever the platform queues in between;
 * - a side that ended its direction with `closeWrite` is read to that end by the peer, which answers only after it (the exchange a
 *   request/response protocol with a half-close makes), and the peer that was ended on still writes to it.
 *
 * and what its writes answer, the same on every engine: never an exception for something the network or a close did.
 *
 * - under a write that waits, the peer's reset is [End.PeerReset], and every later write fails too;
 * - after our own `close` or `abort` it is [End.WeClosed];
 * - a bound that passes while the write waits behind another, with none of it sent, is [DeadlinePassed], and the connection goes on.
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
            // close() waits for the peer's end, so it runs beside the peer's reading.
            val closing = async { pair.client.close(Duration.INFINITE) }
            val read = pair.accepted.readToEnd()
            assertEquals("last words", read.text)
            assertSame(End.PeerFinished, read.end)
            pair.accepted.close(Duration.INFINITE)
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
            assertSame(TcpConnectionLife.Open, pair.accepted.life(), "the peer ended its own direction only")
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

    @Test
    fun aPeersResetUnderAWriteIsItsAnswer() =
        runTcpContract(pairs) {
            for (shape in MessageShape.entries) {
                val pair = pairs.create()
                val writing =
                    async(start = CoroutineStart.UNDISPATCHED) { pair.client.writeMessage('a', longMessage, shape, Deadline.UntilClosed) }
                // A part of it came, and the rest waits for a reader that does not come.
                pair.accepted.read { skip() }.mustSucceed()
                pair.accepted.abort()
                val first = assertIs<End>(writing.await().failureOrFail(), "$shape")
                assertTrue(mayTellPeerResetAs(first), "$shape: the write ended with $first")
                assertIs<End>(pair.client.write { writeText("more") }.failureOrFail(), "$shape: a write after it")
                assertEquals<End>(first, assertIs<TcpConnectionLife.Ended>(pair.client.life(), "$shape").end, "$shape")
                pair.client.abort()
                assertEquals<End>(
                    first,
                    assertIs<TcpConnectionLife.Ended>(pair.client.life(), "$shape").end,
                    "$shape: the first cause stays",
                )
            }
        }

    /** How a write that met the peer's reset may be told, as [TcpByteLinkContract.mayTellPeerResetAs]. */
    protected open fun mayTellPeerResetAs(end: End): Boolean = end is End.PeerReset

    @Test
    fun aWriteAfterOurCloseAnswersThatWeClosed() = writesAfterOurEnd { client.close(Duration.INFINITE) }

    @Test
    fun aWriteAfterOurAbortAnswersThatWeClosed() = writesAfterOurEnd { client.abort() }

    private fun writesAfterOurEnd(end: suspend TcpPair.() -> Unit) =
        runTcpContract(pairs) {
            val pair = pairs.create()
            val hearing = async { pair.accepted.readToEnd() }
            assertSame(TcpConnectionLife.Open, pair.client.life())
            // A graceful end waits for the peer's own end, which this peer never gives: the wait runs apart, and ends with the peer's reset below.
            val ending = async(start = CoroutineStart.UNDISPATCHED) { pair.end() }
            assertIs<End.WeClosed>(assertIs<TcpConnectionLife.Ended>(pair.client.life()).end)
            for (shape in MessageShape.entries) {
                assertIs<End.WeClosed>(pair.client.writeMessage('a', SHORT_MESSAGE, shape).failureOrFail(), "$shape")
            }
            assertIs<End.WeClosed>(pair.client.write { writeText("built") }.failureOrFail())
            assertEquals("", hearing.await().text)
            pair.accepted.abort()
            ending.await()
        }

    @Test
    fun aWriteWhoseBoundPassedBehindAnotherSendsNothingAndTheConnectionGoesOn() =
        runTcpContract(pairs) {
            for (shape in MessageShape.entries) {
                val pair = pairs.create()
                val first =
                    async(start = CoroutineStart.UNDISPATCHED) { pair.client.writeMessage('a', longMessage, shape, Deadline.UntilClosed) }
                pair.accepted.read { skip() }.mustSucceed()
                // Nobody reads: the first write holds the place in line for as long as this one's bound runs.
                val late = pair.client.writeMessage('b', SHORT_MESSAGE, shape, Deadline.Within(20.milliseconds))
                assertIs<DeadlinePassed>(late.failureOrFail(), "$shape")
                val reading = async { pair.accepted.readLetters() }
                first.await().mustSucceed()
                pair.client.writeMessage('c', SHORT_MESSAGE, shape, Deadline.UntilClosed).mustSucceed()
                pair.client.closeWrite().mustSucceed()
                assertEquals(listOf('a', 'c'), reading.await(), "$shape")
            }
        }

    private companion object {
        val SHORT_MESSAGE = 32.KiB
    }
}
