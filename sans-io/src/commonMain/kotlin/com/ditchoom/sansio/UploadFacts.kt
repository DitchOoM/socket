@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * The connection took [size] bytes of the content that the call at place [seq] uploads: one piece, in the turn of output it
 * was taken in. Holds a copy, counted in the recorder's budget; never prints the bytes. A replay offers the piece again in the
 * same turn ([RecordedUpload]).
 */
@ExperimentalSansIoApi
public class UploadSent internal constructor(
    at: Where.Session,
    public val seq: Long,
    private val copy: ByteSegments,
    public val size: Int,
) : ReplayInput(at),
    HoldsBytes {
    private val freed = AtomicBoolean(false)

    override val held: ByteCount get() = size.bytes

    /** The memory [copy] keeps from its factory. */
    internal val pinned: Long = copy.pinned()

    /** Writes the piece to [out]. */
    public fun writeTo(out: WriteBuffer) {
        if (size > 0) copy.forEachRunInPlace { out.write(it, it.position(), it.remaining()) }
    }

    override fun release() {
        if (size > 0 && freed.compareAndSet(expectedValue = false, newValue = true)) copy.close()
    }

    override fun write(out: FactWriter) {
        out.put("seq", seq)
        out.put("bytes", size.bytes)
    }
}

/**
 * The connection was offered step [step] of the content that the call at place [seq] uploads (the pieces and the end, counted from
 * zero in the order they are taken) and did not take it: it had no room. The step is offered again, and taken, in a later turn; a
 * replay offers it in this turn too, so the machine refuses it as it did. [size] is the piece's length, or -1 for the end of the
 * content. Holds no bytes: the step's own fact has them when the connection took it later; a step it never took is offered as zeros
 * of [size] (the connection refused it, so no byte of it was ever read).
 */
@ExperimentalSansIoApi
public class UploadRefused internal constructor(
    at: Where.Session,
    public val seq: Long,
    public val step: Int,
    public val size: Int,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("seq", seq)
        out.put("step", step)
        out.put("size", size)
    }
}

/**
 * The connection took the end of the content that the call at place [seq] uploads, with [trailers] after it (none for most).
 * Holds a copy of the trailers, counted in the recorder's budget; prints only how many there are.
 */
@ExperimentalSansIoApi
public class UploadEnded internal constructor(
    at: Where.Session,
    public val seq: Long,
    internal val kept: KeptFields,
) : ReplayInput(at),
    HoldsBytes {
    /** The trailers, as the call offered them; valid while this fact is kept. */
    public val trailers: Fields get() = kept

    override val held: ByteCount get() = kept.held

    override fun release(): Unit = kept.release()

    override fun write(out: FactWriter) {
        out.put("seq", seq)
        out.put("trailers", kept.size)
    }
}

/** Fields copied into the recording's memory: the names, and each value as bytes of its own. */
internal class KeptFields(
    private val names: List<FieldName>,
    private val chunks: List<PlatformBuffer>,
    private val segments: List<ByteSegments>,
) : Fields {
    private val freed = AtomicBoolean(false)

    override val size: Int get() = names.size

    override fun name(index: Int): FieldName = names.getOrNull(index) ?: throw FieldIndexOutOfRange(index, names.size)

    override fun value(index: Int): ReadBuffer {
        val chunk = chunks.getOrNull(index) ?: throw FieldIndexOutOfRange(index, names.size)
        return chunk.slice(0, chunk.limit())
    }

    val held: ByteCount get() = chunks.sumOf { it.limit().toLong() }.bytes

    /** The memory the values keep from their factory. */
    val pinned: Long = segments.sumOf { it.pinned() }

    fun release() {
        if (freed.compareAndSet(expectedValue = false, newValue = true)) for (s in segments) s.close()
    }

    override fun toString(): String = "KeptFields($size)"

    companion object {
        val None = KeptFields(emptyList(), emptyList(), emptyList())

        /** A copy of [from] in [memory]: what [Fields] valid for one call becomes a fact's own. */
        fun copyOf(
            from: Fields,
            memory: com.ditchoom.buffer.BufferFactory,
        ): KeptFields {
            if (from.size == 0) return None
            val names = ArrayList<FieldName>(from.size)
            val chunks = ArrayList<PlatformBuffer>(from.size)
            try {
                for (i in 0 until from.size) {
                    names += from.name(i)
                    val value = from.value(i)
                    val chunk = memory.room(value.remaining())
                    chunks += chunk
                    chunk.write(value, value.position(), value.remaining())
                    chunk.resetForRead()
                }
            } catch (e: Throwable) {
                for (chunk in chunks) chunk.freeNativeMemory()
                throw e
            }
            return of(names, chunks)
        }

        /** Fields whose values were each copied into a chunk of their own, which are the fields' from here. */
        fun of(
            names: List<FieldName>,
            chunks: List<PlatformBuffer>,
        ): KeptFields = if (names.isEmpty()) None else KeptFields(names, chunks, chunks.map { byteSegmentsOfChunk(it) })
    }
}

