package com.ditchoom.sansio

/**
 * What a link is, of bytes or of datagrams, as whoever runs over it can read: which [rung] of a chain it is, and keyed facts ([LinkKey]). It is
 * built once, when the link opens, and handed up through the layers, each of which can add what it knows ([with]). A fact a link does not
 * state answers its [LinkKey.unsaid] value, so a read is never null and a new fact never breaks a link that was written before it existed.
 * Read it when a protocol starts, not per message.
 *
 * A transport implementer starts from [ByteStream] or [Nothing]; what a link can add arrives as a new fact.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public class LinkInfo private constructor(
    /** Which rung of a chain this link is, reported as [SessionState.Live]. */
    public val rung: RungName,
    private val facts: Array<LinkKey<*>>,
    private val values: Array<Any>,
) {
    /** What this link says of [fact], or the fact's own [LinkKey.unsaid] when it says nothing. */
    @Suppress("UNCHECKED_CAST")
    public operator fun <T : Any> get(fact: LinkKey<T>): T {
        for (i in facts.indices) if (facts[i] === fact) return values[i] as T
        return fact.unsaid
    }

    /** This link, named [name]. */
    public fun withRung(name: RungName): LinkInfo = LinkInfo(name, facts, values)

    /** This link, which says [value] of [fact], in place of what it said of it before. */
    public fun <T : Any> with(
        fact: LinkKey<T>,
        value: T,
    ): LinkInfo {
        for (i in facts.indices) if (facts[i] === fact) return LinkInfo(rung, facts, values.copyOf().also { it[i] = value })
        return LinkInfo(rung, arrayOf(*facts, fact), arrayOf(*values, value))
    }

    override fun toString(): String =
        facts.indices.joinToString(separator = "", prefix = "LinkInfo(${rung.text}", postfix = ")") { ", ${facts[it].name}=${values[it]}" }

    @ExperimentalSansIoApi
    public companion object {
        /** An ordered byte stream with no message marks and no capabilities, the [RungName.Single] rung. */
        public val ByteStream: LinkInfo = LinkInfo(RungName.Single, emptyArray(), emptyArray())

        /** A link that states nothing about itself: every read answers the fact's unsaid value. */
        public val Nothing: LinkInfo = LinkInfo(RungName.Single, emptyArray(), emptyArray())
    }
}

/**
 * One kind of statement a link can make about itself: its [name] (for diagnostics) and what a link that says nothing means by it, [unsaid].
 * A fact is known by its identity: make it once and share the one object.
 */
@ExperimentalSansIoApi
public class LinkKey<T : Any>(
    public val name: String,
    public val unsaid: T,
)
