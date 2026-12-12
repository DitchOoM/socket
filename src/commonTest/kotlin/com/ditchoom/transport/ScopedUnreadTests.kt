package com.ditchoom.transport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.readString
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.receive
import com.ditchoom.io.send
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Bytes a read's block leaves: who gets them, when, and what becomes of them when the link ends, or nobody ever reads them. */
@OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)
internal abstract class ScopedUnreadTests(
    private val rig: LinkRig,
) {
    private val link = rig.link
    private val seen = mutableListOf<String>()

    private fun <R> Outcome<R>.value(): R = fold({ it }, { error("failed: $it") })

    private fun Outcome<*>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    private fun Lent.peeked(): String = (0 until remaining).map { this[it].toInt().toChar() }.joinToString("")

    @Test
    fun aBlockThatUsedNothingRunsAgainOnlyOnceMoreArrived() =
        runTest {
            rig.send("ab")
            val loop =
                async {
                    link.readEach {
                        seen += it.peeked()
                        check(seen.size < 100) { "spinning" }
                        if (it.remaining >= 4) it.skip()
                    }
                }
            runCurrent()
            assertEquals(listOf("ab"), seen)
            delay(60.seconds)
            assertEquals(listOf("ab"), seen)
            rig.send("c")
            runCurrent()
            assertEquals(listOf("ab", "abc"), seen)
            rig.send("d")
            runCurrent()
            rig.end(End.PeerFinished)
            assertEquals(End.PeerFinished, loop.await())
            assertEquals(listOf("ab", "abc", "abcd"), seen)
        }

    @Test
    fun aBlockLeftByAReturnOfItsCallerUsedNothingToo() =
        runTest {
            suspend fun glance() {
                link.read {
                    seen += it.peeked()
                    return
                }
            }
            rig.send("ab")
            glance()
            val again = launch { glance() }
            runCurrent()
            assertTrue(again.isActive, "run again on the same bytes")
            rig.send("c")
            again.join()
            assertEquals(listOf("ab", "abc"), seen)
        }

    @Test
    fun aBlockThatUsedSomeRunsOnTheRestAtOnce() =
        runTest {
            rig.send("abc")
            repeat(3) { seen += link.read { it.readString(1) }.value() }
            assertEquals(listOf("a", "b", "c"), seen)
        }

    @Test
    fun aDeadlineDuringTheWaitForMoreLeavesTheBytesAndTheWait() =
        runTest {
            val bounded = Deadline.Within(1.seconds)
            rig.send("ab")
            link.read { }.value()
            repeat(2) { assertIs<DeadlinePassed>(link.read(bounded) { error("run on ${it.peeked()}") }.failure()) }
            rig.send("c")
            assertEquals("abc", link.read(bounded) { it.readString() }.value())
        }

    @Test
    fun aCancelDuringTheWaitForMoreLeavesTheBytes() =
        runTest {
            rig.send("ab")
            link.read { }.value()
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { link.read { error("run on ${it.peeked()}") } }
            waiting.cancel()
            waiting.join()
            rig.send("c")
            assertEquals("abc", link.read { it.readString() }.value())
        }

    @Test
    fun aCloseDuringTheWaitForMoreEndsItAndGivesTheBytesBack() =
        runTest {
            rig.send("ab")
            link.read { }.value()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { link.read { error("run on ${it.peeked()}") }.failure() }
            link.scopedReads.close()
            rig.noChunkWentBack("the bytes went back under the read that has them")
            // What every link's read does when this side closes it.
            rig.fail(SocketClosedException.General("closed"))
            assertSame<Any>(LinkFailures.weClosed, waiting.await())
            rig.everyChunkWentBack()
        }

    @Test
    fun theEndGivesBytesABlockLeftOneLastRunAndThenAnswers() =
        runTest {
            rig.send("ab")
            val loop = async { link.readEach { seen += it.peeked() } }
            runCurrent()
            rig.end(End.PeerFinished)
            assertEquals(End.PeerFinished, loop.await())
            assertEquals(listOf("ab", "ab"), seen)
            assertEquals(End.PeerFinished, link.read { error("run a third time") }.failure())
            // Not lost: the other verbs still have them.
            val owned = assertIs<ReadBuffer>(rig.reads.owned { Outcome.failed(End.PeerFinished) }.bufferOrNull())
            assertEquals("ab", owned.readString(2))
            assertTrue(rig.reads.owned { Outcome.failed(End.PeerFinished) }.isPeerFinished())
        }

    @Test
    fun theLastRunIsForEachBlockThatUsesSome() =
        runTest {
            rig.send("abc")
            link.read { }.value()
            rig.end(End.PeerFinished)
            assertEquals(End.PeerFinished, link.readEach { seen += it.readString(1) })
            assertEquals(listOf("a", "b", "c"), seen)
            rig.everyChunkWentBack()
        }

    @Test
    fun aResetGivesTheLastRunToo() =
        runTest {
            rig.send("ab")
            link.read { }.value()
            rig.end(LinkFailures.peerReset)
            assertEquals("ab", link.read { it.readString() }.value())
            assertSame<Any>(LinkFailures.peerReset, link.read { }.failure())
        }

    @Test
    fun theEndNeverRunsABlockOnFewerBytesThanItAskedFor() =
        runTest {
            rig.send("ab")
            rig.end(End.PeerFinished)
            assertEquals(End.PeerFinished, link.read(atLeast = 4) { error("run on ${it.peeked()}") }.failure())
            assertEquals("ab", link.read { it.readString() }.value())
            assertEquals(End.PeerFinished, link.read { }.failure())
        }

    @Test
    fun aReceiveTakesTheMessagesABlockLeft() =
        runTest {
            rig.send(framed("one") + framed("two"))
            link.read { }.value()
            assertEquals("one", link.receive(TextCodec) { text: String -> text }.value())
            link.read { assertEquals(5, it.remaining) }.value()
            assertEquals("two", link.receive(TextCodec) { text: String -> text }.value())
        }

    @Test
    fun theOwnedReadTakesWhatABlockLeftAtOnce() =
        runTest {
            rig.send("ab")
            link.read { }.value()
            val owned = assertIs<ReadBuffer>(rig.reads.owned { Outcome.failed(End.PeerFinished) }.bufferOrNull())
            assertEquals("ab", owned.readString(2))
            rig.send("c")
            assertEquals("c", link.read { it.readString() }.value())
        }

    @Test
    fun bytesNobodyUsesAreHeldToABoundAndThenReadsEnd() =
        runTest {
            val chunk = "x".repeat(CHUNK)
            var most = 0
            repeat(DEFAULT_MAX_FRAME_BYTES.toIntClamped() / CHUNK + 4) { rig.send(chunk) }
            val end =
                assertIs<End.Overrun>(
                    link.readEach {
                        check(it.remaining > most) { "spinning" }
                        most = it.remaining
                    },
                )
            assertEquals(Limit.HeldBytes, end.which)
            assertTrue(most in end.bound until end.bound + CHUNK, "held $most of ${end.bound}")
            rig.everyChunkWentBack()
            assertSame<Any>(end, link.read { it.skip() }.failure())
        }

    @Test
    fun copyingBytesUsesThem() =
        runTest {
            rig.send("ab")
            val own = link.read { it.copy() }.value()
            assertEquals("ab", own.readString(2))
            rig.someChunkWentBack()
        }

    private companion object {
        const val CHUNK = 256 * 1024
    }
}

@OptIn(InternalSocketApi::class)
internal class ScopedUnreadOverScriptedChunksTests : ScopedUnreadTests(ScriptedRig())

@OptIn(InternalSocketApi::class)
internal class ScopedUnreadOverMemoryLinkTests : ScopedUnreadTests(MemoryRig())
