@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.tcp.TcpReads
import com.ditchoom.transport.InternalSocketApi
import java.nio.channels.SocketChannel

/** What opening a [SocketChannel]'s unsent calls came to: the calls, or the reason there are none. */
internal sealed interface UnsentOpened {
    /** [socket] makes the calls; [counted] is true on Darwin, where the kernel only moves the writable event. */
    class Ready(
        val socket: UnsentSocket,
        val counted: Boolean,
    ) : UnsentOpened

    class Refused(
        val why: NoLimitReason,
    ) : UnsentOpened
}

/**
 * Opens the calls on [channel]'s descriptor for this platform: the natives of `tcp-natives` on a JVM, `android.system.Os` on
 * Android. A platform without them answers [UnsentOpened.Refused], never throws.
 */
internal expect fun openUnsentSocket(channel: SocketChannel): UnsentOpened

/** The limit of [channel]'s connection, whose reads [reads] tell the observer; the platform's own behaviour when it cannot be had. */
internal fun unsentLimitOf(
    channel: SocketChannel,
    reads: TcpReads,
): UnsentLimit =
    when (val opened = openUnsentSocket(channel)) {
        is UnsentOpened.Refused -> {
            reads.limitUnavailable(opened.why)
            UnsentLimit.PlatformKept(opened.why)
        }
        is UnsentOpened.Ready -> {
            val told = UnsentToldTo(reads)
            if (opened.counted) {
                UnsentLimit.Counted(UnsentRule(), opened.socket, told)
            } else {
                UnsentLimit.KernelKept(UnsentRule(), opened.socket, told)
            }
        }
    }
