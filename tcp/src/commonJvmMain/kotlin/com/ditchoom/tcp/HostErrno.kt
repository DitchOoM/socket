@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.FirstOpen
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.OffCaller
import com.ditchoom.io.OpenPreparation
import com.ditchoom.io.Prepared
import com.ditchoom.io.askDescriptorLimit

/** This process's [JdkErrnoTable]: the natives' table on a JVM, [JdkErrnoTable.NotLocalized] on Android (bionic's `strerror` is English only). */
internal expect fun hostErrnoTable(): JdkErrnoTable

/**
 * What mapping a later failure and opening a connection need of the natives, made off the caller's thread ([on]): the errno table
 * and the library. Whether all of it is kept now. Nothing on Android.
 */
internal expect fun prepareFailureMapping(on: OffCaller): Boolean

/**
 * What this module makes before its first socket, in the order it is needed: room for what the JDK opens for a process's first
 * socket ([FirstOpen]), the descriptor limit a failure names, the errno table and the natives.
 */
private val opens =
    OpenPreparation { on ->
        if (!FirstOpen.hasRoom(on)) {
            Prepared.NoRoom
        } else {
            askDescriptorLimit(on)
            if (prepareFailureMapping(on)) Prepared.Ready else Prepared.Again
        }
    }

/**
 * Called where a socket or a listener is about to be opened, before anything of the JDK's network classes is touched. What a
 * later failure's mapping reads is made now, while the process has descriptors, and never on the caller's thread, which may be a
 * main thread: the first open of a process hops for it, and every open after it is one read of a reference with no dispatch.
 * A first open without room for what the JDK opens for it is refused as a full descriptor table, which it is.
 */
internal suspend fun preparedToOpen(dialing: WhileDialing) {
    if (opens.ensure() === Prepared.NoRoom) throw wrapJvmException(java.net.SocketException("Too many open files"), dialing)
}
