package com.ditchoom.tcp

import java.io.IOException

/** What an accept the JDK refused with an [IOException] means for the listener. */
internal sealed interface AcceptRefusal {
    /** The system is short of a descriptor, memory or buffers: it passes, and the listener waits and goes on. */
    data object Shortage : AcceptRefusal

    /** The one queued connection is gone (aborted, forbidden by a firewall rule): the listener goes on at once. */
    data object Dropped : AcceptRefusal

    /** Anything else is a failure of the listening socket: the flow ends with it. */
    data object ListenerFailed : AcceptRefusal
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
        else -> AcceptRefusal.ListenerFailed
    }
}
