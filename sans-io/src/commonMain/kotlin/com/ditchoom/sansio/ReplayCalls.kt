@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.utf8Size
import com.ditchoom.buffer.writeText
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * Where an [Op] puts its call, when it saves itself ([Op.save]): a kind, numbers, and parts of bytes, in the order it will read
 * them back. What it saves is real data (targets, fields, content), so it is kept as bytes in the recording's budget and never
 * printed.
 *
 * ```
 * override fun save(into: CallBuilder) {
 *     val _ = into.kind("publish").number(qos.toLong()).text(topic).content(payload)
 * }
 * ```
 */
@ExperimentalSansIoApi
public class CallBuilder internal constructor(
    private val memory: BufferFactory,
    private val room: Replaying.On,
) {
    private var kind = ""
    private val numbers = ArrayList<Long>(2)
    private val parts = ArrayList<Part>(2)

    private sealed interface Part {
        /** Written by [build], next to the other texts of the call: one cell holds them all. */
        class Text(
            val text: String,
        ) : Part

        class Copied(
            val bytes: ByteSegments,
        ) : Part
    }

    /** What kind of call this is, as the protocol's session will name it: a constant, never data. */
    public fun kind(name: String): CallBuilder {
        kind = name
        return this
    }

    /** A number of the call (a QoS, a stream id). */
    public fun number(value: Long): CallBuilder {
        numbers.add(value)
        return this
    }

    /** [text] as a part: its UTF-8 bytes, copied into the recording's memory. */
    public fun text(text: String): CallBuilder {
        parts.add(Part.Text(text))
        return this
    }

    /** The remaining bytes of [bytes] as a part, copied; [bytes] do not move. */
    public fun content(bytes: ReadBuffer): CallBuilder {
        parts.add(Part.Copied(room.copy(bytes, bytes.position(), bytes.remaining())))
        return this
    }

    /** The call as it was said. One that did not say its [kind] is [CallParts.None]: what was copied of it goes back. */
    internal fun build(): CallParts {
        val copied = parts.mapNotNull { if (it is Part.Copied) it.bytes else null }
        if (kind.isEmpty()) {
            for (bytes in copied) bytes.close()
            return CallParts.None
        }
        val texts = texts()
        var from = 0
        val said =
            parts.map { part ->
                when (part) {
                    is Part.Copied ->
                        CallPart(
                            part.bytes,
                            0,
                            part.bytes.size.inWholeBytes
                                .toInt(),
                        )
                    is Part.Text -> CallPart(texts, from, part.text.utf8Size()).also { from += it.size }
                }
            }
        return CallParts(kind, numbers, said, if (texts == EMPTY) copied else copied + texts, UploadSource.None, CallParts.Owner.Owns)
    }

    /** All the texts, one after the other, in one cell. */
    private fun texts(): ByteSegments {
        val size = parts.sumOf { if (it is Part.Text) it.text.utf8Size() else 0 }
        if (size == 0) return EMPTY
        val cell = memory.room(size)
        for (part in parts) if (part is Part.Text) cell.writeText(part.text)
        cell.resetForRead()
        return byteSegmentsOfChunk(cell)
    }
}

/** One part of a call: [size] bytes of [memory], a single run, from [from] of it. Parts may lie next to each other in the same memory. */
internal class CallPart(
    val memory: ByteSegments,
    val from: Int,
    val size: Int,
) {
    inline fun read(block: (bytes: ReadBuffer, at: Int) -> Unit) {
        if (size > 0) memory.forEachRun { block(it, it.position() + from) }
    }
}

/**
 * What an app asked of its session: a [kind], numbers, and parts of bytes. Holds copies (real data) in the recording's
 * memory, given back with the fact that holds them. Prints only its kind and sizes.
 */
@ExperimentalSansIoApi
public class CallParts internal constructor(
    /** What kind of call: the name its [Op.save] gave. Empty for [None]. */
    public val kind: String,
    private val numbers: List<Long>,
    private val parts: List<CallPart>,
    /** What the parts lie in, each once. */
    private val memory: List<ByteSegments>,
    /** What a replay gives the content the call uploads: [UploadSource.None] for a call that is recorded, or uploads nothing. */
    public val upload: UploadSource,
    private val owner: Owner,
) {
    /** A call whose [parts] each have memory of their own, one run. */
    internal constructor(kind: String, numbers: List<Long>, parts: List<ByteSegments>) :
        this(kind, numbers, parts.map { CallPart(it, 0, it.size.inWholeBytes.toInt()) }, parts, UploadSource.None, Owner.Owns)

    /** The memory the parts keep from their factory. */
    internal val pinned: Long = memory.sumOf { it.pinned() }

    private val freed = AtomicBoolean(false)

    /** Whether this call gives its parts back on [release]: a [withUpload] view only shares them. */
    internal sealed interface Owner {
        object Owns : Owner

        object Shares : Owner
    }

    /**
     * This call as a replay plays it: the same kind, numbers and parts (shared: the original still owns and releases them), and
     * [upload] as the content it uploads.
     */
    public fun withUpload(upload: UploadSource): CallParts = CallParts(kind, numbers, parts, memory, upload, Owner.Shares)

    /** How many numbers the call has. */
    public val numberCount: Int get() = numbers.size

    /** The call's [index]th number. */
    public fun number(index: Int): Long = numbers[index]

    /** How many byte parts the call has. */
    public val partCount: Int get() = parts.size

    /** The size of byte part [index]. */
    public fun partSize(index: Int): Int = parts[index].size

    /** Writes byte part [index] to [out]. */
    public fun writePartTo(
        index: Int,
        out: WriteBuffer,
    ) {
        val part = parts[index]
        part.read { bytes, at -> out.write(bytes, at, part.size) }
    }

    /** Byte part [index] read as UTF-8 text. */
    public fun textOf(index: Int): String {
        val part = parts[index]
        part.read { bytes, at ->
            bytes.position(at)
            return bytes.readText(part.size)
        }
        return ""
    }

    /** What the parts hold, in the budget. */
    internal val held: ByteCount get() = parts.sumOf { it.size.toLong() }.bytes

    internal fun release() {
        if (owner === Owner.Owns && freed.compareAndSet(expectedValue = false, newValue = true)) for (bytes in memory) bytes.close()
    }

    /** The kind and the sizes: never the bytes, the numbers or the text. */
    override fun toString(): String = "CallParts($kind, ${numbers.size} numbers, ${parts.size} parts, ${held.inWholeBytes} B)"

    public companion object {
        /** A call that did not say what it was: a recording that has one cannot be replayed past it. */
        public val None: CallParts = CallParts("", emptyList(), emptyList<ByteSegments>())
    }
}
