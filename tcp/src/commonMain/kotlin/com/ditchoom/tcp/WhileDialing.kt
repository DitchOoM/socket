package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException

/** Whether an exception answers a connect, and to what. */
internal sealed interface WhileDialing {
    /** It answers a connect to [dialed]. */
    class To(
        val dialed: Dialed,
    ) : WhileDialing

    /** It answers nothing that dials: an open, a read, a write, a bind. */
    data object Not : WhileDialing
}

/** [make] over the connect [context] names; an exception that answers no connect is a plain I/O error, there being nothing dialed to name. */
internal inline fun connectFailure(
    context: WhileDialing,
    message: String,
    cause: Throwable? = null,
    make: (Dialed) -> SocketException,
): SocketException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        WhileDialing.Not -> SocketIOException(message, cause)
    }
