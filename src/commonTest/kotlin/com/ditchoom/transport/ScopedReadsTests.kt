package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readString
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.ReadInProgress
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The read verbs over chunks handed out by hand, so every interleaving is forced: a block is held open, or a wait is left
 * waiting, while the other side acts.
 */
@OptIn(InternalSocketApi::class)
class ScopedReadsTests {
    private val chunks = ScriptedChunks()
    private val link = ScriptedIn(chunks)

    private fun <R> Outcome<R>.value(): R = fold({ it }, { error("failed: $it") })

    private fun Outcome<*>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    private fun everyChunkWentBackOnce() = assertEquals(chunks.given.toList(), chunks.back.toList())

    @Test
    fun theBlockReadsWhatArrivedAndItsBufferGoesBack() =
        runTest {
            chunks.send("hello")
            assertEquals("hello", link.read { readString() }.value())
            everyChunkWentBackOnce()
        }

    @Test
    fun aBlockThatRetainsKeepsTheLinksOwnBufferUntilItClosesThem() =
        runTest {
            chunks.send("hello")
            val kept = link.read { retain() }.value()
            assertTrue(chunks.back.isEmpty(), "kept, not given back at the end of the block")
            var runs = 0
            kept.forEachRun {
                assertSame(chunks.given[0], it, "the link's own buffer, handed over: no copy")
                assertEquals("hello", it.readString(it.remaining()))
                runs++
            }
            assertEquals(1, runs)
            kept.close()
            everyChunkWentBackOnce()
            kept.close()
            everyChunkWentBackOnce()
        }

    @Test
    fun retainedBytesAreMovedPastAndTheNextReadWaitsForMore() =
        runTest {
            chunks.send("abc")
            assertEquals('a'.code.toByte(), link.read { readByte() }.value())
            val kept = link.read { retain() }.value()
            assertEquals(2L, kept.size.inWholeBytes, "the unread bytes only")
            chunks.send("d")
            assertEquals("d", link.read { readString(1) }.value())
            kept.close()
            // The kept chunk goes back when it is closed, after the later one: each once, in the order they were let go.
            assertEquals(2, chunks.back.size)
            assertTrue(chunks.given.all { g -> chunks.back.count { it === g } == 1 })
        }

    @Test
    fun lentBytesUsedAfterTheirBlockThrow() =
        runTest {
            chunks.send("abc")
            var escaped: Lent? = null
            link
                .read {
                    escaped = this
                    skip()
                }.value()
            assertFailsWith<LentAfterScope> { escaped!!.remaining }
            assertFailsWith<LentAfterScope> { escaped!!.retain() }
            everyChunkWentBackOnce()
        }

    @Test
    fun whatABlockLeavesIsTheNextReadsInTheSameBufferAndWhatItSkipsIsGone() =
        runTest {
            chunks.send("abcdef")
            assertEquals('a'.code.toByte(), link.read { readByte() }.value())
            assertTrue(chunks.back.isEmpty(), "the kept bytes were copied")
            link.read { skip(2) }.value()
            assertEquals("d", link.read { readString(1) }.value())
            assertEquals(1, chunks.given.size)
            link.read { skip() }.value()
            everyChunkWentBackOnce()
        }

    @Test
    fun aReadWaitsForAsManyBytesAsItAsksInOnePiece() =
        runTest {
            val read = async { link.read(atLeast = 5) { readString(5) } }
            for (part in listOf("ab", "c", "defg")) {
                delay(1)
                chunks.send(part)
            }
            assertEquals("abcde", read.await().value())
            assertEquals("fg", link.read { readString() }.value())
        }

    @Test
    fun lentBytesUsedAfterTheBlockAreRefused() =
        runTest {
            chunks.send("abc")
            var kept = Lent(0)
            link
                .read {
                    kept = this
                    skip()
                }.value()
            assertFailsWith<LentAfterScope> { kept.readByte() }
            assertFailsWith<LentAfterScope> { kept.remaining }
            assertFailsWith<LentAfterScope> { kept.copy() }
            assertEquals("Lent(over)", kept.toString())
        }

