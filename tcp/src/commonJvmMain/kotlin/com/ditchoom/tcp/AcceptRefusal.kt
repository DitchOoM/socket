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
        SHORTAGE_WORDS.any { it in text } -> AcceptRefusal.Shortage
        DROPPED_WORDS.any { it in text } -> AcceptRefusal.Dropped
        else -> AcceptRefusal.ListenerFailed
    }
}

/**
 * The words of a shortage in strerror's text and in Windows's own English text for WSAEMFILE (10024) and WSAENOBUFS (10055). The
 * JDK's Windows accept words the error from the system's table in the user's language, so a Windows host in another language
 * says none of these and its accept refusal ends the listener, as an unknown one does.
 */
private val SHORTAGE_WORDS =
    listOf(
        "too many open files",
        "no buffer space",
        "cannot allocate memory",
        "lacked sufficient buffer space",
    )

/** The words of one connection lost before it was accepted: strerror's, and Windows's WSAECONNABORTED (10053) and WSAECONNRESET (10054). */
private val DROPPED_WORDS =
    listOf(
        "connection abort",
        "operation not permitted",
        "protocol error",
        "aborted by the software in your host machine",
        "forcibly closed by the remote host",
    )
