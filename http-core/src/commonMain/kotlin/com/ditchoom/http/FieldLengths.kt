package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer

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
