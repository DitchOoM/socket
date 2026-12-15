package com.ditchoom.sansio

/** One named value of a [Target]'s query or a message's [Headers]: its [name] is shown, its [value] is as the [Disclosure] decided. */
@ExperimentalSansIoApi
public class Field internal constructor(
    public val name: Shown,
    public val value: Part,
) {
    override fun equals(other: Any?): Boolean = other is Field && other.name == name && other.value == value

    override fun hashCode(): Int = 31 * name.hashCode() + value.hashCode()
}

/**
 * Where a request goes: host, path and query, made by [Disclosure.target]. The host and the path are shown; the query's
 * names are shown and its values are as the disclosure decided, so printing a target cannot print a hidden value.
 */
@ExperimentalSansIoApi
public class Target internal constructor(
    public val verb: Shown,
    public val host: Shown,
    public val path: Shown,
    public val query: List<Field>,
) {
    override fun equals(other: Any?): Boolean =
        other is Target && other.verb == verb && other.host == host && other.path == path && other.query == query

    override fun hashCode(): Int = 31 * (31 * (31 * verb.hashCode() + host.hashCode()) + path.hashCode()) + query.hashCode()

    override fun toString(): String = StringBuilder().also { appendTo(it) }.toString()
}

/** The header fields of a message, made by [Disclosure.headers]: names shown, values as the disclosure decided. */
@ExperimentalSansIoApi
public class Headers internal constructor(
    public val fields: List<Field>,
) {
    override fun equals(other: Any?): Boolean = other is Headers && other.fields == fields

    override fun hashCode(): Int = fields.hashCode()

    override fun toString(): String = StringBuilder().also { appendTo(it) }.toString()
}
