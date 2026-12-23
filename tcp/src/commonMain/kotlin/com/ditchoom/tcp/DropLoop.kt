package com.ditchoom.tcp

/** What one receive of a close's drain came to. */
internal sealed interface Dropped {
    class Bytes(
        val count: Int,
    ) : Dropped

    /** Nothing is there now, or nothing came in time. */
    data object Nothing : Dropped

    /** The peer's end, an error, or an abort: there is nothing more to drop. */
    data object Over : Dropped
}

/**
 * Drops what the peer still sends after our direction ended: first the [queued] bytes that are there already ([now] takes them
 * without waiting), then what comes until the peer's end or the drain's one moment, which [passed] asks about and [wait] ends at.
 *
 * What is there already goes even when that moment has passed: a socket closed with bytes unread resets the connection,
 * and the reset throws away what the peer has not taken of ours yet. It is at most what the receive queue held at the call, so a
 * peer that goes on sending does not hold the closer.
 */
internal suspend fun dropWhatComes(
    queued: () -> Int,
    now: () -> Dropped,
    passed: () -> Boolean,
    wait: suspend () -> Dropped,
) {
    var there = queued()
    while (there > 0) {
        when (val dropped = now()) {
            is Dropped.Bytes -> there -= dropped.count
            Dropped.Nothing -> there = 0
            Dropped.Over -> return
        }
    }
    while (!passed()) {
        if (wait() !is Dropped.Bytes) return
    }
}
