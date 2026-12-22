package com.ditchoom.quic.quiche.core.path

/** What quiche holds of a path; [number] is what quiche.h has `quiche_conn_path_state` answer for it. */
internal enum class PathStanding(
    val number: Int,
) {
    /** Quiche reports no path for it. */
    NoPath(0),

    /** No path, and no room for another one now. */
    NoRoom(1),

    /** Its validation failed. */
    Failed(2),

    /** Not validated yet. */
    Validating(3),

    Validated(4),
    ;

    companion object {
        /** The standing [number] is the answer for; one quiche.h does not name fails. */
        fun of(number: Int): PathStanding = entries.first { it.number == number }
    }
}
