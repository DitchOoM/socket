@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.LocalPort
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Dial
import com.ditchoom.address.BindTo
import com.ditchoom.address.Backlog
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readBytes
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.BoundaryCopies
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The link's own memory: native memory of its own, not a pool's (so nothing is staged, and the link's staging pool takes every run from it) that counts what the transport asked it for and every
 * byte a transport reports having copied across the managed boundary.
 */
internal class RecordingMemory(
    private val inner: BufferFactory = BufferFactory.deterministic(),
) : BufferFactory by inner,
    BoundaryCopies {
    var allocations = 0
        private set
    var copiedBytes = 0L
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        allocations++
        return inner.allocate(size, byteOrder)
    }

    override fun copied(bytes: Int) {
        copiedBytes += bytes
    }
}

/**
 * Checks, piece by piece, that the bytes are the ones [BuilderWriteZeroCopyTests] writes: every four bytes the big-endian
 * offset they start at, zeros after the last whole four. A link may end a piece anywhere, inside a number too.
 */
internal class CountedBytes(
    private val size: Int,
) {
    private val numbers = size - size % 4

    var read = 0
        private set

    fun accept(piece: ReadBuffer) {
        while (piece.hasRemaining()) {
            if (read % 4 == 0 && read + 4 <= numbers && piece.remaining() >= 4) {
                val number = piece.readInt()
                if (number != read) fail("in order at $read: $number")
                read += 4
            } else {
                val expected = if (read < numbers) (read - read % 4 ushr 24 - 8 * (read % 4)).toByte() else 0
                val byte = piece.readByte()
                if (byte != expected) fail("in order at $read: byte $byte, expected $expected")
                read++
            }
        }
    }
}

/**
 * `socket.write { }` on a real loopback connection, on every TCP engine (owned loop, io_uring, Network.framework, Node): the
 * write is built in the link's own memory and the engine sends those runs where they were built, so no byte crosses the
 * managed boundary (`copiedBytes == 0`) and every byte arrives in order.
 */
class BuilderWriteZeroCopyTests {
    private fun run(size: Int): RecordingMemory {
        val memory = RecordingMemory()
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val flow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val accepted = CompletableDeferred<TcpConnection>()
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch { flow.collect { accepted.complete(it) } }
            val client =
                TcpConnection.allocate(
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(5.seconds)
                        .withBufferFactory(memory),
                )
            client.open(Dial("127.0.0.1", server.port()))
            val peer = accepted.await()
            try {
                assertTrue(client.memory === memory, "the link answers the memory it was given")
                // A write that finds the peer's window full waits for the peer to read (as it should), so the peer reads while
                // the write runs: where the kernel's buffers are small (Windows loopback) a write first, read after, never ends.
                val built = CompletableDeferred<Unit>()
                val written =
                    scope.async {
                        client
                            .write {
                                var left = size
                                while (left >= 4) {
                                    writeInt(size - left)
                                    left -= 4
                                }
                                repeat(left) { writeByte(0) }
                                built.complete(Unit)
                            }.getOrElse { error("not written: $it") }
                    }
                // Nothing is sent before the block ends, and a debug native binary takes seconds to fill 16 MiB int by int: the
                // peer's read deadline measures the link only from here. A write that fails first ends the test as itself.
                written.invokeOnCompletion { built.complete(Unit) }
                built.await()
                if (written.isCompleted) written.await()
                val arrived = CountedBytes(size)
                while (arrived.read < size) arrived.accept(peer.readBuffer(10.seconds))
                written.await()
                assertEquals(size, arrived.read)
                assertTrue(memory.allocations > 0, "the write was built from the link's own memory")
            } finally {
                client.close()
                peer.close()
                server.close()
                job.cancel()
            }
        }
        return memory
    }

    /** CI's red of 2026-12-16: a piece ended three bytes into a number, and the reader dropped those three. */
    @Test
    fun theReaderFollowsPiecesThatEndAnywhere() {
        val size = 4099
        for (cut in 1..13) {
            val sent = BufferFactory.deterministic().allocate(size.bytes)
            for (at in 0 until size - size % 4 step 4) sent.writeInt(at)
            repeat(size % 4) { sent.writeByte(0) }
            sent.resetForRead()
            val arrived = CountedBytes(size)
            while (sent.hasRemaining()) arrived.accept(sent.readBytes(minOf(cut, sent.remaining())))
            assertEquals(size, arrived.read, "pieces of $cut")
        }
        val swapped = BufferFactory.deterministic().allocate(8.bytes)
        swapped.writeInt(4)
        swapped.writeInt(0)
        swapped.resetForRead()
        assertFailsWith<AssertionError> { CountedBytes(8).accept(swapped) }
    }

    @Test
    fun aSmallBuilderWriteIsBuiltInTheLinksMemoryAndCopiesNothing() {
        val memory = run(64)
        assertEquals(0L, memory.copiedBytes)
    }

    @Test
    fun aBuilderWriteLargerThanAnyKernelBufferIsReadWhileItIsWrittenAndCopiesNothing() {
        val memory = run(16 * 1024 * 1024)
        assertEquals(0L, memory.copiedBytes)
    }

    @Test
    fun aMultiRunBuilderWriteIsBuiltInTheLinksMemoryAndCopiesNothing() {
        val memory = run(300 * 1024)
        assertEquals(0L, memory.copiedBytes)
    }
}
