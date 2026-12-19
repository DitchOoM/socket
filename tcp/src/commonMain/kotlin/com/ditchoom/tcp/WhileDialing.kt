package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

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
    detail: PlatformDetail,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        WhileDialing.Not -> TransportException(IoFault.Platform(detail))
    }

/** [connectFailure] for a failure that has a [cause]: a plain I/O error keeps it. */
internal inline fun connectFailure(
    context: WhileDialing,
    detail: PlatformDetail,
    cause: Throwable,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        WhileDialing.Not -> TransportException(IoFault.Platform(detail), cause)
    }

/** [make] over the connect [context] names, or the [resource] failure where nothing was dialed: the resource ran out either way. */
internal inline fun reasonFailure(
    context: WhileDialing,
    resource: TransportFailure.Resource,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        WhileDialing.Not -> TransportException(resource)
    }

/** [reasonFailure] for a failure that has a [cause]. */
internal inline fun reasonFailure(
    context: WhileDialing,
    resource: TransportFailure.Resource,
    cause: Throwable,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        WhileDialing.Not -> TransportException(resource, cause)
    }
