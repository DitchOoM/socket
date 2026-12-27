package com.ditchoom.file

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** What a disk does rarely, done on purpose by a channel over a real file: short gathers, a volume that fills up, a sync that fails once. */
class JvmAppendFaultTests {
    /** Stores at most [step] bytes a call and [room] in all, and fails its first sync. */
    private class Unkind(
        private val real: FileChannel,
        private val step: Int = Int.MAX_VALUE,
        private var room: Int = Int.MAX_VALUE,
        private var failingSyncs: Int = 0,
        /** What somebody else does right after each write. */
        private val afterWrite: () -> Unit = {},
        private val onClose: () -> Unit = {},
    ) : FileChannel() {
        var calls = 0
        var syncs = 0

        override fun write(
            sources: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): Long {
            calls++
            if (room == 0) throw IOException("No space left on device")
            var left = minOf(step, room)
            var stored = 0L
            for (i in offset until offset + length) {
                val source = sources[i]
                while (left > 0 && source.hasRemaining()) {
                    real.write(ByteBuffer.wrap(byteArrayOf(source.get())))
                    left--
                    stored++
                }
            }
            room -= stored.toInt()
            afterWrite()
            return stored
        }

        override fun write(source: ByteBuffer): Int = write(arrayOf(source), 0, 1).toInt()

        override fun force(metaData: Boolean) {
            syncs++
            if (failingSyncs-- > 0) throw IOException("Input/output error")
            real.force(metaData)
        }

        override fun position(): Long = real.position()

        override fun implCloseChannel() {
            real.close()
            onClose()
        }

        override fun size(): Long = real.size()

        override fun read(into: ByteBuffer): Int = error("not used")

        override fun read(
            into: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): Long = error("not used")

        override fun read(
            into: ByteBuffer,
            position: Long,
        ): Int = error("not used")

        override fun write(
            source: ByteBuffer,
            position: Long,
        ): Int = error("not used")

        override fun position(newPosition: Long): FileChannel = error("not used")

        override fun truncate(size: Long): FileChannel = error("not used")

        override fun transferTo(
            position: Long,
            count: Long,
            target: WritableByteChannel,
        ): Long = error("not used")

        override fun transferFrom(
            source: ReadableByteChannel,
            position: Long,
            count: Long,
        ): Long = error("not used")

        override fun map(
            mode: MapMode,
            position: Long,
            size: Long,
        ): MappedByteBuffer = error("not used")

        override fun lock(
            position: Long,
            size: Long,
            shared: Boolean,
        ): FileLock = error("not used")

        override fun tryLock(
            position: Long,
            size: Long,
            shared: Boolean,
        ): FileLock = error("not used")
    }

    private val file = Files.createTempFile("append-fault", null).also { it.toFile().deleteOnExit() }
    private val path = FilePath.of(file.toString()).fold({ it }, { error("$it") })

    private fun scope(make: (FileChannel) -> Unkind): Pair<Unkind, AppendScope> {
        val stream = FileOutputStream(file.toFile(), true)
        val channel = make(stream.channel)
        return channel to JvmAppendScope(path, channel, FileLane(Dispatchers.IO, capacity = 4), StreamCursor(stream), BufferPool.io)
    }

    private val record get() = listOf("ab".toReadBuffer(), "cdefg".toReadBuffer(), "hi".toReadBuffer())

    @Test
    fun aGatherTheSystemCutsShortIsFinishedFromTheExactByte() =
        runBlocking {
            for (step in 1..9) {
                Files.write(file, ByteArray(0))
                val (channel, scope) = scope { Unkind(it, step = step) }
                assertEquals(0L, scope.append(record).fold({ it.fromStart }, { error("$it") }))
                assertEquals((9 + step - 1) / step, channel.calls)
                assertEquals("abcdefghi", Files.readString(file))
                scope.close().fold({ }, { error("$it") })
            }
        }

