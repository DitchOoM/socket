@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.transport.InternalSocketApi
import java.net.SocketException

/** A JDK-opened socket's refusal is a `SocketException`: `BindException`, `NoRouteToHostException`, and the like. */
internal actual fun platformRefusesOpen(thrown: Throwable): Boolean = thrown is SocketException

/**
 * The JDK names a full descriptor table only by strerror's text: read by errno through this process's libc table, in any language; the
 * English words only where there is no table (Darwin, Windows, Android, or a Linux JVM whose natives did not load).
 */
internal actual fun platformDescriptorsOf(thrown: Throwable): DescriptorErrno = descriptorErrnoOf(thrown, hostErrnoTable())

/** The lane is a thread of the library's own: this module's table, the datagram module's, and the descriptor limit a failure names. */
@OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.udp.InternalDatagramLoopApi::class)
internal actual fun com.ditchoom.quic.quiche.core.ready.SetupLaneProof.prepareOpenRefusals(): Boolean {
    val on =
        com.ditchoom.io.OffCaller
            .vouchedOwnThread()
    com.ditchoom.io.askDescriptorLimit(on)
    val own = prepareHostErrnoTable(on)
    val datagrams = com.ditchoom.udp.prepareDatagramFailures(on)
    return own && datagrams
}
