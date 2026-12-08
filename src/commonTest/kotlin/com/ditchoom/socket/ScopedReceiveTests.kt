package com.ditchoom.socket

import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** [receive] over chunks handed out by hand: frames across them, several in one, and the ways one never comes. */
class ScopedReceiveTests {
    private val chunks = ScriptedChunks()
    private val link = ScriptedIn(chunks)

    private fun <R> Outcome<R>.value(): R = fold({ it }, { error("failed: $it") })

    @Test
    fun framesAcrossAndWithinChunksComeOneAtATime() =
        runTest {
            val wire = framed("one") + framed("") + framed("three") + framed("x".repeat(5000))
            val got = async { List(4) { link.receive(TextCodec) { text: String -> text }.value() } }
            for (part in wire.chunked(7)) {
                chunks.send(part)
                delay(1)
            }
            assertEquals(listOf("one", "", "three", "x".repeat(5000)), got.await())
            chunks.send(framed("a") + framed("b") + framed("c"))
            chunks.end(ReadResult.End)
            val rest = mutableListOf<String>()
            assertEquals(End.PeerFinished, link.receiveEach(TextCodec) { text: String -> rest += text })
            assertEquals(listOf("a", "b", "c"), rest)
            assertEquals(chunks.given.size, chunks.back.size, "every chunk went back")
        }

    @Test
    fun whatFollowsAFrameIsTheNextReads() =
        runTest {
            chunks.send(framed("one") + "raw")
            assertEquals("one", link.receive(TextCodec) { text: String -> text }.value())
            assertEquals("raw", link.read { it.readString() }.value())
        }

    @Test
    fun aFrameOverTheBoundEndsTheLinksReads() =
        runTest {
            chunks.send(framed("x".repeat(100)))
            repeat(2) {
                val end = link.receive(TextCodec, maxFrameBytes = 50) { text: String -> text }.fold({ error("got $it") }, { it })
                assertEquals(Limit.MessageBytes, assertIs<End.Overrun>(end).which)
            }
        }

    @Test
    fun anEndInsideAFrameIsTruncated() =
        runTest {
            chunks.send(framed("hello").take(4))
            chunks.end(ReadResult.End)
            val end = link.receive(TextCodec) { text: String -> text }.fold({ error("got $it") }, { it })
            val truncated = assertIs<End.Truncated>(end)
            assertEquals(7L to 4L, truncated.expectedBytes to truncated.receivedBytes)
        }

    @Test
    fun aDecoderThatThrowsSkipsItsFrameAndTheNextOneComes() =
        runTest {
            chunks.send(framed(TextCodec.REFUSED) + framed("next"))
            assertFailsWith<RefusedText> { link.receive(TextCodec) { text: String -> text } }
            assertEquals("next", link.receive(TextCodec) { text: String -> text }.value())
        }

    @Test
    fun aDecoderThatFindsNoFramesIsTheCallersMistake() =
        runTest {
            chunks.send("abc")
            assertFailsWith<DecoderFindsNoFrames> { link.receive(NoFrames) { text: String -> text } }
        }

    private object NoFrames : Decoder<String> by TextCodec, FrameDetector
}
