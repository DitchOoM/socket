@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two streams over one file and the close of the file, model checked over the real [FileReader], [OpenStreams] and [BlockReads]. The first stream
 * leaves bytes unread, joins two chunks, or reads to its end, as the scenario has it; the second begins when it likes; the file is closed on a
 * third thread. In every order each buffer goes back once and no more, none is read or written after that, none is out once the file is closed,
 * and a stream that is read after the close is over and takes nothing.
 *
 * [ClosedAfterALookModel] is the control: a file that ends its streams only when it saw some. It must fail.
 */
abstract class OpenStreamsModel {
    /** Every buffer that was given out: how often it came back, and whether somebody used it after that. */
    private val given = AtomicInteger()
    private val back = AtomicIntegerArray(MOST)
    private val usedAfter = AtomicBoolean()

    /** One stream's memory, which counts what that stream took: the other may be in the middle of a read when the file closes. */
    private inner class Memory : BufferFactory by BufferFactory.managed() {
        val taken = AtomicInteger()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            taken.incrementAndGet()
            return Watched(BufferFactory.managed().allocate(size, byteOrder), given.getAndIncrement())
        }
    }

    /** A stream with the memory it was made with. */
    private inner class Stream(
        file: ReadScope,
    ) {
        val memory = Memory()
        val reader = file.reader(memory = memory)
    }

    private inner class Watched(
        private val inner: PlatformBuffer,
        private val number: Int,
    ) : PlatformBuffer by inner {
        private fun used() {
            if (back.get(number) != 0) usedAfter.set(true)
        }

        override fun readByte(): Byte {
            used()
            return inner.readByte()
        }

        override fun remaining(): Int {
            used()
            return inner.remaining()
        }

        override fun writeByte(byte: Byte): WriteBuffer {
            used()
            return inner.writeByte(byte)
        }

        override fun freeNativeMemory() {
            back.incrementAndGet(number)
        }
    }

    /** An engine's file of two chunks of [CHUNK] bytes: closed, it reads nothing; a read that is under way when it closes still answers. */
    private inner class Scripted : ReadScope {
        private val closed = AtomicBoolean()
        override val path: FilePath get() = PATH
        override val bufferFactory: BufferFactory get() = error("each stream names its own")

        override suspend fun size(): Outcome<ByteCount, Failure> = Outcome.ok((2 * CHUNK).bytes)

        override suspend fun read(
            at: FilePosition,
            into: WriteBuffer,
        ): Outcome<ReadAt, Failure> = error("the streams read chunks")

        override suspend fun readChunk(
            at: FilePosition,
            want: Int,
            memory: BufferFactory,
        ): Outcome<PlatformBuffer, Failure> {
            if (closed.get()) return Outcome.failed(FileFailure.Closed)
            if (at.fromStart >= 2 * CHUNK) return Outcome.failed(End.PeerFinished)
            val chunk = memory.allocate(CHUNK.bytes)
            repeat(CHUNK) { chunk.writeByte(1) }
            chunk.resetForRead()
            return Outcome.ok(chunk)
        }

        override suspend fun close(): Outcome<Unit, Failure> {
            closed.set(true)
            return Outcome.Ok
        }
    }

    internal abstract fun block(file: ReadScope): ReadScope

    private val file = block(Scripted())
    private val first = Stream(file)
    private val second = Stream(file)
    private val over = AtomicBoolean()
    private val afterTheClose = AtomicInteger()
    private val thrown = AtomicReference<Exception>()

    private suspend fun read(
        from: Stream,
        atLeast: Int = 1,
        take: Lent.() -> Unit,
    ) {
        val wasOver = over.get()
        val before = from.memory.taken.get()
        val why =
            try {
                from.reader.read(atLeast = atLeast) { take() }.fold({ null }, { it })
            } catch (e: Exception) {
                thrown.compareAndSet(null, e)
                return
            }
        if (wasOver && (why !is End || from.memory.taken.get() != before)) afterTheClose.incrementAndGet()
    }

    @Operation(nonParallelGroup = "first")
    suspend fun firstTakesAByte() = read(first) { readByte() }

    @Operation(nonParallelGroup = "first")
    suspend fun firstTakesTheChunk() = read(first) { while (remaining > 0) readByte() }

    @Operation(nonParallelGroup = "first")
    suspend fun firstJoinsTwo() = read(first, atLeast = CHUNK + 1) { readByte() }

    @Operation(nonParallelGroup = "second")
    suspend fun secondTakesAByte() = read(second) { readByte() }

    @Operation(runOnce = true)
    suspend fun close() {
        file.close()
        over.set(true)
    }

    @Validate
    fun everyBufferIsBackOnce() {
        check(thrown.get() == null) { "a read threw ${thrown.get()}" }
        check(!usedAfter.get()) { "a buffer was used after it went back" }
        check(afterTheClose.get() == 0) { "a read after the close was no end, or took memory" }
        val times = List(given.get()) { back.get(it) }
        check(times.all { it <= 1 }) { "went back more than once: $times" }
        check(!over.get() || times.all { it == 1 }) { "still out after the close: $times" }
    }

    private companion object {
        const val CHUNK = 2
        const val MOST = 32
        val PATH = FilePath.of("/f").fold({ it }, { error("$it") })
    }
}

class RealOpenStreamsModel : OpenStreamsModel() {
    override fun block(file: ReadScope): ReadScope = BlockReads(file)
}

class ClosedAfterALookModel : OpenStreamsModel() {
    private class LooksFirst(
        val file: ReadScope,
    ) : ReadScope by file,
        EndsStreams {
        override val streams = OpenStreams()

        override suspend fun close(): Outcome<Unit, Failure> {
            if (streams.size > 0) streams.end()
            return file.close()
        }
    }

    override fun block(file: ReadScope): ReadScope = LooksFirst(file)
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(30)
        .invocationsPerIteration(1000)
        // Buffer's pool and the table of leases have model checks of their own; their slot loops read as a spin here.
        .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
        .addGuarantee(forClasses { it.startsWith("com.ditchoom.io.chunk.Lease") }.allMethods().ignore())

class OpenStreamsLincheckTest {
    @Test
    fun everyBufferOfAFilesStreamsGoesBackOnceWhereverTheFileIsClosed() = options().check(RealOpenStreamsModel::class.java)
}

class ClosedAfterALookLincheckTest {
    @Test
    fun aFileThatEndsItsStreamsOnlyWhenItSawSomeIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ClosedAfterALookModel::class.java) }
        // The rule it breaks: a failure of the model checker itself is the same exception.
        assertContains(found.stackTraceToString(), "still out after the close")
    }
}
