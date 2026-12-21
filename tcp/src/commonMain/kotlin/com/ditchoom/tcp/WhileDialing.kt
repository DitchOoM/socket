package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/** Which call an exception answers: a connect to a destination, a bind to a port, or one of the other calls on a socket. */
internal sealed interface WhileDialing {
    /** It answers a connect to [dialed]. */
    class To(
        val dialed: Dialed,
    ) : WhileDialing

    /** It answers a bind (and listen) of a server socket at [port]. */
    class Binding(
        val port: LocalPort,
    ) : WhileDialing

    /** It answers no connect and no bind: [site] is the call, an open, a read, a write, an accept or a shutdown. */
    class Not(
        val site: SocketOperation,
    ) : WhileDialing
}

/** The call this context answers, named in the failure of a code with no row. */
internal val WhileDialing.site: SocketOperation
    get() =
        when (this) {
            is WhileDialing.To -> SocketOperation.Connect
            is WhileDialing.Binding -> SocketOperation.Listen
            is WhileDialing.Not -> site
        }

/** The failure of a platform [code] that no leaf names at this call: raw, with the platform's words as [detail]. */
internal fun WhileDialing.unmapped(
    code: PlatformCode,
    detail: PlatformDetail,
): IoFault.Unmapped = IoFault.Unmapped(site, code, detail)

/** The failure of a platform [code] that this call can only have drawn through a defect of the library's own call. */
internal fun WhileDialing.rejected(
    code: PlatformCode,
    detail: PlatformDetail,
): IoFault.CallRejected = IoFault.CallRejected(site, code, detail)

/** [make] over the connect [context] names; an exception that answers no connect is [outside]: there is nothing dialed to name. */
internal inline fun connectFailure(
    context: WhileDialing,
    outside: () -> IoFault,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        is WhileDialing.Binding, is WhileDialing.Not -> TransportException(outside())
    }

/** [connectFailure] for a failure that has a [cause]: the plain failure keeps it. */
internal inline fun connectFailure(
    context: WhileDialing,
    outside: () -> IoFault,
    cause: Throwable,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        is WhileDialing.Binding, is WhileDialing.Not -> TransportException(outside(), cause)
    }

/** [make] over the connect [context] names, or the [resource] failure where nothing was dialed: the resource ran out either way. */
internal inline fun reasonFailure(
    context: WhileDialing,
    resource: TransportFailure.Resource,
    make: (Dialed) -> TransportException,
): TransportException =
    when (context) {
        is WhileDialing.To -> make(context.dialed)
        is WhileDialing.Binding, is WhileDialing.Not -> TransportException(resource)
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
        is WhileDialing.Binding, is WhileDialing.Not -> TransportException(resource, cause)
    }