    @Test
    fun lentBytesUsedDuringALaterReadAreRefusedThoughItsSlotIsTheSame() =
        runTest {
            chunks.send("abc")
            chunks.send("def")
            var kept = Lent(0)
            link
                .read {
                    kept = this
                    skip()
                }.value()
            link
                .read {
                    assertFailsWith<LentAfterScope> { kept.readByte() }
                    assertEquals("def", readString())
                }.value()
        }

    @Test
    fun aDecodedViewUsedAfterItsBlockOrDuringALaterOneIsRefused() =
        runTest {
            chunks.send(framed("one") + framed("two"))
            val kept = mutableListOf<ReadBuffer>()
            link
                .read(ViewCodec) { view: ReadBuffer ->
                    kept += view
                    kept += view.slice()
                }.value()
            for (view in kept) assertFailsWith<LentAfterScope> { view.get(0) }
            link
                .read(ViewCodec) { view: ReadBuffer ->
                    for (old in kept) assertFailsWith<LentAfterScope> { old.get(0) }
                    assertEquals(5, view.remaining())
                }.value()
        }

    @Test
    fun aReadDuringAnothersBlockIsRefusedAndTheBlockGoesOn() =
        runTest {
            chunks.send("abc")
            chunks.send("def")
            val inBlock = CompletableDeferred<Unit>()
            val letGo = CompletableDeferred<Unit>()
            val first =
                async {
                    link.read {
                        inBlock.complete(Unit)
                        letGo.await()
                        readString()
                    }
                }
            inBlock.await()
            assertFailsWith<ReadInProgress> { link.read { } }
            assertFailsWith<ReadInProgress> { link.read(TextCodec) { _: String -> } }
            assertFailsWith<ReadInProgress> { link.scopedReads.owned { Outcome.failed(End.PeerFinished) } }
            letGo.complete(Unit)
            assertEquals("abc", first.await().value())
            assertEquals("def", link.read { readString() }.value())
        }

    @Test
    fun aReadInsideAnothersOwnBlockIsRefused() =
        runTest {
            chunks.send("abc")
            link.read { assertFailsWith<ReadInProgress> { link.read { } } }.value()
        }

    @Test
    fun aReadDuringAnothersWaitIsRefusedAndTheWaitGoesOn() =
        runTest {
            val first = async(start = CoroutineStart.UNDISPATCHED) { link.read { readString() } }
            assertFailsWith<ReadInProgress> { link.read { } }
            chunks.send("abc")
            assertEquals("abc", first.await().value())
        }

    @Test
    fun aBlockCancelledBeforeItReadsLeavesItsBytesToTheNextReadAtOnce() =
        runTest {
            chunks.send("abc")
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { link.read { awaitCancellation() } }
            reader.cancel()
            reader.join()
            assertEquals("abc", link.read { readString() }.value())
            everyChunkWentBackOnce()
        }

    @Test
    fun aWaitCancelledJustAsItsBytesComeLosesNone() =
        runTest {
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { link.read { error("cancelled") } }
            chunks.send("abc")
            reader.cancel()
            reader.join()
            assertEquals("abc", link.read { readString() }.value())
            everyChunkWentBackOnce()
        }

    @Test
    fun aWaitThatIsCancelledLosesNoByteAndTheNextReadReads() =
        runTest {
            chunks.send("ab")
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { link.read(atLeast = 3) { } }
            reader.cancel()
            reader.join()
            chunks.send("c")
            assertEquals("abc", link.read(atLeast = 3) { readString() }.value())
        }

    @Test
    fun aBlockThatThrowsLeavesWhatItDidNotReadToTheNextReadAtOnce() =
        runTest {
            chunks.send("abc")
            assertFailsWith<RefusedText> { link.read { throw RefusedText() } }
            assertFailsWith<RefusedText> {
                link.read {
                    readByte()
                    throw RefusedText()
                }
            }
            assertEquals("bc", link.read { readString() }.value())
            everyChunkWentBackOnce()
        }

    @Test
    fun theDeadlineBoundsTheWaitAndNotTheBlock() =
        runTest {
            chunks.send("abc")
            val bounded = Deadline.Within(1.seconds)
            val read =
                link.read(bounded) {
                    delay(5.seconds)
                    readString()
                }
            assertEquals("abc", read.value())
        }

