package com.ditchoom.quic.quiche.core.path

/** What quiche holds of a path, in the order `quiche_conn_path_state` numbers it. */
internal enum class PathStanding {
    /** Quiche reports no path for it. */
    NoPath,

    /** No path, and no room for another one now. */
    NoRoom,

    /** Its validation failed. */
    Failed,

    /** Not validated yet. */
    Validating,

    Validated,
}
