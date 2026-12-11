package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.quic.quiche.core.observe.CallerSide

/**
 * Where text is encoded on its way into a writer that is not one buffer: a buffer of the writer's own, made by
 * [allocate] and reused by every text it takes, whose bytes [flush] hands to [sink] before the writer does anything
 * else. Without it the text extensions stage each call in a buffer of their own.
 */
@CallerSide
internal class TextStage(
    private val sink: WriteBuffer,
    private val allocate: (Int) -> PlatformBuffer,
) {
    private var staged: Staged = Staged.None

    /** The buffer to encode [chars] characters into, the one before it flushed. */
    fun into(chars: Int): WriteBuffer {
        flush()
        val most = chars * UTF8_MOST_PER_CHAR
        val held = staged
        if (held is Staged.Held && held.buffer.capacity >= most) return held.buffer.also { it.resetForWrite() }
        val buffer = allocate(maxOf(most, MIN_CAPACITY))
        staged = Staged.Held(buffer)
        return buffer
    }

    /** Gives [sink] what the last [into] buffer holds. */
    fun flush() {
        val held = staged
        if (held !is Staged.Held || held.buffer.position() == 0) return
        held.buffer.resetForRead()
        sink.write(held.buffer)
        held.buffer.resetForWrite()
    }

    /** Forgets what the last [into] buffer holds. */
    fun discard() {
        val held = staged
        if (held is Staged.Held) held.buffer.resetForWrite()
    }

    private sealed interface Staged {
        data object None : Staged

        class Held(
            val buffer: PlatformBuffer,
        ) : Staged
    }

    private companion object {
        const val MIN_CAPACITY = 64
        const val UTF8_MOST_PER_CHAR = 3
    }
}
