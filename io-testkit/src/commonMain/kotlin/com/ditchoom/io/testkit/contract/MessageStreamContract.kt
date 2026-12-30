package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamCode
import com.ditchoom.io.message.asStream
import com.ditchoom.io.message.send
import com.ditchoom.io.queue
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * What `MessageChannel.asStream` does, whatever the carrier: the channel read and written as bytes.
 *
 * - the messages' bytes read end to end, in order, boundaries gone, then the peer's finish;
 * - a write goes out as messages none larger than the peer's maximum, whatever its size, and every byte arrives;
 * - `closeWrite` is the channel's: the peer reads the end after every byte;
 * - a queued message is delivered: `closeWrite` right after it ends the channel after its bytes, not before;
 * - `reset(code)` is the channel's: the peer's read ends `PeerReset(code)`;
 * - the engine says that our sending direction is over once, however it ended, so what the view keeps for it is given back.
 *
 * That the view copies nothing is each engine's own test (the memory fake's compares the buffers); a lossy channel has no such view.
 */
@OptIn(ExperimentalIoApi::class)
abstract class MessageStreamContract<K, C : StreamCode>(
    private val factory: ContractFactory<LimitedMessagePair<K, C>>,
) {
    @Test
    @JupiterTest
    fun theBytesOfSeveralMessagesReadAsOneStream() =
        runTest {
            val pair = factory.create()
            pair.left.send(pair.kind, text("ab"))
            pair.left.send(pair.kind, text(""))
            pair.left.send(pair.kind, text("cd"))
            pair.left.send(pair.kind, text("ef"))
            pair.left.closeWrite().mustSucceed()
            val read = pair.right.asStream(pair.kind).readToEnd()
            assertEquals("abcdef", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    @Test
    @JupiterTest
    fun aWriteLargerThanThePeersMaximumGoesOutAsMessagesNoLargerThanIt() =
        runTest {
            val pair = factory.create()
            val total = pair.limit * 2 + pair.limit / 2
            val body = "0123456789".repeat((total / 10 + 1).toInt()).substring(0, total.toInt())
            pair.left
                .asStream(pair.kind)
                .write { writeText(body) }
                .mustSucceed()
            pair.left.closeWrite().mustSucceed()
            val sizes = ArrayList<Int>()
            val all = StringBuilder()
            while (true) {
                val seen = pair.right.seeNext()
                val message = seen.fold({ it }, { failure -> assertSame(End.PeerFinished, failure).let { null } }) ?: break
                val size = message.pieces.sumOf { it.text.length }
                sizes += size
                all.append(message.pieces.joinToString("") { it.text })
            }
            assertEquals(body, all.toString())
            assertEquals(true, sizes.all { it <= pair.limit }, "message sizes $sizes, maximum ${pair.limit}")
        }

    @Test
    @JupiterTest
    fun closeWriteFinishesTheChannelAfterEveryByte() =
        runTest {
            val pair = factory.create()
            val stream = pair.left.asStream(pair.kind)
            stream.write { writeText("bye") }.mustSucceed()
            stream.closeWrite().mustSucceed()
            val read = pair.right.asStream(pair.kind).readToEnd()
            assertEquals("bye", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    /** The view is a [com.ditchoom.io.ByteOut] and a [com.ditchoom.io.ByteIn] as any other, though it cuts what it is lent into messages. */
    @Test
    @JupiterTest
    fun everyByteThatIsLentOrCopiedGoesOnceAndMovesItsBuffer() =
        runTest {
            for (row in listOf<suspend ByteOutContract.() -> String>(
                { everyWriteLeavesItsBufferAtItsLimit() },
                { everyCopyMovesEachByteOnce() },
            )) {
                val pair = factory.create()
                val stream = pair.left.asStream(pair.kind)
                val reading = async { pair.right.asStream(pair.kind).readToEnd() }
                val sent = ByteOutContract(stream).row()
                stream.closeWrite().mustSucceed()
                ByteOutContract(stream).aWriteThatIsRefusedLeavesItsBufferAsItWas()
                assertEquals(sent, reading.await().text)
            }
        }

    @Test
    @JupiterTest
    fun whatAReadLeavesIsTheNextReads() =
        runTest {
            val pair = factory.create()
            val text = marked(MANY_READS, from = 0)
            val reading = async { ByteInContract(pair.right.asStream(pair.kind)).whatABlockLeavesIsTheNextReads(text) }
            pair.left
                .asStream(pair.kind)
                .write { writeText(text) }
                .mustSucceed()
            pair.left.closeWrite().mustSucceed()
            reading.await()
        }

    /** `queue` returns once the message is in our queue, not sent: the end that follows must leave after them. */
    @Test
    @JupiterTest
    fun aQueuedMessageIsDeliveredBeforeTheFinishThatFollowsIt() =
        runTest {
            val pair = factory.create()
            val stream = pair.left.asStream(pair.kind)
            stream.queue("bye", ThreeLetters).mustSucceed()
            stream.closeWrite().mustSucceed()
            val read = pair.right.asStream(pair.kind).readToEnd()
            assertEquals("bye", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    private object ThreeLetters : Codec<String> {
        override val wireSize: WireSize = WireSize.exact(3.bytes)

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
        ): String = buffer.readText(3)
    }

    @Test
    @JupiterTest
    fun resetOnTheStreamResetsTheChannelWithTheCode() =
        runTest {
            val pair = factory.create()
            val code = pair.code(9)
            val reading = async { pair.right.asStream(pair.kind).readToEnd() }
            yield()
            pair.left.asStream(pair.kind).reset(code)
            val read = reading.await()
            val reset = assertIs<End.PeerReset>(read.end)
            assertEquals(code.end, reset.code)
        }

    @OptIn(InternalIoApi::class)
    @Test
    @JupiterTest
    fun theSendingDirectionSaysItIsOverOnceHoweverItEnds() =
        runTest {
            val ends =
                listOf<Pair<String, suspend (LimitedMessagePair<K, C>) -> Unit>>(
                    "finished" to { it.left.closeWrite().mustSucceed() },
                    "reset by us" to { it.left.reset(it.code(9)) },
                    "reset by the peer" to {
                        it.right.reset(it.code(9))
                        // The end reaches us as our read does.
                        it.left.asStream(it.kind).readToEnd()
                    },
                )
            for ((how, end) in ends) {
                val pair = factory.create()
                var told = 0
                val over = pair.left.scopedMessageSends.over
                over.whenOver { told++ }
                assertEquals(0, told, how)
                end(pair)
                assertEquals(1, told, how)
                pair.left.reset(pair.code(9))
                assertEquals(1, told, "$how, then reset")
                over.whenOver { told++ }
                assertEquals(2, told, "$how: who asks later is told at once")
            }
        }

    private companion object {
        const val MANY_READS = 10_000
    }
}