    @Test
    fun aDeadlineThatPassesKeepsWhatArrivedAndTheLinkReadsOn() =
        runTest {
            chunks.send("ab")
            val bounded = Deadline.Within(1.seconds)
            assertIs<DeadlinePassed>(link.read(atLeast = 3, policy = bounded) { }.failure())
            chunks.send("c")
            assertEquals("abc", link.read(atLeast = 3, policy = bounded) { readString() }.value())
        }

    @Test
    fun aCloseWhileTheBlockRunsLeavesItsBytesAndTakesThemBackAfter() =
        runTest {
            chunks.send("abc")
            link
                .read {
                    link.scopedReads.close()
                    assertTrue(chunks.back.isEmpty(), "the buffer went back under the block")
                    assertEquals("a", readString(1))
                }.value()
            everyChunkWentBackOnce()
            assertSame<Any>(LinkFailures.weClosed, link.read { }.failure())
        }

    @Test
    fun aCloseTakesKeptBytesBackOnce() =
        runTest {
            chunks.send("abc")
            link.read { readByte() }.value()
            link.scopedReads.close()
            link.scopedReads.close()
            everyChunkWentBackOnce()
            assertSame<Any>(LinkFailures.weClosed, link.read { }.failure())
        }

    @Test
    fun theOwnedReadAnswersKeptBytesFirst() =
        runTest {
            chunks.send("abc")
            link.read { readByte() }.value()
            val kept = assertIs<ReadBuffer>(link.scopedReads.owned { Outcome.failed(End.PeerFinished) }.bufferOrNull())
            assertEquals("bc", kept.readString(2))
            assertTrue(link.scopedReads.owned { Outcome.failed(End.PeerFinished) }.isPeerFinished())
        }

    @Test
    fun theLoopAnswersTheEndAndEveryReadAfterItTheSame() =
        runTest {
            chunks.send("ab")
            chunks.send("cd")
            chunks.end(End.PeerFinished)
            val got = BufferFactory.Default.allocate(8.bytes)
            assertEquals(End.PeerFinished, link.readEach { readInto(got) })
            got.resetForRead()
            assertEquals("abcd", got.readString(4))
            assertEquals(End.PeerFinished, link.read { }.failure())
        }

    @Test
    fun theLoopsIdleBoundEndsItAndTheLinkStaysOpen() =
        runTest {
            val idle = Deadline.Within(1.seconds)
            assertSame<Any>(LinkFailures.idle, link.readEach(idle) { })
            assertSame<Any>(LinkFailures.idle, link.readEach(TextCodec, policy = idle) { _: String -> })
            chunks.send("abc")
            assertEquals("abc", link.read { readString() }.value())
        }

    @Test
    fun aLoopGivenNoBoundOutwaitsTheLinksReadPolicyAndAOneOffReadDoesNot() =
        runTest {
            val bounded = ScriptedIn(chunks, Deadline.Within(1.seconds))
            assertIs<DeadlinePassed>(bounded.read { }.failure())
            assertIs<DeadlinePassed>(bounded.read(TextCodec) { _: String -> }.failure())
            val got = mutableListOf<String>()
            val loop = async { bounded.readEach { got += readString() } }
            delay(60.seconds)
            chunks.send("abc")
            delay(60.seconds)
            chunks.end(End.PeerFinished)
            assertEquals(End.PeerFinished, loop.await())
            assertEquals(listOf("abc"), got)
            val messages = ScriptedIn(readPolicy = Deadline.Within(1.seconds))
            val receiving = async { messages.readEach(TextCodec) { text: String -> got += text } }
            delay(60.seconds)
            messages.chunks.send(framed("late"))
            messages.chunks.end(End.PeerFinished)
            assertEquals<Any>(End.PeerFinished, receiving.await())
            assertEquals(listOf("abc", "late"), got)
        }

    @Test
    fun aResetIsThePeersWithNoCode() =
        runTest {
            chunks.end(LinkFailures.peerReset)
            assertSame<Any>(LinkFailures.peerReset, link.read { }.failure())
        }
}
