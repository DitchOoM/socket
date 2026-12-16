package com.ditchoom.transport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.DecodeRejected
import com.ditchoom.io.DecoderFindsNoFrames
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.isPeerReset
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [receive] over chunks handed out by hand: frames across them, several in one, and the ways one never comes. */
@OptIn(InternalSocketApi::class)
internal abstract class ScopedReceiveTests(
    private val rig: LinkRig,
) {
    private val link = rig.link

    @AfterTest
    fun theLinkIsClosedAndTheSharedPoolsIdleRunsGoBack() {
        rig.close()
        releaseIdlePoolRuns()
    }

    private fun <R> Outcome<R>.value(): R = fold({ it }, { error("failed: $it") })

    private fun Outcome<*>.failure(): Failure = fold({ error("got $it") }, { it })

    @Test
    fun framesAcrossAndWithinChunksComeOneAtATime() =
        runTest {
            val wire = framed("one") + framed("") + framed("three") + framed("x".repeat(5000))
            val got = async { List(4) { link.read(TextCodec) { text: String -> text }.value() } }
            for (part in wire.chunked(7)) {
                rig.send(part)
                delay(1)
            }
            assertEquals(listOf("one", "", "three", "x".repeat(5000)), got.await())
            rig.send(framed("a") + framed("b") + framed("c"))
            rig.end(End.PeerFinished)
            val rest = mutableListOf<String>()
            assertEquals<Any>(End.PeerFinished, link.readEach(TextCodec) { text: String -> rest += text })
            assertEquals(listOf("a", "b", "c"), rest)
            rig.everyChunkWentBack("every chunk went back")
        }

    @Test
    fun bytesAFrameLeftInSeveralReadsAreTheNextReadsInOnePiece() =
        runTest {
            // The frame is partial across three reads, held as runs: a receive cancelled there leaves them for a raw read, joined.
            val wire = framed("hello")
            val receiving = launch(start = CoroutineStart.UNDISPATCHED) { link.read(TextCodec) { _: String -> error("received") } }
            for (part in listOf(wire.substring(0, 2), wire.substring(2, 4), wire.substring(4, 6))) {
                rig.send(part)
                delay(1)
            }
            receiving.cancel()
            receiving.join()
            assertEquals(wire.substring(0, 6), link.read { readString() }.value())
            rig.send(wire.substring(6))
            assertEquals(wire.substring(6), link.read { readString() }.value())
            rig.everyChunkWentBack("every run went back")
        }

    @Test
    fun whatFollowsAFrameIsTheNextReads() =
        runTest {
            rig.send(framed("one") + "raw")
            assertEquals("one", link.read(TextCodec) { text: String -> text }.value())
            assertEquals("raw", link.read { readString() }.value())
        }

    @Test
    fun aFrameOverTheBoundEndsTheLinksReadsForGood() =
        runTest {
            rig.send(framed("x".repeat(100)))
            val end = link.read(TextCodec, maxFrameBytes = 50.bytes) { text: String -> text }.failure()
            assertEquals(Limit.MessageBytes, assertIs<End.Overrun>(end).which)
            nothingIsReadAgain(end)
        }

    @Test
    fun aFrameWhoseEndCannotBeFoundEndsTheLinksReadsForGood() =
        runTest {
            rig.send(Endless.MARK + framed("after"))
            val end = link.read(Endless) { text: String -> text }.failure()
            assertEquals(LossKind.MessageBoundary, assertIs<End.Lost>(end).why)
            nothingIsReadAgain(end)
        }

    @Test
    fun aFrameSaidToBeOfNoBytesEndsTheLinksReadsForGood() =
        runTest {
            rig.send("0")
            val end = link.readEach(Endless) { _: String -> error("received") }
            assertEquals(LossKind.MessageBoundary, assertIs<End.Lost>(end).why)
            nothingIsReadAgain(end)
        }

    /** Every read answers [end] at once, what was held went back, and the bytes that come after are never taken. */
    private suspend fun nothingIsReadAgain(end: Failure) {
        rig.everyChunkWentBack("what was held went back")
        val taken = rig.chunksTaken()
        rig.send(framed("later"))
        repeat(2) {
            assertSame(end, link.read(TextCodec) { text: String -> text }.failure())
            assertSame(end, link.read { readString() }.failure())
            assertSame(end, link.readEach(TextCodec) { _: String -> error("received") })
            assertSame(end, link.readEach { error("read") })
            assertTrue(rig.reads.owned { error("read") }.isPeerReset())
        }
        assertEquals(taken, rig.chunksTaken())
        link.scopedReads.close()
        assertSame<Any>(LinkFailures.weClosed, link.read(TextCodec) { text: String -> text }.failure())
    }

    @Test
    fun aReceiveCancelledAsItsLostBoundaryArrivesLeavesNothingToAnyoneButThatEnd() =
        runTest {
            val receiving = launch(start = CoroutineStart.UNDISPATCHED) { link.read(Endless) { _: String -> error("received") } }
            rig.send(Endless.MARK + framed("after"))
            receiving.cancel()
            receiving.join()
            val end = link.read(Endless) { text: String -> text }.failure()
            assertEquals(LossKind.MessageBoundary, assertIs<End.Lost>(end).why)
            nothingIsReadAgain(end)
        }

    @Test
    fun aCloseAsTheBoundaryIsLostGivesEverythingBackAndNothingIsReceived() =
        runTest {
            // Inside the detector: the receive has the turn, and has not found the boundary lost yet.
            val closing =
                object : Codec<String> by TextCodec, FrameDetector {
                    override fun frameSize(
                        stream: StreamProcessor,
                        baseOffset: Int,
                    ): FrameSize {
                        link.scopedReads.close()
                        throw RefusedText()
                    }
                }
            rig.send(framed("a"))
            rig.send(framed("b"))
            assertIs<End>(link.read(closing) { _: String -> error("received") }.failure())
            rig.everyChunkWentBack()
            assertSame<Any>(LinkFailures.weClosed, link.read(TextCodec) { _: String -> error("received") }.failure())
        }

    @Test
    fun anEndInsideAFrameIsTruncated() =
        runTest {
            rig.send(framed("hello").take(4))
            rig.end(End.PeerFinished)
            val end = link.read(TextCodec) { text: String -> text }.fold({ error("got $it") }, { it })
            val truncated = assertIs<End.Truncated>(end)
            assertEquals(7L to 4L, truncated.expectedBytes to truncated.receivedBytes)
        }

    @Test
    fun aMessageTheDecoderThrowsAtIsSkippedAndTheNextOneComes() =
        runTest {
            rig.send(framed("one") + framed(TextCodec.REFUSED) + framed("next") + framed(TextCodec.REFUSED) + "raw")
            assertEquals("one", link.read(TextCodec) { text: String -> text }.value())
            val why = link.read(TextCodec) { _: String -> error("received") }.failure()
            assertIs<RefusedText>(assertIs<DecodeRejected>(why).thrown)
            assertIs<Rejected>(why)
            assertEquals("next", link.read(TextCodec) { text: String -> text }.value())
            assertIs<DecodeRejected>(link.read(TextCodec) { _: String -> error("received") }.failure())
            assertEquals("raw", link.read { readString() }.value())
            rig.everyChunkWentBack()
        }

    @Test
    fun aDecoderThatReadsPastItsMessageIsRejectedAndTakesNoByteOfTheNext() =
        runTest {
            rig.send("${0.toChar()}${0.toChar()}" + framed("next"))
            val greedy =
                object : Codec<String> by TextCodec, FrameDetector {
                    override fun frameSize(
                        stream: StreamProcessor,
                        baseOffset: Int,
                    ): FrameSize = TextCodec.frameSize(stream, baseOffset)

                    override fun decode(
                        buffer: ReadBuffer,
                        context: DecodeContext,
                    ): String = buffer.readText(buffer.remaining() + 1)
                }
            assertIs<DecodeRejected>(link.read(greedy) { _: String -> error("received") }.failure())
            assertEquals("next", link.read(TextCodec) { text: String -> text }.value())
        }

    @Test
    fun theLoopStopsAtABadMessageAndGoesOnAfterItWhenAskedAgain() =
        runTest {
            rig.send(framed("one") + framed(TextCodec.REFUSED) + framed("two"))
            rig.end(End.PeerFinished)
            val got = mutableListOf<String>()
            assertIs<DecodeRejected>(link.readEach(TextCodec) { text: String -> got += text })
            assertEquals(listOf("one"), got)
            assertEquals<Any>(End.PeerFinished, link.readEach(TextCodec) { text: String -> got += text })
            assertEquals(listOf("one", "two"), got)
        }

    @Test
    fun whatTheBlockThrowsIsThrownAndItsMessageWasReceived() =
        runTest {
            rig.send(framed("one") + framed("two"))
            assertFailsWith<RefusedText> { link.read(TextCodec) { _: String -> throw RefusedText() } }
            assertFailsWith<RefusedText> { link.readEach(TextCodec) { _: String -> throw RefusedText() } }
            rig.end(End.PeerFinished)
            assertEquals<Any>(End.PeerFinished, link.read(TextCodec) { text: String -> text }.failure())
        }

    @Test
    fun aDecoderThatFindsNoFramesIsTheCallersMistake() =
        runTest {
            rig.send("abc")
            assertFailsWith<DecoderFindsNoFrames> { link.read(NoFrames) { text: String -> text } }
        }

    /** [TextCodec]'s frames, until [MARK] comes: no frame starts so. "0" says its frame has no bytes. */
    private object Endless : Codec<String> by TextCodec, FrameDetector {
        const val MARK = "x"

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize =
            when (stream.peekByte(baseOffset)) {
                MARK[0].code.toByte() -> throw RefusedText()
                '0'.code.toByte() -> FrameSize.declared(0, (0).toLong())
                else -> TextCodec.frameSize(stream, baseOffset)
            }
    }

    private object NoFrames : Decoder<String> by TextCodec, FrameDetector {
        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = FrameSize.Unframed
    }
}

@OptIn(InternalSocketApi::class)
internal class ScopedReceiveOverScriptedChunksTests : ScopedReceiveTests(ScriptedRig())

@OptIn(InternalSocketApi::class)
internal class ScopedReceiveOverMemoryLinkTests : ScopedReceiveTests(MemoryRig())
