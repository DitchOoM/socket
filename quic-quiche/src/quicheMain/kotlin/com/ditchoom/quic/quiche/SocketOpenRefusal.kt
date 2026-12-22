@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.quiche.core.ready.SetupLaneProof
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpConnectException

/** Whether a throwable is the platform refusing to open or bind a socket, which an entry point answers as a value. */
internal sealed interface SocketOpenRefusal {
    /** A refusal, read as the [fault] a caller sees. */
    class Refused(
        val fault: QuicSocketFault,
    ) : SocketOpenRefusal

    data object NotARefusal : SocketOpenRefusal
}

/**
 * [thrown] read as a socket open refusal: qnet's [NativeSocketRefusal] everywhere, on the JVM the JDK's own
 * `SocketException` (a `BindException` for a port in use, say) from a stack that opens its socket through the JDK.
 */
internal fun socketOpenRefusalOf(thrown: Throwable): SocketOpenRefusal =
    when {
        thrown is NativeSocketRefusal || platformRefusesOpen(thrown) -> SocketOpenRefusal.Refused(openFaultOf(thrown))
        else -> SocketOpenRefusal.NotARefusal
    }

/** [thrown], a refused open, as the fault a caller reads: a full descriptor table named, any other refusal as itself. */
internal fun openFaultOf(thrown: Throwable): QuicSocketFault =
    when (val read = descriptorsOf(thrown)) {
        is DescriptorErrno.Exhausted -> QuicSocketFault.DescriptorsExhausted(read.exhaustion)
        DescriptorErrno.Other -> QuicSocketFault.OpenRefused(thrown)
    }

/** What [thrown] says about descriptors: qnet's code, udp's errno, else the platform's own (the JDK's phrase). */
internal fun descriptorsOf(thrown: Throwable): DescriptorErrno =
    when (thrown) {
        is NativeSocketRefusal ->
            when (thrown.refusal) {
                SocketRefusal.EMFile -> DescriptorErrno.Exhausted(descriptorExhaustion(DescriptorTable.Process))
                SocketRefusal.ENFile -> DescriptorErrno.Exhausted(descriptorExhaustion(DescriptorTable.System))
                else -> DescriptorErrno.Other
            }
        is UdpConnectException ->
            when (val error = thrown.error) {
                is UdpConnectError.SocketUnavailable -> descriptorErrnoOf(error.errno)
                else -> DescriptorErrno.Other
            }
        else -> platformDescriptorsOf(thrown)
    }

/**
 * The end of a connect whose route probe failed for [reason]. A probe refused for want of a descriptor names that; one
 * with no route to the peer is [QuicConnectionEnd.Network.NoUsablePath]; any other refusal keeps its cause.
 */
@OptIn(InternalQuicApi::class)
internal fun unroutedEnd(reason: RouteProbeFailure): QuicConnectionEnd =
    when (reason) {
        is RouteProbeFailure.ProbeRefused -> {
            val cause = reason.cause
            when {
                cause is UdpConnectException && cause.error is UdpConnectError.Unreachable -> QuicConnectionEnd.Network.NoUsablePath
                else -> QuicConnectionEnd.Network.SocketFailed(openFaultOf(cause))
            }
        }
        is RouteProbeFailure.SourceAddressUnknown, is RouteProbeFailure.SourceAddressUnnamed -> QuicConnectionEnd.Network.NoUsablePath
    }

/** Whether [thrown] is the platform's own socket refusal, beyond qnet's. */
internal expect fun platformRefusesOpen(thrown: Throwable): Boolean

/** What the platform's own refusal [thrown] says about descriptors. Opens nothing: the refusal may be a full descriptor table. */
internal expect fun platformDescriptorsOf(thrown: Throwable): DescriptorErrno

/**
 * What [platformDescriptorsOf] and a later send failure's mapping read, made before a socket is opened, while the process has
 * descriptors. On the setup lane only: it may load a library. Whether all of it is kept now; the lane asks again until it is.
 */
internal expect fun SetupLaneProof.prepareOpenRefusals(): Boolean
