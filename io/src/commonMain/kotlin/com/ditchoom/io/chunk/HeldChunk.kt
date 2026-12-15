package com.ditchoom.io.chunk

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.append
import com.ditchoom.io.InternalIoApi

/**
 * The bytes a link's reader holds, in one piece: the link's own buffer while one read is enough, and a staged one the
 * reads are copied into once it is not. Touched only by whoever has the link's reading turn.
 */
@InternalIoApi class HeldChunk(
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

        /** The held runs joined into one buffer, for a read that needs them in one piece; freed with the buffer's own free. */
        class Joined(
            override val bytes: ReadBuffer,
        ) : Held

        /** The held bytes are runs in the chunk's stream: asking for them in one piece joins them. */
        class Runs(
            private val owner: HeldChunk,
        ) : Held {
            override val bytes: ReadBuffer get() = owner.join()
        }

        /** The link's own buffer; one of these, reused for every buffer it answers. */
        class FromLink : Held {
            override var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        }
    }

    private val fromLink = Held.FromLink()
    private val inRunsHeld = Held.Runs(this)

    /**
     * The runs of a frame that began in one read and goes on in the next, in the order they arrived, when the source lets its
     * buffers become runs ([ChunkReads.handOver]): a frame is looked for across them and copied once, when it is whole, never
     * joined while it is partial. Null until a read needed it. The bytes are in it exactly while [held] is [inRunsHeld].
     */
    private var runs: StreamProcessor? = null

    /** The runs the held bytes are in: ask [frame]s of them, which a held buffer in one piece need not. */
    val stream: StreamProcessor get() = runs!!

    /** Whether the held bytes are runs in [stream], not one buffer: [bytes] joins them (one copy) when it is asked. */
    val inRuns: Boolean get() = held === inRunsHeld

    val bytes: ReadBuffer get() = held.bytes

    val remaining: Int get() = if (held === inRunsHeld) runs!!.available() else held.bytes.remaining()

    /** Holds [chunk], which the link answered, after what is held already. */
    fun add(chunk: ReadBuffer) {
        if (remaining == 0) {
            drop()
            fromLink.bytes = chunk
            held = fromLink
            return
        }
        addToHeld(chunk)
    }

    /** More bytes after those held: runs when the source lets its buffers be runs, else one staged copy. Off the path of a read that holds nothing. */
    private fun addToHeld(chunk: ReadBuffer) {
        val now = held
        if (now === fromLink) {
            if (startRuns(chunk)) return
        } else if (now === inRunsHeld) {
            return appendRun(chunk)
        }
        try {
            append(chunk)
        } finally {
            source.giveBack(chunk)
        }
    }

    /** The held link buffer and [chunk] become the first two runs, if the source lets its buffers be runs; false changes nothing. */
    private fun startRuns(chunk: ReadBuffer): Boolean {
        // A run's slice is taken as a PlatformBuffer (buffer-pool's SegTable.retainedSlice): an Apple NW slice is not one yet.
        if (chunk !is PlatformBuffer || fromLink.bytes !is PlatformBuffer) return false
        val second = source.handOver(chunk) ?: return false
        val own = runs ?: StreamProcessor.create(staging.pool).also { runs = it }
        val was = fromLink.bytes
        val first = source.handOver(was)
        if (first != null) {
            fromLink.bytes = ReadBuffer.EMPTY_BUFFER
        } else {
            // This buffer cannot leave its source though the next could: it is copied, then goes back as it would have.
            own.append(staging.owned(was))
            fromLink.bytes = ReadBuffer.EMPTY_BUFFER
            source.giveBack(was)
        }
        if (first != null) own.append(first)
        own.append(second)
        held = inRunsHeld
        return true
    }

    private fun appendRun(chunk: ReadBuffer) {
        val run = source.handOver(chunk)
        if (run != null) {
            runs!!.append(run)
        } else {
            runs!!.append(staging.owned(chunk))
            source.giveBack(chunk)
        }
    }

    /** The runs joined into one buffer: they were needed in one piece. */
    private fun join(): ReadBuffer {
        val all = runs!!.readBuffer(runs!!.available())
        held = Held.Joined(all)
        return all
    }

    /** The first [size] bytes of the runs as one buffer, their own bytes when they are in one run, else one copy; [releaseFrame] it. */
    fun takeFrame(size: Int): ReadBuffer = runs!!.readBuffer(size)

    /** A frame [takeFrame] gave is done with. */
    fun releaseFrame(frame: ReadBuffer) {
        (frame as? PlatformBuffer)?.freeNativeMemory()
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

    private fun dropRuns() = runs!!.skip(runs!!.available())

    /** Holds nothing more; the buffer goes back where it came from. */
    fun drop() {
        val was = held
        held = Held.Nothing
        when (was) {
            Held.Nothing -> Unit
            is Held.Runs -> dropRuns()
            is Held.Staged -> staging.giveBack(was.bytes)
            is Held.Joined -> (was.bytes as? PlatformBuffer)?.freeNativeMemory()
            is Held.FromLink -> {
                val chunk = was.bytes
                was.bytes = ReadBuffer.EMPTY_BUFFER
                source.giveBack(chunk)
            }
        }
    }

    /** Drops what is held once all of it was read. */
    fun dropIfRead() {
        if (remaining == 0) drop()
    }
}
