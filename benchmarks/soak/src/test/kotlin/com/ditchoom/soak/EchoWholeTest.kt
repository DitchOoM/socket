package com.ditchoom.soak

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.MemoryByteOut
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** A link whose arrivals the test scripts chunk by chunk and whose sends it keeps. */
private class ScriptedLink(
    val incoming: MemoryByteIn = MemoryByteIn(),
    val outgoing: MemoryByteOut = MemoryByteOut(),
) : ByteIn by incoming,
    ByteOut by outgoing

private object NoEnder : Ender {
    override suspend fun close() {}

    override fun abort() {}
}

private fun bytesOf(buffer: ReadBuffer): List<Byte> = List(buffer.remaining()) { buffer.get(buffer.position() + it) }

private fun frame(
    type: Int,
    seq: Long,
    len: Int,
    extra: Long,
): List<Byte> {
    val built = buildFrame(type, 7L, seq, len, extra)
    val bytes = bytesOf(built)
    built.freeIfNeeded()
    return bytes
}

private fun MemoryByteIn.sendsBytes(bytes: List<Byte>) {
    val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
    for (b in bytes) buffer.writeByte(b)
    buffer.resetForRead()
    sends(buffer)
    buffer.freeIfNeeded()
}

class EchoWholeTest {
    /**
     * The transport may cut the stream anywhere, inside the HELLO included (a QUIC stream frame split to fit the end of a
     * packet, a TCP segment). The echo is the stream from its first byte whatever the cuts: a chunk that arrives before the
     * HELLO is whole must not be left out of it.
     */
    @Test
    fun aChunkInsideTheHelloIsEchoedToo() =
        runBlocking {
            val hello = frame(T_HELLO, 0, 0, helloExtra(Plan.ECHO, flags = F_EXPECT_BYE))
            val stream = hello + frame(T_DATA, 1, 40, 0) + frame(T_BYE, 40, 0, 1)
            for (cut in listOf(1, 6, 30, 31, 32, 33)) {
                val link = ScriptedLink()
                link.incoming.sendsBytes(stream.subList(0, cut))
                link.incoming.sendsBytes(stream.subList(cut, stream.size))
                link.incoming.finish()
                serveLink(link, "test", NoEnder)
                assertEquals(stream, bytesOf(link.outgoing.received), "the echo of a stream cut after byte $cut")
            }
        }

    /** Three chunks inside the HELLO. */
    @Test
    fun severalChunksInsideTheHelloAreEchoedInOrder() =
        runBlocking {
            val stream = frame(T_HELLO, 0, 0, helloExtra(Plan.ECHO, flags = F_EXPECT_BYE)) + frame(T_BYE, 0, 0, 0)
            val link = ScriptedLink()
            link.incoming.sendsBytes(stream.subList(0, 3))
            link.incoming.sendsBytes(stream.subList(3, 20))
            link.incoming.sendsBytes(stream.subList(20, stream.size))
            link.incoming.finish()
            serveLink(link, "test", NoEnder)
            assertEquals(stream, bytesOf(link.outgoing.received))
        }
}
