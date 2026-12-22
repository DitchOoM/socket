package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.sansio.FieldIndexOutOfRange
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.FieldsWriter

/**
 * Fields this side builds and owns: a request it sends, a response it answers, trailers. Every value is validated as it
 * is added and copied into one arena from [factory], so the list holds no reference to what it was given. Confined: one
 * writer at a time.
 */
@ExperimentalHttpApi
public class FieldList(
    private val factory: BufferFactory,
) : Fields,
    FieldsWriter {
    // The names' text: a FieldName stored in a list would be boxed, one object per field added.
    private val names = ArrayList<String>()
    private var starts = IntArray(8)
    private var ends = IntArray(8)

    @PublishedApi internal var arena: PlatformBuffer = factory.allocate(256.bytes)

    override val size: Int get() = names.size

    override fun name(index: Int): FieldName {
        if (index !in 0 until names.size) throw FieldIndexOutOfRange(index, names.size)
        return FieldName(names[index])
    }

    /** The value at [index], a view of this list's own bytes. */
    override fun value(index: Int): ReadBuffer {
        if (index !in 0 until names.size) throw FieldIndexOutOfRange(index, names.size)
        return viewOf(arena, starts[index], ends[index])
    }

    /**
     * Adds [name] with the text [value]: HTAB, SP and visible ASCII, no whitespace at either end.
     *
     * @throws InvalidSyntax when [name] is not a token or [value] is not a field value.
     */
    override fun add(
        name: FieldName,
        value: CharSequence,
    ) {
        checkField(name, value)
        val start = reserve(value.length)
        for (c in value) arena.writeByte(c.code.toByte())
        append(name, start)
    }

    /**
     * Adds [name] with the octets of [value], position to limit, copied (HTAB, SP, VCHAR and obs-text; no whitespace at
     * either end). [value]'s position is not moved.
     *
     * @throws InvalidSyntax when [name] is not a token or [value] is not a field value.
     */
    override fun addBinary(
        name: FieldName,
        value: ReadBuffer,
    ) {
        checkName(name)
        val from = value.position()
        FieldRules.checkValue(value, from, from + value.remaining()).requireSyntax()
        val start = reserve(value.remaining())
        // A view of the caller's value holds a share of its run if it is pooled: given back once copied.
        val view = value.slice()
        try {
            arena.write(view)
        } finally {
            view.freeIfNeeded()
        }
        append(name, start)
    }

    /** Gives the arena back to the factory it came from; the list is not read or written after. */
    public fun release() {
        arena.freeIfNeeded()
    }

    /** Removes every field, keeping the storage for the next head: a pooled exchange reuses one list. */
    public fun clear() {
        names.clear()
        arena.position(0)
        arena.setLimit(arena.capacity)
    }

    /** Removes every field after the first [count]: what was added for one attempt, before the next adds its own. */
    @InternalHttpApi
    public fun keepFirst(count: Int) {
        while (names.size > count) names.removeAt(names.size - 1)
        arena.setLimit(arena.capacity)
        arena.position(if (names.isEmpty()) 0 else ends[names.size - 1])
    }

    /** Where the value at [index] starts in [arena]. */
    @PublishedApi
    internal fun valueStart(index: Int): Int {
        if (index !in 0 until names.size) throw FieldIndexOutOfRange(index, names.size)
        return starts[index]
    }

    /** Where the value at [index] ends in [arena]. */
    @PublishedApi
    internal fun valueEnd(index: Int): Int = ends[index]

    override fun toString(): String = "FieldList(size=$size)"

    private fun reserve(length: Int): Int {
        val used = arena.position()
        if (arena.limit() - used < length) {
            val grown = factory.allocate((maxOf(arena.capacity * 2, used + length)).bytes)
            arena.position(0)
            arena.setLimit(used)
            grown.write(arena)
            arena = grown
        }
        return arena.position()
    }

    private fun append(
        name: FieldName,
        start: Int,
    ) {
        val index = names.size
        if (index == starts.size) {
            starts = starts.copyOf(index * 2)
            ends = ends.copyOf(index * 2)
        }
        starts[index] = start
        ends[index] = arena.position()
        names.add(name.text)
    }
}

/**
 * What [FieldList.add] checks of [name] and the text [value], with nothing stored.
 *
 * @throws InvalidSyntax when [name] is not a token or [value] is not a field value.
 */
@InternalHttpApi
public fun checkField(
    name: FieldName,
    value: CharSequence,
) {
    checkName(name)
    FieldRules.checkValue(value).requireSyntax()
}

/**
 * What [FieldList.addBinary] checks of [name] and the octets of [value] at `[from, to)`, with nothing stored. The one
 * check every version's writer makes of a field it is about to send.
 *
 * @throws InvalidSyntax when [name] is not a token or the octets are not a field value.
 */
@InternalHttpApi
public fun checkField(
    name: FieldName,
    value: ReadBuffer,
    from: Int,
    to: Int,
) {
    checkName(name)
    FieldRules.checkValue(value, from, to).requireSyntax()
}

private fun checkName(name: FieldName) {
    FieldRules.checkName(name.text, NameCase.Any).requireSyntax()
}
