package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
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
import com.ditchoom.io.flush
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
 * - a `write` and a `flush` that answer success have handed over what was queued before them, in order, and the FIN that follows a queued message as
 *   the very last act leaves after its bytes, never before;
 * - after our own finish a queued message is refused, at once or by the flush after it, and a write of a value at once;
 * - our writes after it fail `WeFinished`, and closing twice is harmless;
 * - the two directions end independently, and bytes arrive in the order they were written;
 * - a clean end follows whole messages only, whichever coroutine wrote them, and whether their writes returned, were cancelled or ran out of
 *   time, or its carrier was closed under them ([WholeMessages]);
 * - the caller's buffer is borrowed: its cursor moves past what was sent and it is still the caller's; every byte that is lent, copied or
 *   passed on goes once ([ByteOutContract]);
 * - what a read leaves is the next one's ([ByteInContract]).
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
    fun aQueuedMessageIsDeliveredBeforeTheFinThatFollowsIt() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.queue("one ", FourLetters).mustSucceed()
            pair.left.queue("two!", FourLetters).mustSucceed()
            pair.left.closeWrite().mustSucceed()
            val read = pair.right.readToEnd()
            assertEquals("one two!", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    /** The peer reads it all while our direction stays open: nothing of it waits for a finish. */
    @Test
    @JupiterTest
    fun aWriteAndAFlushHandOverWhatWasQueuedBeforeThemInOrder() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.queue("one ", FourLetters).mustSucceed()
            pair.left.queue("two ", FourLetters).mustSucceed()
            pair.left.write("tri ", FourLetters).mustSucceed()
            assertEquals("one two tri ", pair.right.read(atLeast = 12) { readString() }.fold({ it }, { "$it" }))
            pair.left.queue("four", FourLetters).mustSucceed()
            pair.left.write { writeText("five") }.mustSucceed()
            assertEquals("fourfive", pair.right.read(atLeast = 8) { readString() }.fold({ it }, { "$it" }))
            pair.left.queue("six ", FourLetters).mustSucceed()
            pair.left.flush().mustSucceed()
            assertEquals("six ", pair.right.read(atLeast = 4) { readString() }.fold({ it }, { "$it" }))
            pair.left.closeWrite().mustSucceed()
            assertSame(End.PeerFinished, pair.right.readToEnd().end)
        }

    /** A queue may take the message and leave the answer to the flush; no write may. */
    @Test
    @JupiterTest
    fun aValueAfterCloseWriteFailsWeFinished() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.closeWrite().mustSucceed()
            assertSame(End.WeFinished, pair.left.write("late", FourLetters).failureOrFail())
            val refused = pair.left.queue("late", FourLetters).fold({ pair.left.flush().failureOrFail() }, { it })
            assertSame(End.WeFinished, refused)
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

    @Test
    @JupiterTest
    fun everyWriteLeavesItsBufferAtItsLimit() = arrives { everyWriteLeavesItsBufferAtItsLimit() }

    @Test
    @JupiterTest
    fun everyCopyMovesEachByteOnce() = arrives { everyCopyMovesEachByteOnce() }

    /** What [send] says it sent is what the peer reads. */
    private fun arrives(send: suspend ByteOutContract.() -> String) =
        runContractTest(factory) {
            val pair = factory.create()
            val reading = async { pair.right.readToEnd() }
            val sent = ByteOutContract(pair.left).send()
            pair.left.closeWrite().mustSucceed()
            val read = reading.await()
            assertEquals(sent.length, read.text.length, "bytes that arrived")
            assertEquals(sent, read.text)
        }

    @Test
    @JupiterTest
    fun aWriteThatIsRefusedLeavesItsBufferAsItWas() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.closeWrite().mustSucceed()
            ByteOutContract(pair.left).aWriteThatIsRefusedLeavesItsBufferAsItWas()
        }

    @Test
    @JupiterTest
    fun whatIsPutIntoABufferOnceItsWriteReturnedNeverGoesOut() =
        runContractTest(factory) {
            for (how in GivesUp.entries) {
                val pair = factory.create()
                ByteOutContract(pair.left).everyBufferIsItsOwnersOnceItsWriteReturned(how)
                val ending = launch { pair.left.closeWrite().fold({ }, { }) }
                var strange = 0
                pair.right.readEach { strange += ByteOutContract.strangeBytesOf(this) }.let { }
                ending.join()
                assertEquals(0, strange, "$how: bytes the peer read that were put into the buffer after its write had returned")
            }
        }

    @Test
    @JupiterTest
    fun whatAReadLeavesIsTheNextReads() =
        runContractTest(factory) {
            val pair = factory.create()
            val text = marked(MANY_READS, from = 0)
            val reading = async { ByteInContract(pair.right).whatABlockLeavesIsTheNextReads(text) }
            for (piece in text.chunked(PIECE)) pair.left.write { writeText(piece) }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            reading.await()
        }

    /** How many bytes one write of the whole-message cases has: more than the carrier holds with no reader, so that write waits part way. */
    protected open val longMessage: ByteCount get() = LONG_MESSAGE

    @Test
    @JupiterTest
    fun aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() = wholeMessage { theFinishWaitsForTheWriteBeforeIt(it) }

    @Test
    @JupiterTest
    fun aFinishAfterACancelledWriteNeverEndsAPartOfAMessage() = wholeMessage { noFinishAfterAPart(it) }

    @Test
    @JupiterTest
    fun aFinishCancelledTogetherWithTheWriteBeforeItNeverEndsAPartOfAMessage() = wholeMessage { noFinishAfterAPartWhenBothAreCancelled(it) }

    @Test
    @JupiterTest
    fun aFinishAfterAWriteWhoseBoundPassedNeverEndsAPartOfAMessage() = wholeMessage { noFinishAfterAPassedBound(it) }

    @Test
    @JupiterTest
    fun aWriteWhoseBoundHadPassedAtTheCallLeavesNoPartBeforeTheNextOneOrTheFinish() =
        wholeMessage { nothingFollowsAPartWhenTheBoundHadPassedAtTheCall(it) }

    @Test
    @JupiterTest
    fun twoLongWritesDoNotMixAndTheFinishComesAfterBoth() = wholeMessage { twoWritesStayWhole(it) }

    @Test
    @JupiterTest
    fun aWriteAfterACancelledOneNeverFollowsAPartOfIt() = wholeMessage { noWriteAfterAPart(it) }

    @Test
    @JupiterTest
    fun aFinishCancelledWhileItWaitsLeavesTheWriteAlone() = wholeMessage { aCancelledFinishLeavesTheWriteAlone(it) }

    @Test
    @JupiterTest
    fun aCloseUnderAWriteNeverEndsAPartOfAMessage() = wholeMessage { noCleanEndAfterAPartWhenClosedUnderAWrite(it, leftClose.gracefully) }

    @Test
    @JupiterTest
    fun aCloseAfterACancelledWriteNeverEndsAPartOfAMessage() =
        wholeMessage { noCleanEndAfterAPartWhenClosedAfterACancel(it, leftClose.gracefully) }

    @Test
    @JupiterTest
    fun anEndAtOnceUnderAWriteNeverEndsAPartOfAMessage() = wholeMessage { noCleanEndAfterAPartWhenClosedUnderAWrite(it, leftClose.atOnce) }

    @Test
    @JupiterTest
    fun anEndAtOnceAfterACancelledWriteNeverEndsAPartOfAMessage() =
        wholeMessage { noCleanEndAfterAPartWhenClosedAfterACancel(it, leftClose.atOnce) }

    /** The caller's code that builds a message runs before the message has its place in line: it may write, and never waits for itself. */
    @Test
    @JupiterTest
    fun aWriteMadeWhileAnotherIsBuiltDoesNotWaitForIt() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left
                .write {
                    pair.left.write { writeText("inner") }.mustSucceed()
                    writeText("outer")
                }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            assertEquals("innerouter", pair.right.readToEnd().text)
        }

    /** Each case with a message handed over in every [MessageShape]. */
    private inline fun wholeMessage(crossinline case: suspend WholeMessages.(MessageShape) -> Unit) =
        runContractTest(factory) {
            for (shape in MessageShape.entries) {
                val pair = factory.create()
                coroutineScope {
                    WholeMessages(
                        this,
                        pair.left,
                        pair.right,
                        longMessage,
                        pair.leftClose,
                    ) { pair.right.write { writeByte(1) }.fold({ }, { }) }.case(shape)
                }
            }
        }

    private companion object {
        const val MANY_READS = 30_000
        const val PIECE = 4_321
    }
}
