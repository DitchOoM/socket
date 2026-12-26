@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.utf8Size
import com.ditchoom.buffer.writeText
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.NamedFields
import com.ditchoom.http.viewOf
import com.ditchoom.sansio.FieldIndexOutOfRange
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/*
 * The edge between the public field shapes (com.ditchoom.http.Fields over bytes) and the QPACK codec's own [QpackHeaderField], which
 * stays internal to this module. A public value is converted once, where it enters or leaves the codec: nothing past this file
 * names both.
 */

/** [this] as the codec's field list, the names and the UTF-8 text of the values. A value that is not UTF-8 is a field the peer could not read. */
internal fun Fields.toQpack(): List<QpackHeaderField> {
    if (size == 0) return emptyList()
    return ArrayList<QpackHeaderField>(size).also { addQpackTo(it) }
}

/** [toQpack] added to [out], which a head sizes for its pseudo-header fields and these, so the head's list is built once. */
internal fun Fields.addQpackTo(out: MutableList<QpackHeaderField>) {
    for (i in 0 until size) {
        val name = name(i).text
        // The value's own view, read in place and put back where it was: a view of the field's bytes is made per call, and a Fields
        // that lent one shared view would be left as found. A slice of it here was a second object per field.
        val view = value(i)
        val start = view.position()
        val text =
            try {
                view.readText(view.remaining(), Utf8.Strict)
            } catch (_: MalformedTextException) {
                throw Http3StreamException(
                    Http3Violation.Fields.InvalidFieldValue(name, Http3Violation.Fields.FieldValueFault.ForbiddenCharacter),
                )
            } finally {
                view.position(start)
            }
        out.add(QpackHeaderField(name, text))
    }
}

/**
 * The regular fields of a decoded [section] (the pseudo-header fields left out), copied into one arena of [factory] so they
 * outlive the section. The copy is released by [H3Fields.release], which the response, request or offer holding it calls when it
 * ends: a pooled factory gets the arena back.
 */
internal fun fieldsOfSection(
    factory: BufferFactory,
    section: List<QpackHeaderField>,
): H3Fields {
    var count = 0
    var total = 0
    for (field in section) {
        if (field.name.startsWith(':')) continue
        count++
        total += field.value.utf8Size()
    }
    if (count == 0) return H3Fields.None
    val names = Array(count) { "" }
    // Start and end of each value, interleaved: one array, not two.
    val spans = IntArray(count * 2)
    val arena = factory.allocate(total.bytes)
    var at = 0
    for (field in section) {
        if (field.name.startsWith(':')) continue
        names[at] = field.name
        spans[at * 2] = arena.position()
        arena.writeText(field.value, Utf8.Strict)
        spans[at * 2 + 1] = arena.position()
        at++
    }
    arena.resetForRead()
    return H3Fields.Held(names, spans, count, arena)
}

/** The fields of a received head or trailing section, valid until [release]; what a `Fields` of HTTP/3's public shapes is. */
internal sealed interface H3Fields : NamedFields {
    /** Gives the arena back to its factory. Once. */
    fun release()

    /** No fields: nothing to give back. */
    data object None : H3Fields {
        override val size: Int get() = 0

        override fun name(index: Int): FieldName = throw FieldIndexOutOfRange(index, 0)

        override fun value(index: Int): ReadBuffer = throw FieldIndexOutOfRange(index, 0)

        override fun nameIs(
            index: Int,
            name: FieldName,
        ): Boolean = throw FieldIndexOutOfRange(index, 0)

        override fun release() = Unit

        override fun toString(): String = "Fields.Empty"
    }

    class Held(
        private val names: Array<String>,
        private val spans: IntArray,
        private val count: Int,
        @PublishedApi internal val arena: PlatformBuffer,
    ) : H3Fields {
        private val released = AtomicInt(0)

        override val size: Int get() = count

        override fun name(index: Int): FieldName {
            if (index !in 0 until count) throw FieldIndexOutOfRange(index, count)
            return FieldName(names[index])
        }

        override fun value(index: Int): ReadBuffer {
            if (index !in 0 until count) throw FieldIndexOutOfRange(index, count)
            // A view of the raw bytes, as FieldList's: a slice of the pooled arena itself would keep the arena out of its pool until the slice is released.
            return viewOf(arena, spans[index * 2], spans[index * 2 + 1])
        }

        override fun nameIs(
            index: Int,
            name: FieldName,
        ): Boolean {
            if (index !in 0 until count) throw FieldIndexOutOfRange(index, count)
            return names[index].equals(name.text, ignoreCase = true)
        }

        /** Where the value at [index] starts in [arena]. */
        fun valueStart(index: Int): Int {
            if (index !in 0 until count) throw FieldIndexOutOfRange(index, count)
            return spans[index * 2]
        }

        /** Where the value at [index] ends in [arena]. */
        fun valueEnd(index: Int): Int = spans[index * 2 + 1]

        override fun release() {
            if (released.compareAndSet(0, 1)) arena.freeIfNeeded()
        }

        override fun toString(): String = "Fields(size=$size)"
    }
}

/**
 * The value at [index] of [this] as `[from, to)` of a buffer, read in place: no slice is made of the arena. The buffer's position and
 * limit must be left as they are.
 */
internal inline fun <R> H3Fields.valueOctets(
    index: Int,
    read: (buffer: ReadBuffer, from: Int, to: Int) -> R,
): R =
    when (this) {
        H3Fields.None -> throw FieldIndexOutOfRange(index, 0)
        is H3Fields.Held -> read(arena, valueStart(index), valueEnd(index))
    }

/** A wire value as the typed [make] builds it, or the message error of a value that is not one. */
internal inline fun <T> typed(
    name: String,
    make: () -> T,
): T =
    try {
        make()
    } catch (_: InvalidSyntax) {
        throw Http3StreamException(Http3Violation.Fields.InvalidFieldValue(name, Http3Violation.Fields.FieldValueFault.ForbiddenCharacter))
    }