/** What a replay still has to offer of the content a call uploaded: the next [UploadStep]. */
@ExperimentalSansIoApi
public sealed interface UploadStep {
    /** Nothing more in this turn: the recording took no more piece or end here. */
    public object Nothing : UploadStep {
        override fun toString(): String = "UploadStep.Nothing"
    }

    /** A piece to offer the connection. When it takes it, say so ([RecordedUpload.taken]); until then it is still here. */
    public class Piece internal constructor(
        public val bytes: ByteSegments,
    ) : UploadStep

    /** The end of the content, with [trailers]. When the connection takes it, say so ([RecordedUpload.taken]). */
    public class End internal constructor(
        public val trailers: Fields,
    ) : UploadStep
}

/**
 * What a replayed call offers its connection as the content it uploads: the steps a recording holds for it, turn by turn. A
 * replayed call offers [next] to its connection and says [taken] when the connection took it; a step the connection did not
 * take is offered again.
 */
@ExperimentalSansIoApi
@SubclassOptInRequired(InternalSansIoApi::class)
public interface UploadSource {
    /** The next step to offer, or [UploadStep.Nothing]. The same step is answered until it is [taken]. */
    public fun next(): UploadStep

    /** The connection took the step [next] answered: it is the connection's now (a piece is closed by it) and the next is offered. */
    public fun taken()

    /** The connection had no room for the step [next] answered: it is offered again later. */
    public fun refused()

    public companion object {
        /** The upload of a call that uploads nothing, or is not replayed. */
        public val None: UploadSource =
            object : UploadSource {
                override fun next(): UploadStep = UploadStep.Nothing

                override fun taken() = Unit

                override fun refused() = Unit

                override fun toString(): String = "UploadSource.None"
            }
    }
}

/**
 * The content a recorded call uploaded, as a replay gives it back: the pieces and the end the recording holds for the call at place
 * [seq] of [session], added by the replay as the turns they were recorded in come ([CallParts.withUpload]). What the connection
 * takes is kept again in [session]'s own recording (the replay's), so a recording made of the replay holds the content too.
 */
@ExperimentalSansIoApi
public class RecordedUpload(
    private val session: Session,
    private val seq: Seq,
) : UploadSource {
    private val queue = ArrayDeque<Offered>()
    private var steps = 0

    private class Offered(
        val step: UploadStep,
        val keep: ByteSegments,
    )

    override fun next(): UploadStep = queue.firstOrNull()?.step ?: UploadStep.Nothing

    override fun refused() {
        val head = queue.firstOrNull()?.step ?: return
        session.uploadRefused(
            seq,
            steps,
            if (head is UploadStep.Piece) {
                head.bytes.size.inWholeBytes
                    .toInt()
            } else {
                -1
            },
        )
    }

    override fun taken() {
        val offered = queue.removeFirstOrNull() ?: return
        steps++
        when (val step = offered.step) {
            is UploadStep.Piece -> session.uploadSent(seq, offered.keep)
            is UploadStep.End -> session.uploadEnded(seq, step.trailers)
            UploadStep.Nothing -> Unit
        }
    }

    /** Adds [piece], owned by this until the connection takes it; [close] gives back what is not taken. */
    public fun piece(piece: ByteSegments) {
        // The connection closes what it takes: the copy that is kept again is made now.
        queue.addLast(Offered(UploadStep.Piece(piece), session.uploadCopy(piece)))
    }

    /** Adds the end of the content, with [trailers] (valid until [close]). */
    public fun end(trailers: Fields) {
        queue.addLast(Offered(UploadStep.End(trailers), EMPTY))
    }

    /** Gives back every piece the connection never took. */
    public fun close() {
        for (o in queue) {
            val step = o.step
            if (step is UploadStep.Piece) step.bytes.close()
            session.uploadDropped(o.keep)
        }
        queue.clear()
    }

    override fun toString(): String = "RecordedUpload(${queue.size} steps)"

    private companion object {
        val EMPTY: ByteSegments = byteSegmentsOf(0L)
    }
}
