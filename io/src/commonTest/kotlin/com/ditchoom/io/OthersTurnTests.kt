@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.MemoryByteOut
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * A caller whose every call is answered at once gives its thread to the others of it at each 64th call, whatever answers it: what is counted
 * is the caller's calls, not what the link does for them.
 */
class OthersTurnTests {
    /** [call] made 200 times, which never has to wait, beside a coroutine on the same thread: it runs once in 64 calls. */
    private fun givesTurns(call: suspend () -> Unit) =
        runTest {
            val seen = ArrayList<Int>()
            var made = 0
            val others =
                launch {
                    while (true) {
                        seen += made
                        yield()
                    }
                }
            repeat(200) {
                call()
                made++
            }
            others.cancel()
            assertEquals(listOf(63, 127, 191), seen)
        }

    private fun held(count: Int) = MemoryByteIn().apply { sends("x".repeat(count)) }

    private fun one(): ReadBuffer =
        BufferFactory.managed().allocate(1.bytes).apply {
            writeByte(1)
            resetForRead()
        }

    private object OneByte : Codec<Byte>, FrameDetector {
        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = if (stream.available() - baseOffset < 1) FrameSize.NeedsMoreData else FrameSize.declared(1, 0)

        override val wireSize: WireSize = WireSize.exact(1.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Byte,
            context: EncodeContext,
        ) {
            buffer.writeByte(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Byte = buffer.readByte()
    }

    @Test
    fun aReaderOfBytesThatAreHeldAlready() = held(200).let { link -> givesTurns { link.read { readByte() }.let { } } }

    @Test
    fun aReceiverOfMessagesThatAreHeldAlready() = held(200).let { link -> givesTurns { link.read(OneByte) { }.let { } } }

    @Test
    fun aReaderCancelledAtItsTurnHasTakenNothing() =
        runTest {
            val link = MemoryByteIn().apply { sends(List(100) { 'a' + it % 26 }.joinToString("")) }
            var taken = 0
            val reading = launch { while (true) link.read { readByte() }.fold({ taken++ }, { error("$it") }) }
            launch { reading.cancel() }
            reading.join()
            assertEquals(63, taken)
            assertEquals('a' + 63 % 26, link.read { readByte().toInt().toChar() }.fold({ it }, { error("$it") }))
        }

    /** Messages of several coroutines on one thread, each asked for before the next: the turn of one lets none pass it. */
    @Test
    fun theSendsOfManyKeepTheOrderTheyWereAskedForIn() =
        runTest {
            val link = MemoryByteOut()
            val asked = List(200) { ('a' + it % 26).toString() }
            asked.map { text -> launch { link.write { writeText(text) }.let { } } }.joinAll()
            assertEquals(asked.joinToString(""), link.text)
        }

    @Test
    fun aSenderOfABuffer() = MemoryByteOut().let { link -> givesTurns { link.write(one()).let { } } }

    @Test
    fun aSenderOfWhatItBuilds() = MemoryByteOut().let { link -> givesTurns { link.write { writeByte(1) }.let { } } }

    @Test
    fun aSenderOfValues() = MemoryByteOut().let { link -> givesTurns { link.write(1.toByte(), encoder = OneByte).let { } } }

    /** The turn of a message in several buffers comes after the last of them, and none between them. */
    @Test
    fun aMessageOfSeveralBuffersEndsOnce() =
        runTest {
            val told = ArrayList<String>()
            val sink =
                object : ByteSink {
                    override val isOpen = true
                    override val writePolicy: Deadline = Deadline.UntilClosed

                    override suspend fun afterMessage() {
                        told += "message"
                    }

                    override suspend fun writeAvailable(
                        buffer: ReadBuffer,
                        deadline: Duration,
                    ): WriteResult {
                        told += "part"
                        buffer.position(buffer.limit())
                        return WriteResult.Wrote.of(1, 0)
                    }
                }
            sink.writeGathered(listOf(one(), one())).let { }
            sink.writeFully(one()).let { }
            assertEquals(listOf("part", "part", "message", "part", "message"), told)
        }
}
