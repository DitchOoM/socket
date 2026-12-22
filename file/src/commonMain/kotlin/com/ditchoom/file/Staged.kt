package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.PositionBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded

/**
 * Whether the system can be given this buffer's own memory. An application's own wrapper may show none: its bytes then go through a
 * buffer of the engine's ([intoMemory], [fromMemory]), one copy more.
 */
internal expect fun PositionBuffer.showsMemory(): Boolean

/** Runs [read] with [into], or with a buffer of [memory] as large as the room it has left, whose bytes then go to [into]. */
internal inline fun <T> intoMemory(
    into: WriteBuffer,
    memory: BufferFactory,
    read: (WriteBuffer) -> T,
): T {
    if (into.showsMemory()) return read(into)
    val room = into.remaining()
    val staged = memory.allocate(room.bytes)
    staged.setLimit(room)
    try {
        val answer = read(staged)
        staged.resetForRead()
        into.write(staged)
        return answer
    } finally {
        staged.freeIfNeeded()
    }
}

/** Runs [write] with [from], or with a copy in [memory] of what it has left; the position of [from] moves past what was taken from the copy. */
internal inline fun <T> fromMemory(
    from: ReadBuffer,
    memory: BufferFactory,
    write: (ReadBuffer) -> T,
): T {
    if (from.showsMemory()) return write(from)
    val staged = copyOf(from, memory)
    try {
        return write(staged)
    } finally {
        from.position(from.position() + staged.position())
        staged.freeIfNeeded()
    }
}

/** What [from] has left, in [memory], which the system can be given; [from] stays where it was. */
internal fun copyOf(
    from: ReadBuffer,
    memory: BufferFactory,
): PlatformBuffer {
    val start = from.position()
    val copy = memory.allocate(from.remaining().bytes)
    copy.write(from)
    from.position(start)
    copy.resetForRead()
    return copy
}
