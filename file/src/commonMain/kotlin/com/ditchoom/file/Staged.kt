package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.PositionBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded

/**
 * Whether the system can be given this buffer's own memory. An application's own wrapper may show none: its bytes then go through a
 * buffer of the engine's ([intoMemory], [fromMemory]), one copy more.
 */
internal expect fun PositionBuffer.showsMemory(): Boolean

/** Runs [read] with [into], or with a buffer as large as the room it has left, whose bytes then go to [into]. */
internal inline fun <T> intoMemory(
    into: WriteBuffer,
    read: (WriteBuffer) -> T,
): T {
    if (into.showsMemory()) return read(into)
    val staged = BufferFactory.deterministic().allocate(into.remaining().bytes)
    try {
        val answer = read(staged)
        staged.resetForRead()
        into.write(staged)
        return answer
    } finally {
        staged.freeIfNeeded()
    }
}

/** Runs [write] with [from], or with a copy of what it has left; the position of [from] moves past what was taken from the copy. */
internal inline fun <T> fromMemory(
    from: ReadBuffer,
    write: (ReadBuffer) -> T,
): T {
    if (from.showsMemory()) return write(from)
    val staged = copyOf(from)
    try {
        return write(staged)
    } finally {
        from.position(from.position() + staged.position())
        staged.freeIfNeeded()
    }
}

/** What [from] has left, in memory the system can be given; [from] stays where it was. */
internal fun copyOf(from: ReadBuffer): PlatformBuffer {
    val start = from.position()
    val copy = BufferFactory.deterministic().allocate(from.remaining().bytes)
    copy.write(from)
    from.position(start)
    copy.resetForRead()
    return copy
}
