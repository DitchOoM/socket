package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What every [com.ditchoom.io.BidiStream] does, whatever carrier it is: TCP, a QUIC stream, an HTTP/2 stream. It needs
 * nothing a plain stream lacks: no reset, no stop. Each engine subclasses it once with its own [factory].
 *
 * - [com.ditchoom.io.SendStream.closeWrite] is a FIN: the peer reads every byte before it and then `PeerFinished`;
 * - the side that closed its write keeps reading, and the peer keeps writing;
 * - a codec write is a write: the FIN that follows it as the very last act leaves after its bytes, never before;
 * - our writes after it fail `WeFinished`, and closing twice is harmless;
 * - the two directions end independently, and bytes arrive in the order they were written;
 * - the caller's buffer is borrowed: its cursor moves past what was sent and it is still the caller's.
 *
 * Runs under JUnit 4 and JUnit 5 alike, as the other contract kits.
 */
abstract class BidiStreamContract(
    private val factory: ContractFactory<BidiPair>,
) {
    @Test
    @JupiterTest
    fun closeWriteLetsThePeerReadEverythingThenFinish() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.write { writeText("one ") }.mustSucceed()
            pair.left.write { writeText("two") }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            val read = pair.right.readToEnd()
            assertEquals("one two", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    @Test
    @JupiterTest
    fun aCodecWriteIsDeliveredBeforeTheFinThatFollowsIt() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.write("one ", FourLetters).mustSucceed()
            pair.left.write("two!", FourLetters).mustSucceed()
            pair.left.closeWrite().mustSucceed()
            val read = pair.right.readToEnd()
            assertEquals("one two!", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    private object FourLetters : Codec<String> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: String,
            context: EncodeContext,
        ) {
            buffer.writeText(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): String = buffer.readText(4)
    }

    @Test
    @JupiterTest
    fun theSideThatClosedItsWriteKeepsReading() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.write { writeText("ping") }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            assertEquals("ping", pair.right.readToEnd().text)
            pair.right.write { writeText("pong") }.mustSucceed()
            pair.right.closeWrite().mustSucceed()
            val read = pair.left.readToEnd()
            assertEquals("pong", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    @Test
    @JupiterTest
    fun theSideThatWasClosedOnKeepsWriting() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.closeWrite().mustSucceed()
            assertSame(End.PeerFinished, pair.right.readToEnd().end)
            pair.right.write { writeText("still here") }.mustSucceed()
            pair.right.closeWrite().mustSucceed()
            assertEquals("still here", pair.left.readToEnd().text)
        }

    @Test
    @JupiterTest
    fun writesAfterCloseWriteFailWeFinished() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.closeWrite().mustSucceed()
            val failure = pair.left.write { writeText("late") }.failureOrFail()
            assertSame(End.WeFinished, failure)
        }

    @Test
    @JupiterTest
    fun closeWriteTwiceIsHarmless() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.write { writeText("x") }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            pair.left.closeWrite().mustSucceed()
            val read = pair.right.readToEnd()
            assertEquals("x", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    @Test
    @JupiterTest
    fun afterTheEndEveryReadSaysSoAgain() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.closeWrite().mustSucceed()
            assertSame(End.PeerFinished, pair.right.readToEnd().end)
            val again = pair.right.read { readString() }.failureOrFail()
            assertSame(End.PeerFinished, again)
        }

    @Test
    @JupiterTest
    fun theCallersBufferIsBorrowedNotFreed() =
        runContractTest(factory) {
            val pair = factory.create()
            val buffer = BufferFactory.Default.allocate(5.bytes)
            buffer.writeText("hello")
            buffer.resetForRead()
            pair.left.write(buffer).mustSucceed()
            assertEquals(0, buffer.remaining(), "the cursor moved past what was sent")
            buffer.position(0)
            assertTrue(buffer.hasRemaining(), "the buffer is still the caller's to read")
            pair.left.closeWrite().mustSucceed()
            assertEquals("hello", pair.right.readToEnd().text)
        }
}
