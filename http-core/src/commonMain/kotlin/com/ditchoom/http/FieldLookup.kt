package com.ditchoom.http

import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

/**
 * [Fields] that compare a name without building it. A parser's view implements it, so a lookup over parsed fields
 * allocates nothing even for names it does not know.
 */
@ExperimentalHttpApi
public interface NamedFields : Fields {
    /** Whether the name at [index] is [name], compared without case. */
    public fun nameIs(
        index: Int,
        name: FieldName,
    ): Boolean
}

/** Whether the name at [index] is [name], compared without case. */
@ExperimentalHttpApi
public fun Fields.nameIs(
    index: Int,
    name: FieldName,
): Boolean = if (this is NamedFields) nameIs(index, name) else name(index).text.equals(name.text, ignoreCase = true)

/** The first field named [name]: [found] gets its index, else [absent] runs. */
@ExperimentalHttpApi
public inline fun <R> Fields.first(
    name: FieldName,
    found: (index: Int) -> R,
    absent: () -> R,
): R {
    for (i in 0 until size) if (nameIs(i, name)) return found(i)
    return absent()
}

/** Runs [action] for the index of every field named [name], in order. */
@ExperimentalHttpApi
public inline fun Fields.forEachNamed(
    name: FieldName,
    action: (index: Int) -> Unit,
) {
    for (i in 0 until size) if (nameIs(i, name)) action(i)
}

/** How many fields are named [name]. */
@ExperimentalHttpApi
public fun Fields.count(name: FieldName): Int {
    var n = 0
    for (i in 0 until size) if (nameIs(i, name)) n++
    return n
}

/** The value at [index] as text, one char per octet (ISO-8859-1, so no octet is lost). Allocates the string. */
@ExperimentalHttpApi
public fun Fields.valueText(index: Int): String {
    val value = value(index)
    return latin1Of(value, value.position(), value.limit())
}
