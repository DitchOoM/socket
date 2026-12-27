package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlin.test.assertEquals

/** A factory that knows how many buffers it gave out, and how many of them are still [out]. */
internal class CountingMemory : BufferFactory by BufferFactory.Default {
    var given = 0
        private set
    var out = 0
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        given++
        out++
        return Counted(BufferFactory.Default.allocate(size, byteOrder)) { out-- }
    }

    private class Counted(
        private val inner: PlatformBuffer,
        private val onFree: () -> Unit,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            onFree()
            inner.freeIfNeeded()
        }
    }
}

/** A read of [path] into room that shows no memory goes through [memory], the engine's own, which has it all back afterwards. */
internal suspend fun FileSystem.readsThrough(
    memory: CountingMemory,
    path: FilePath,
) {
    write(path, Create.New) { write(FilePosition.Start, "0123456789".toReadBuffer()) }.fold({ }, { error("$it") })
    val before = memory.given
    val room = BufferFactory.Default.allocate(4.bytes)
    read(path) {
        assertEquals(4, read(FilePosition.Start + 3.bytes, HiddenRoom(room)).fold({ it.count }, { error("$it") }))
        Outcome.Ok
    }.fold({ }, { error("$it") })
    room.resetForRead()
    assertEquals("3456", room.readText(4))
    room.freeIfNeeded()
    assertEquals(before + 1, memory.given)
    assertEquals(0, memory.out)
}

/** Room that shows neither an address nor an array, as an application's own wrapper: it can only be written to. */
internal class HiddenRoom(
    inner: WriteBuffer,
) : WriteBuffer by inner
