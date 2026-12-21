package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

/*
 * The edge between the public field shapes (com.ditchoom.http.Fields over bytes) and the QPACK codec's own [QpackHeaderField], which
 * stays internal to this module. A public value is converted once, where it enters or leaves the codec: nothing past this file
 * names both.
 */

/** [this] as the codec's field list, the names and the UTF-8 text of the values. A value that is not UTF-8 is a field the peer could not read. */
internal fun Fields.toQpack(): List<QpackHeaderField> {
    if (size == 0) return emptyList()
    val out = ArrayList<QpackHeaderField>(size)
    for (i in 0 until size) {
        val name = name(i).text
        val view = value(i).slice()
        val text =
            try {
                view.readText(view.remaining(), Utf8.Strict)
            } catch (_: MalformedTextException) {
                throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.ForbiddenCharacter))
            } finally {
                view.freeIfNeeded()
            }
        out.add(QpackHeaderField(name, text))
    }
    return out
}

/**
 * The regular fields of a decoded [section] (the pseudo-header fields left out) as [Fields], copied into one arena of [factory] so
 * they outlive the section.
 */
internal fun fieldsOfSection(
    factory: BufferFactory,
    section: List<QpackHeaderField>,
): Fields {
    val list = FieldList(factory)
    for (field in section) {
        if (field.name.startsWith(':')) continue
        try {
            if (field.value.all { it.code < 0x80 }) {
                list.add(FieldName(field.name), field.value)
            } else {
                val bytes = factory.allocate((field.value.length * 3).bytes)
                try {
                    bytes.writeText(field.value, Utf8.Strict)
                    bytes.resetForRead()
                    list.addBinary(FieldName(field.name), bytes)
                } finally {
                    bytes.freeIfNeeded()
                }
            }
        } catch (_: InvalidSyntax) {
            throw Http3StreamException(Http3Fault.InvalidFieldValue(field.name, Http3Fault.FieldValueFault.ForbiddenCharacter))
        }
    }
    return if (list.size == 0) Fields.Empty else list
}

/** A wire value as the typed [make] builds it, or the message error of a value that is not one. */
internal inline fun <T> typed(
    name: String,
    make: () -> T,
): T =
    try {
        make()
    } catch (_: InvalidSyntax) {
        throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.ForbiddenCharacter))
    }
