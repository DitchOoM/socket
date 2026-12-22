package com.ditchoom.sansio

/**
 * Which link each fact of a file is about, as [RecordingReader] reads them. From format 6 on the file says it, and one that names a link
 * its session has not opened, or opens one out of turn, is damaged. A file of format 5 does not: it has one link at a time, so a
 * fact is about the link its session opened last.
 */
internal class RecordingLinks(
    private val format: Int,
) {
    /** How many links each session has opened so far. */
    private val opened = HashMap<Where.Session, Int>()

    /** The link of a fact of [kind] of the session [at]; [c] stands where the file says it. */
    fun of(
        c: Cursor,
        at: Where.Session,
        kind: Int,
    ): LinkNumber {
        val before = opened[at] ?: 0
        val opens = kind == FactKind.LINK_OPENED
        val last = if (opens) before + 1 else before
        val number = if (format < NUMBERED) last else c.int()
        if (last == 0) throw Damage("a fact of kind $kind before any link opened")
        if (opens && number != last) throw Damage("link $number opened after $before links")
        if (number !in 1..last) throw Damage("a fact of link $number after $before links opened")
        if (opens) opened[at] = number
        return LinkNumber(number)
    }

    private companion object {
        /** The first format whose facts say their link. */
        const val NUMBERED = 6
    }
}
