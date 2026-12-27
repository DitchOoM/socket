package com.ditchoom.http.h3

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/** How many datagrams one session holds, unread, before the oldest is dropped. At least 1. */
@ExperimentalIoApi
public class DatagramQueueBound private constructor(
    public val datagrams: Int,
) {
    override fun toString(): String = "DatagramQueueBound($datagrams)"

    public companion object {
        /** What a session holds when its caller chose no bound. */
        public val Default: DatagramQueueBound = DatagramQueueBound(64)

        /** A bound of [datagrams], or why there is none. */
        public fun of(datagrams: Int): DatagramQueueBoundOf =
            if (datagrams < 1) DatagramQueueBoundOf.NotPositive(datagrams) else DatagramQueueBoundOf.Made(DatagramQueueBound(datagrams))
    }
}

/** What [DatagramQueueBound.of] made. */
@ExperimentalIoApi
public sealed interface DatagramQueueBoundOf {
    /** The bound, [bound]. */
    @Value
    public class Made(
        public val bound: DatagramQueueBound,
    ) : DatagramQueueBoundOf

    /** [asked] was under 1. */
    @Value
    public class NotPositive(
        public val asked: Int,
    ) : DatagramQueueBoundOf
}
