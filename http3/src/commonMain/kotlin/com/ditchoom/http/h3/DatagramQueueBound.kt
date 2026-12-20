package com.ditchoom.http.h3

import com.ditchoom.outcome.Value

/** How many datagrams one session holds, unread, before the oldest is dropped. At least 1. */
class DatagramQueueBound private constructor(
    val datagrams: Int,
) {
    override fun toString(): String = "DatagramQueueBound($datagrams)"

    companion object {
        /** What a session holds when its caller chose no bound. */
        val Default: DatagramQueueBound = DatagramQueueBound(64)

        /** A bound of [datagrams], or why there is none. */
        fun of(datagrams: Int): DatagramQueueBoundOf =
            if (datagrams < 1) DatagramQueueBoundOf.NotPositive(datagrams) else DatagramQueueBoundOf.Made(DatagramQueueBound(datagrams))
    }
}

/** What [DatagramQueueBound.of] made. */
sealed interface DatagramQueueBoundOf {
    /** The bound, [bound]. */
    @Value
    class Made(
        val bound: DatagramQueueBound,
    ) : DatagramQueueBoundOf

    /** [asked] was under 1. */
    @Value
    class NotPositive(
        val asked: Int,
    ) : DatagramQueueBoundOf
}
