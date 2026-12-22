package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.sansio.FieldName

/** How long a name and a value are that [NamedFields.copyTo] wrote, one after the other. */
@InternalHttpApi
@kotlin.jvm.JvmInline
public value class FieldLengths private constructor(
    private val packed: Long,
) {
    public val name: Int get() = (packed ushr Int.SIZE_BITS).toInt()
    public val value: Int get() = packed.toInt()

    public companion object {
        public fun of(
            name: Int,
            value: Int,
        ): FieldLengths = FieldLengths((name.toLong() shl Int.SIZE_BITS) or value.toLong())
    }
}

/**
 * The fields of one head as octets, kept past the connection's own copy in memory that is used again for the next head: a client keeps every
 * success's head this way for the rare content that is cut after it, and allocates nothing for the others. [fields] makes what a caller gets.
 */
@InternalHttpApi
public class HeadOctets(
    private val factory: BufferFactory,
) {
    private var arena: PlatformBuffer = factory.allocate(INITIAL.bytes)
    private var lengths = LongArray(INITIAL_FIELDS)
    private var count = 0

    /** Keeps [from], in place of what was kept. */
    public fun keep(from: NamedFields) {
        arena.position(0)
        arena.setLimit(arena.capacity)
        count = from.size
        if (count > lengths.size) lengths = LongArray(count)
        for (i in 0 until count) {
            val needed = from.octets(i)
            if (arena.remaining() < needed) grow(needed)
            val wrote = from.copyTo(i, arena)
            lengths[i] = (wrote.name.toLong() shl Int.SIZE_BITS) or wrote.value.toLong()
        }
    }

    /** What is kept, as fields in memory from [memory]. */
    public fun fields(memory: BufferFactory): FieldList {
        val list = FieldList(memory)
        var at = 0
        for (i in 0 until count) {
            val name = (lengths[i] ushr Int.SIZE_BITS).toInt()
            val value = lengths[i].toInt()
            list.addBinary(FieldName(latin1Of(arena, at, at + name)), view(at + name, at + name + value))
            at += name + value
        }
        return list
    }

    /** Gives the memory back; nothing is kept or read after. */
    public fun release() {
        arena.freeIfNeeded()
    }

    private fun view(
        from: Int,
        to: Int,
    ): ReadBuffer {
        val written = arena.position()
        arena.position(from)
        arena.setLimit(to)
        val view = arena.slice()
        arena.setLimit(arena.capacity)
        arena.position(written)
        return view
    }

    private fun grow(needed: Int) {
        val used = arena.position()
        val grown = factory.allocate(maxOf(arena.capacity * 2, used + needed).bytes)
        grown.write(arena, 0, used)
        arena.freeIfNeeded()
        arena = grown
    }

    private companion object {
        const val INITIAL = 512
        const val INITIAL_FIELDS = 32
    }
}

/** Writes the ASCII text of [name] and the octets of [from] at `[start, end)` into [to]: what a parser's [NamedFields.copyTo] does for a name it knows. */
@InternalHttpApi
public fun copyField(
    name: String,
    from: ReadBuffer,
    start: Int,
    end: Int,
    to: WriteBuffer,
): FieldLengths {
    for (c in name) to.writeByte(c.code.toByte())
    to.write(from, start, end - start)
    return FieldLengths.of(name.length, end - start)
}

/** As [copyField], for a name that is octets of [from] too, at `[nameStart, nameEnd)`. */
@InternalHttpApi
public fun copyField(
    from: ReadBuffer,
    nameStart: Int,
    nameEnd: Int,
    start: Int,
    end: Int,
    to: WriteBuffer,
): FieldLengths {
    for (i in nameStart until nameEnd) to.writeByte(Syntax.lower(from[i].toInt() and 0xFF).toByte())
    to.write(from, start, end - start)
    return FieldLengths.of(nameEnd - nameStart, end - start)
}
