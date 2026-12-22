package com.ditchoom.tcp

import com.ditchoom.io.JdkErrnoTable

/** This process's [JdkErrnoTable]: the natives' table on a JVM, [JdkErrnoTable.NotLocalized] on Android (bionic's `strerror` is English only). */
internal expect fun hostErrnoTable(): JdkErrnoTable

/**
 * Called where a socket or a listener is about to be opened: what mapping a later failure needs is made now, while the process has
 * descriptors, because that failure may be a full descriptor table, where a library cannot be loaded. Once per process; one read of
 * a reference afterwards. Nothing on Android.
 */
internal expect fun prepareFailureMapping()

/**
 * Called where a socket or a listener is about to be opened, before anything of the JDK's network classes is touched: the first
 * open of a process begins only with room for what the JDK opens for it ([com.ditchoom.io.FirstOpen]). Without it the open is
 * refused as a full descriptor table, which it is. One read of a reference after the first open.
 */
@OptIn(com.ditchoom.io.InternalIoApi::class)
internal fun admitFirstOpen(dialing: WhileDialing) {
    if (!com.ditchoom.io.FirstOpen
            .hasRoom()
    ) {
        throw wrapJvmException(java.net.SocketException("Too many open files"), dialing)
    }
}
