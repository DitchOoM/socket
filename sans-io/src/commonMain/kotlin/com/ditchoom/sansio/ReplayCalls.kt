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
    private val parts = ArrayList<ByteSegments>(2)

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
        val copy = memory.allocate(text.utf8Size().bytes)
        copy.writeText(text)
        copy.resetForRead()
        parts.add(byteSegmentsOfChunk(copy))
        return this
    }

    /** The remaining bytes of [bytes] as a part, copied; [bytes] do not move. */
    public fun content(bytes: ReadBuffer): CallBuilder {
        parts.add(room.copy(bytes, bytes.position(), bytes.remaining()))
        return this
    }

    internal fun build(): CallParts = if (kind.isEmpty()) CallParts.None else CallParts(kind, numbers, parts)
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
    private val parts: List<ByteSegments>,
    /** What a replay gives the content the call uploads: [UploadSource.None] for a call that is recorded, or uploads nothing. */
    public val upload: UploadSource = UploadSource.None,
    private val owner: Owner = Owner.Owns,
) {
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
    public fun withUpload(upload: UploadSource): CallParts = CallParts(kind, numbers, parts, upload, Owner.Shares)

    /** How many numbers the call has. */
    public val numberCount: Int get() = numbers.size

    /** The call's [index]th number. */
    public fun number(index: Int): Long = numbers[index]

    /** How many byte parts the call has. */
    public val partCount: Int get() = parts.size

    /** The size of byte part [index]. */
    public fun partSize(index: Int): Int = parts[index].size.inWholeBytes.toInt()

    /** Writes byte part [index] to [out]. */
    public fun writePartTo(
        index: Int,
        out: WriteBuffer,
    ) {
        parts[index].forEachRun { out.write(it, it.position(), it.remaining()) }
    }

    /** Byte part [index] read as UTF-8 text. */
    public fun textOf(index: Int): String {
        var text = ""
        parts[index].forEachRun { text += it.readText(it.remaining()) }
        return text
    }

    /** What the parts hold, in the budget. */
    internal val held: ByteCount get() = parts.sumOf { it.size.inWholeBytes }.bytes

    internal fun release() {
        if (owner === Owner.Owns && freed.compareAndSet(expectedValue = false, newValue = true)) for (part in parts) part.close()
    }

    /** The kind and the sizes: never the bytes, the numbers or the text. */
    override fun toString(): String = "CallParts($kind, ${numbers.size} numbers, ${parts.size} parts, ${held.inWholeBytes} B)"

    public companion object {
        /** A call that did not say what it was: a recording that has one cannot be replayed past it. */
        public val None: CallParts = CallParts("", emptyList(), emptyList())
    }
}
