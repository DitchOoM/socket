package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.bytes

/**
 * Where text is encoded on its way into a writer that is not one buffer: a heap buffer of the writer's own, reused by
 * every text it takes, whose bytes [flush] hands to [sink] before the writer does anything else. Without it the text
 * extensions stage each call in a buffer of their own.
 */
internal class TextStage(
    private val sink: WriteBuffer,
) {
    private var buffer: PlatformBuffer = Empty
    private var held = false

    /** The buffer to encode [chars] characters into, the one before it flushed. */
    fun into(chars: Int): WriteBuffer {
        flush()
        val most = chars * UTF8_MOST_PER_CHAR
        if (buffer.capacity < most) buffer = BufferFactory.managed().allocate(maxOf(most, MIN_CAPACITY).bytes)
        buffer.resetForWrite()
        held = true
        return buffer
    }

    /** Gives [sink] what the last [into] buffer holds. */
    fun flush() {
        if (!held) return
        held = false
        buffer.resetForRead()
        sink.write(buffer)
    }

    /** Forgets what the last [into] buffer holds. */
    fun discard() {
        held = false
    }

    private companion object {
        const val MIN_CAPACITY = 64
        const val UTF8_MOST_PER_CHAR = 3
        val Empty: PlatformBuffer = BufferFactory.managed().allocate(0.bytes)
    }
}
