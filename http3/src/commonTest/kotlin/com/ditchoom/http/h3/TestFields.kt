package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

/** [pairs] as the public field shape, for a request or response a test builds. */
fun fieldsOf(vararg pairs: Pair<String, String>): Fields {
    val list = FieldList(BufferFactory.managed())
    for ((name, value) in pairs) list.add(FieldName(name), value)
    return list
}

/** These fields as name and text pairs, for assertions. */
fun Fields.pairs(): List<Pair<String, String>> =
    (0 until size).map { i ->
        val view = value(i).slice()
        name(i).text to view.readText(view.remaining(), Utf8.Strict)
    }

/** The text of the first field named [name], or null when there is none. */
fun Fields.text(name: String): String? = pairs().firstOrNull { it.first == name }?.second

/**
 * [pairs] as fields with NO validation of their own, as a custom [Fields] a caller wrote could be: the rules HTTP/3 enforces
 * when it sends (lower-case names, no control characters in a value) are tested through it, since [FieldList] refuses most of those.
 */
fun rawFieldsOf(vararg pairs: Pair<String, String>): Fields =
    object : Fields {
        override val size: Int get() = pairs.size

        override fun name(index: Int): FieldName = FieldName(pairs[index].first)

        override fun value(index: Int): ReadBuffer {
            val text = pairs[index].second
            val buffer = BufferFactory.managed().allocate((text.length * 3).coerceAtLeast(1).bytes)
            buffer.writeText(text, Utf8.Strict)
            buffer.resetForRead()
            return buffer
        }
    }

/** The codec's field list as the public field shape. */
fun List<QpackHeaderField>.asFields(): Fields = fieldsOf(*map { it.name to it.value }.toTypedArray())
