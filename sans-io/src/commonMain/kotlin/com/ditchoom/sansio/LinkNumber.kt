package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/**
 * Which of a session's links: the first one opened is 1, and each link opened after it is one more. No two links of a session have the
 * same number, whatever became of them. A session that leaves a link and dials again at once has two open for a moment, the old one
 * still saying its last word: the number says whose bytes, turn and end a fact is about.
 */
@ExperimentalSansIoApi
@JvmInline
public value class LinkNumber internal constructor(
    public val raw: Int,
) : Comparable<LinkNumber> {
    override fun compareTo(other: LinkNumber): Int = raw.compareTo(other.raw)

    override fun toString(): String = raw.toString()
}

/** A fact of a replay recording about one link of its session: [link] says which. */
@ExperimentalSansIoApi
public sealed interface LinkFact : ReplayTraced {
    public val link: LinkNumber
}
