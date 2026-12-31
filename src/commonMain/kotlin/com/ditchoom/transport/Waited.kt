package com.ditchoom.transport

import com.ditchoom.outcome.Value
import kotlin.time.Duration

/** How long an open waited for an answer that did not come (`NotOpened.NoAnswer.Silent.waited`). */
sealed interface Waited {
    /** The wait was [duration] long, a bound this library or the app's config set (`connectTimeout`, a handshake limit). */
    @Value
    class Of(
        val duration: Duration,
    ) : Waited {
        override fun toString(): String = "Waited/Of($duration)"
    }

    /** The bound was the system's own or the protocol's own (the operating system's connect timeout, a QUIC idle timeout): it gives no number to hand on. */
    data object AsLongAsTheSystemDoes : Waited {
        override fun toString(): String = "Waited/AsLongAsTheSystemDoes"
    }
}
