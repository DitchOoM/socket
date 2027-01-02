package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.FieldList
import com.ditchoom.http.NamedFields
import com.ditchoom.http.latin1Of
import com.ditchoom.http.viewOf
import com.ditchoom.sansio.FieldName

/**
 * The fields of one head as octets, kept past the connection's own copy in memory that is used again for the next head: a client keeps every
 * success's head this way for the rare content that is cut after it, and allocates nothing for the others. [fields] makes what a caller gets.
 */
internal class HeadOctets(
    private val factory: BufferFactory,
) {
    private var arena: PlatformBuffer = factory.allocate(INITIAL.bytes)
    private var lengths = LongArray(INITIAL_FIELDS)
    private var count = 0

    /** Keeps [from], in place of what was kept. */
    fun keep(from: NamedFields) {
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
    fun fields(memory: BufferFactory): FieldList {
        val list = FieldList(memory)
        var at = 0
        for (i in 0 until count) {
            val name = (lengths[i] ushr Int.SIZE_BITS).toInt()
            val value = lengths[i].toInt()
            list.addBinary(FieldName(latin1Of(arena, at, at + name)), viewOf(arena, at + name, at + name + value))
            at += name + value
        }
        return list
    }

    /** Gives the memory back; nothing is kept or read after. */
    fun release() {
        arena.freeIfNeeded()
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
