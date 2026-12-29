package com.ditchoom.io.chunk

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.HeldOver
import com.ditchoom.io.JoinedBytes
import com.ditchoom.io.LinkBytes
import kotlin.concurrent.Volatile

/**
 * The bytes a link's reader holds, in one piece: the link's own buffer while one read is enough, and a staged one the
 * reads are copied into once it is not. Touched only by whoever has the link's reading turn.
 */
internal class HeldChunk(
    private val source: ChunkReads,
    private val staging: Staging,
) {
    private var held: Held = Held.Nothing

    private sealed interface Held {
        val bytes: ReadBuffer

        data object Nothing : Held {
            override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER
        }

        class Staged(
            override val bytes: PlatformBuffer,
        ) : Held

        /** The link's own buffer; one of these, reused for every buffer it answers. */
        class FromLink : Held {
            override var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        }
    }

    private val fromLink = Held.FromLink()

    /** Whether the link still has a reader. The one thing here that is written without the turn ([ReadTurn.leave]), and only one way. */
    enum class Reader { Here, Left }

    @Volatile
    var reader: Reader = Reader.Here

    val bytes: ReadBuffer get() = held.bytes

    val remaining: Int get() = held.bytes.remaining()

    /** Holds [chunk], which the link answered, after what is held already. */
    fun add(chunk: ReadBuffer) {
        if (remaining == 0) {
            drop()
            fromLink.bytes = chunk
            held = fromLink
            return
        }
        try {
            append(chunk)
        } finally {
            source.giveBack(chunk)
        }
    }

    /**
     * The reader waits for more behind what it holds. A read buffer of a connection that has a bounded number of them goes back first: the bytes the
     * reader waits for may need it. They are copied, as they would be with the next bytes.
     */
    fun waitsForMore() {
        val now = held
        if (now !is Held.FromLink || now.bytes !is KeptSlice) return
        val left = remaining
        if (left == 0) return drop()
        val own = staging.take(left * 2)
        own.write(now.bytes)
        own.resetForRead()
        drop()
        held = Held.Staged(own)
    }

    private fun append(chunk: ReadBuffer) {
        val needed = remaining + chunk.remaining()
        val now = held
        if (now is Held.Staged && now.bytes.capacity - now.bytes.position() >= needed) {
            val into = now.bytes
            val from = into.position()
            into.position(into.limit().also { into.setLimit(into.capacity) })
            into.write(chunk)
            into.setLimit(into.position())
            into.position(from)
            return
        }
        // Doubled, so a frame in many pieces is copied a bounded number of times, and sized by what arrived, never by what
        // a peer says is coming.
        val larger = staging.take(maxOf(needed, remaining * 2))
        larger.write(now.bytes)
        larger.write(chunk)
        larger.resetForRead()
        drop()
        held = Held.Staged(larger)
    }

    /**
     * Every held byte, kept by the reader past its block: the link's own buffer handed over when the link lets it go
     * ([ChunkReads.handOver]), else null and nothing changes. Holds nothing after a hand-over.
     */
    fun handOver(): ByteSegments? {
        val was = held
        if (was !is Held.FromLink) return null
        val kept = source.handOver(was.bytes) ?: return null
        was.bytes = ReadBuffer.EMPTY_BUFFER
        held = Held.Nothing
        return kept
    }

    /** What is held goes to a receiver, in the memory it is in: nothing is held any more. */
    fun takeOut(): HeldOver {
        val was = held
        if (!was.bytes.hasRemaining()) return HeldOver.Nothing.also { drop() }
        held = Held.Nothing
        return when (was) {
            Held.Nothing -> HeldOver.Nothing
            is Held.Staged -> JoinedBytes(was.bytes, staging)
            is Held.FromLink -> LinkBytes(was.bytes, source).also { was.bytes = ReadBuffer.EMPTY_BUFFER }
        }
    }

    /** Holds [what] it gave with [takeOut] again; nothing was added since. */
    fun putBack(what: HeldOver) {
        held =
            when (what) {
                HeldOver.Nothing -> return
                is JoinedBytes -> Held.Staged(what.buffer)
                is LinkBytes -> fromLink.also { it.bytes = what.bytes }
            }
    }

    /** Holds nothing more; the buffer goes back where it came from. */
    fun drop() {
        val was = held
        held = Held.Nothing
        when (was) {
            Held.Nothing -> Unit
            is Held.Staged -> staging.giveBack(was.bytes)
            is Held.FromLink -> {
                val chunk = was.bytes
                was.bytes = ReadBuffer.EMPTY_BUFFER
                source.giveBack(chunk)
            }
        }
    }

    /** Drops what is held, and what the source has in hand, when the reader left; nothing otherwise. */
    fun dropIfLeft() {
        if (reader == Reader.Here) return
        drop()
        source.left()
    }

    /** Drops what is held once all of it was read. */
    fun dropIfRead() {
        if (!held.bytes.hasRemaining()) drop()
    }
}
