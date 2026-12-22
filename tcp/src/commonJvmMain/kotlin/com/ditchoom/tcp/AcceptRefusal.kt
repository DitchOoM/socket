package com.ditchoom.tcp

import java.io.IOException

/** What an accept the JDK refused with an [IOException] means for the observer and for the listener's pause. */
internal sealed interface AcceptRefusal {
    /** The system is short of a descriptor, memory or buffers: it passes, and the listener waits and goes on. */
    data object Shortage : AcceptRefusal

    /** The one queued connection is gone (aborted, forbidden by a firewall rule): the listener goes on at once. */
    data object Dropped : AcceptRefusal

    /**
     * The JDK's words are none this code knows (the system's own, in the user's language, or a refusal it has no name for): told to
     * the observer with its text, and the listener waits and goes on like a shortage. Only a closed listener ends.
     */
    data object Unnamed : AcceptRefusal
}

/**
 * Classifies [e] by strerror's words (the JDK words an accept's errno as strerror's text, in the process's locale, as the descriptor
 * check does for hosts without a table): a full table is the typed descriptor exhaustion, "no buffer space" and "cannot allocate
 * memory" the other shortages, "connection abort" and "operation not permitted" a dropped connection.
 */
internal fun acceptRefusal(e: IOException): AcceptRefusal {
    val text = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message?.lowercase() }.joinToString(" | ")
    return when {
        wrapJvmException(e, WhileDialing.Not(com.ditchoom.transport.SocketOperation.Accept)).failure is
            com.ditchoom.transport.TransportFailure.Resource.DescriptorsExhausted -> AcceptRefusal.Shortage
        "no buffer space" in text || "cannot allocate memory" in text -> AcceptRefusal.Shortage
        "connection abort" in text || "operation not permitted" in text || "protocol error" in text -> AcceptRefusal.Dropped
        else -> AcceptRefusal.Unnamed
    }
}
