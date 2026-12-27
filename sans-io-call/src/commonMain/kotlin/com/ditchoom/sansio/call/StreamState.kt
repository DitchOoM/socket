package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi

/** A stream is open, or ended for good with an [End]. */
@ExperimentalSansIoApi
public sealed interface StreamState {
    public object Open : StreamState {
        override fun toString(): String = "StreamState.Open"
    }

    public class Ended(
        public val end: End,
    ) : StreamState {
        override fun toString(): String = "StreamState.Ended($end)"
    }
}
