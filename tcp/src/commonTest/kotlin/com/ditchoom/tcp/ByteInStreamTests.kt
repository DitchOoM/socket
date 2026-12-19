package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.stream.EndOfStreamException
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.builder
import com.ditchoom.outcome.End
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScriptedChunks
import com.ditchoom.transport.ScriptedIn
import com.ditchoom.transport.byteStream
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** [byteStream]: a link read as a stream of bytes, whichever chunks the bytes arrive in. */
@OptIn(InternalSocketApi::class)
class ByteInStreamTests {
    // Linear memory (wasm) is not garbage collected: the pool a test's processor took buffers from is emptied when the test ends.
    private val pool = BufferPool()

    @AfterTest
    fun emptyThePool() = pool.trim(ByteCount.ZERO)

    private fun processor() = StreamProcessor.builder(pool).buildSuspending()

    @Test
    fun valuesSpanChunks() =
        runTest {
            val chunks = ScriptedChunks()
            // 4 bytes of an Int in single-byte chunks, then text split in two.
            "\u0000\u0000\u0001\u0002".forEach { chunks.send(it.toString()) }
            chunks.send("hel")
            chunks.send("lo")
            val stream = ScriptedIn(chunks).byteStream(processor())
            assertEquals(0x0102, stream.readInt())
            assertEquals("hello", stream.readBufferScoped(5) { readText(5) })
            stream.release()
        }

    @Test
    fun peekDoesNotConsume() =
        runTest {
            val chunks = ScriptedChunks()
            chunks.send("a")
            chunks.send("b")
            val stream = ScriptedIn(chunks).byteStream(processor())
            assertEquals('b'.code.toByte(), stream.peekByte(1))
            assertEquals('a'.code.toByte(), stream.readByte())
            assertEquals('b'.code.toByte(), stream.readByte())
            stream.release()
        }

    @Test
    fun cleanEndIsEndOfStream() =
        runTest {
            val chunks = ScriptedChunks()
            chunks.send("x")
            chunks.end(End.PeerFinished)
            val stream = ScriptedIn(chunks).byteStream(processor())
            assertEquals('x'.code.toByte(), stream.readByte())
            assertFailsWith<EndOfStreamException> { stream.readByte() }
            stream.release()
        }

    @Test
    fun keptChunksGoBackWhenConsumed() =
        runTest {
            val chunks = ScriptedChunks()
            chunks.send("ab")
            chunks.send("cd")
            val stream = ScriptedIn(chunks).byteStream(processor())
            stream.skip(4)
            stream.release()
            assertEquals(chunks.given.size, chunks.back.size, "every chunk the link lent went back, none was copied away")
        }
}
