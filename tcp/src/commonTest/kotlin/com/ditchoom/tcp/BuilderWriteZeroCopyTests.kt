@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readBytes
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.BoundaryCopies
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
 * The bytes [BuilderWriteZeroCopyTests] writes: [period] bytes, each four the big-endian offset they start at, over and over. They are
 * filled and compared a block at a time, because a debug native binary on a busy machine needs tens of seconds for 16 MiB int by int.
 * An odd period lets no run of a power of two bytes pass for another one: a lost, repeated or swapped run does not match.
 */
internal class Pattern(
    val period: Int = 64 * 1024 - 15,
) {
    val bytes: PlatformBuffer =
        BufferFactory.deterministic().allocate(period.bytes).apply {
            for (at in 0 until period - 3 step 4) writeInt(at)
            repeat(period % 4) { writeByte(0x5A) }
            resetForRead()
        }

    fun free() = bytes.freeNativeMemory()

    /** This pattern's bytes for [offset] of the stream: at most [atMost], fewer where the period ends. Valid until the next call. */
    fun at(
        offset: Int,
        atMost: Int,
    ): ReadBuffer {
        val from = offset % period
        bytes.setLimit(period)
        bytes.position(from)
        bytes.setLimit(from + minOf(atMost, period - from))
        return bytes
    }

    fun writeTo(
        out: WriteBuffer,
        size: Int,
    ) {
        var written = 0
        while (written < size) {
            val block = at(written, size - written)
            written += block.remaining()
            out.write(block)
        }
    }
}

/** Checks, piece by piece, that the bytes are the ones of [pattern]. A link may end a piece anywhere, inside a number too. */
internal class CountedBytes(
    private val pattern: Pattern,
) {
    var read = 0
        private set

    fun accept(piece: ReadBuffer) {
        val end = piece.limit()
        while (piece.hasRemaining()) {
            val expected = pattern.at(read, piece.remaining())
            val block = expected.remaining()
            val next = piece.position() + block
            piece.setLimit(next)
            val wrong = piece.mismatch(expected)
            if (wrong >= 0) fail("in order at ${read + wrong}: byte ${piece.get(piece.position() + wrong)}")
            piece.position(next)
            piece.setLimit(end)
            read += block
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
            val patterns = mutableListOf<Pattern>()

            fun toFree(pattern: Pattern) = pattern.also { patterns += it }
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
                val pattern = toFree(Pattern())
                val written =
                    scope.async {
                        client
                            .write {
                                pattern.writeTo(this, size)
                                built.complete(Unit)
                            }.orThrow()
                    }
                // Nothing is sent before the block ends: the peer's read deadline measures the link only from here. A write that fails first ends the test as itself.
                written.invokeOnCompletion { built.complete(Unit) }
                built.await()
                if (written.isCompleted) written.await()
                val arrived = CountedBytes(toFree(Pattern()))
                while (arrived.read < size) arrived.accept(peer.readBuffer(10.seconds))
                written.await()
                assertEquals(size, arrived.read)
                assertTrue(memory.allocations > 0, "the write was built from the link's own memory")
            } finally {
                client.close()
                peer.close()
                server.close()
                job.cancel()
                // Not while a write that failed or was cut off still fills from it: the scope's own work has ended by then.
                scope.coroutineContext[Job]?.cancelAndJoin()
                patterns.forEach { it.free() }
            }
        }
        return memory
    }

    /** CI's red of 2026-12-16: a piece ended three bytes into a number, and the reader dropped those three. */
    @Test
    fun theReaderFollowsPiecesThatEndAnywhere() {
        val size = 4099
        val pattern = Pattern(SHORT)
        val sent = BufferFactory.deterministic().allocate(size.bytes)
        pattern.writeTo(sent, size)
        for (cut in 1..13) {
            sent.position(0)
            sent.setLimit(size)
            val arrived = CountedBytes(pattern)
            while (sent.hasRemaining()) {
                val piece = sent.readBytes(minOf(cut, sent.remaining()))
                arrived.accept(piece)
                piece.freeIfNeeded()
            }
            assertEquals(size, arrived.read, "pieces of $cut")
        }
        sent.freeNativeMemory()
        pattern.free()
    }

    /** What the comparison is for: a run that is missing, sent twice, or sent before its turn, and one wrong byte at either end. */
    @Test
    fun theReaderRefusesARunOutOfOrderAndAWrongByte() {
        val run = 1024
        val pattern = Pattern(SHORT)
        val whole = BufferFactory.deterministic().allocate((4 * run).bytes)
        pattern.writeTo(whole, 4 * run)

        fun sending(
            vararg runs: Int,
            check: (PlatformBuffer) -> Unit,
        ) {
            val sent = BufferFactory.deterministic().allocate((runs.size * run).bytes)
            for (at in runs) {
                whole.setLimit(4 * run)
                whole.position(at * run)
                whole.setLimit((at + 1) * run)
                sent.write(whole)
            }
            sent.resetForRead()
            check(sent)
            sent.freeNativeMemory()
        }
        sending(0, 1, 2, 3) { CountedBytes(pattern).accept(it) }
        for (wrong in listOf(intArrayOf(0, 2, 3), intArrayOf(0, 1, 1, 2), intArrayOf(0, 2, 1, 3))) {
            sending(*wrong) { assertFailsWith<AssertionError> { CountedBytes(pattern).accept(it) } }
        }
        for (at in listOf(0, SHORT - 1, SHORT, 4 * run - 1)) {
            sending(0, 1, 2, 3) { sent ->
                sent.set(at, (sent.get(at) + 1).toByte())
                assertFailsWith<AssertionError>("a wrong byte at $at") { CountedBytes(pattern).accept(sent) }
            }
        }
        whole.freeNativeMemory()
        pattern.free()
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

    private companion object {
        const val SHORT = 1021
    }
}