    @Test
    fun aVolumeThatFillsUpSaysHowManyBytesOfTheCallItStored() =
        runBlocking {
            for (room in 0..8) {
                Files.write(file, ByteArray(0))
                val (_, scope) = scope { Unkind(it, room = room) }
                val buffers = record
                val why = scope.append(buffers, Durability.Ordered).fold({ error("appended") }, { it })
                assertEquals(room.bytes, assertIs<FileFailure.NoSpace>(why.ofAppend(at = 0L, stored = room)).written)
                assertEquals(9 - room, buffers.sumOf { it.remaining() }, "the positions stand at the first byte not stored")
                assertEquals("abcdefghi".substring(0, room), Files.readString(file))
                scope.close().fold({ }, { error("$it") })
            }
        }

    @Test
    fun afterAFailedSyncNoCallSucceedsThoughTheNextSyncWould() =
        runBlocking {
            val (channel, scope) = scope { Unkind(it, failingSyncs = 1) }
            Files.writeString(file, "head")
            assertIs<FileFailure.SyncFailed>(
                scope.append(record, Durability.Ordered).fold({ error("synced") }, { it }).ofAppend(at = 4L, stored = 9),
            )
            assertIs<FileFailure.SyncFailed>(scope.sync(Durability.Ordered).fold({ error("synced") }, { it }))
            assertIs<FileFailure.SyncFailed>(scope.append(record).fold({ error("appended") }, { it }))
            assertIs<FileFailure.SyncFailed>(scope.append("x".toReadBuffer()).fold({ error("appended") }, { it }))
            assertEquals(1, channel.syncs, "the system is not asked again")
            assertEquals("headabcdefghi", Files.readString(file))
            scope.close().fold({ }, { error("$it") })
        }

    @Test
    fun aCloseThatFailsIsToldOnceAndTheFileIsLetGo() =
        runBlocking {
            val (channel, scope) = scope { Unkind(it, onClose = { throw IOException("Input/output error") }) }
            assertEquals("Input/output error", assertIs<FileFailure.PlatformSaid>(scope.close().fold({ error("closed") }, { it })).detail)
            scope.close().fold({ }, { error("told twice: $it") })
            assertFalse(channel.isOpen)
        }

    @Test
    fun aDeviceWithoutRoomIsNoSpace() =
        runBlocking {
            // Linux has a device whose every write is ENOSPC.
            if (!File("/dev/full").exists()) return@runBlocking
            val full = FilePath.of("/dev/full").fold({ it }, { error("$it") })
            val why = FileSystem.System.append(full, Create.Existing) { append(record) }.fold({ error("appended") }, { it })
            assertEquals(0.bytes, assertIs<FileFailure.NoSpace>(why).written)
        }

    @Test
    fun anAppendBySomebodyElseRightAfterOursDoesNotMoveWhereWeSayOursLanded() =
        runBlocking {
            for (step in listOf(2, 9)) {
                Files.write(file, "head".toByteArray())
                val (_, scope) =
                    scope {
                        Unkind(it, step = step, afterWrite = { Files.write(file, "other!".toByteArray(), StandardOpenOption.APPEND) })
                    }
                val first = scope.append(record).fold({ it.fromStart.toInt() }, { error("$it") })
                val second = scope.append("XY".toReadBuffer()).fold({ it.fromStart.toInt() }, { error("$it") })
                scope.close().fold({ }, { error("$it") })
                val content = Files.readString(file)
                assertEquals(4, first, content)
                assertEquals(content.indexOf("XY"), second, content)
            }
        }

    @Test
    fun afterAFailedSyncAFileOpenToWriteIsNeverDurableAgain() =
        runBlocking {
            val channel = Unkind(FileChannel.open(file, StandardOpenOption.WRITE), failingSyncs = 1)
            val scope = JvmWriteScope(path, channel, FileLane(Dispatchers.IO, capacity = 4), BufferPool.io)
            assertIs<FileFailure.SyncFailed>(scope.sync(Durability.Flushed).fold({ error("synced") }, { it }))
            for (durability in Durability.entries) {
                assertIs<FileFailure.SyncFailed>(scope.sync(durability).fold({ error("synced") }, { it }))
            }
            assertIs<FileFailure.SyncFailed>(scope.write(FilePosition.Start, "b".toReadBuffer()).fold({ error("written") }, { it }))
            assertIs<FileFailure.SyncFailed>(scope.truncate(0.bytes).fold({ error("cut") }, { it }))
            assertEquals(1, channel.syncs, "the system is not asked again")
            scope.close().fold({ }, { error("$it") })
        }
}
