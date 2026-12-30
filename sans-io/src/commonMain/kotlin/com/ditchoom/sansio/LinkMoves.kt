package com.ditchoom.sansio

/**
 * What a session's link moves, as the pump that moves it says: the one thing a wait for the peer may be measured by. A machine that
 * handed its bytes over knows nothing of them (they wait in the pump's queue for as long as the peer takes them slowly), so neither
 * "the connection took the piece" nor "the write is over" is progress; [left] is. Called on the session's lane, never at the same time, but for [outlived].
 */
@InternalSansIoApi
public interface LinkMoves {
    /** Bytes of the peer's arrived. */
    public fun arrived()

    /**
     * Of the [written] bytes the machine has written to this link in all, the link has taken [taken]: the first ones, since a link takes
     * them in order. Told each time either count grew, however large the piece the bytes are part of.
     */
    public fun left(
        written: Long,
        taken: Long,
    )

    /**
     * The link goes on, and nothing new is to begin on it: its network lies beside a VPN that came up since, and new work belongs in there. What
     * runs finishes. At most once for a link, from any thread, also while the lane runs; it must not wait.
     */
    public fun outlived(): Unit = Unit

    /** Nobody asks. */
    public object Unwatched : LinkMoves {
        override fun arrived(): Unit = Unit

        override fun left(
            written: Long,
            taken: Long,
        ): Unit = Unit
    }
}
