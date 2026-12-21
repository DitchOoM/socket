package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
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
