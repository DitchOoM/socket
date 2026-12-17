package com.ditchoom.quic.quiche.core.udp

import java.io.IOException
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel

/**
 * Lets a socket that replaces another bind the other's address and port while the other is still open, so a replacement
 * that is refused leaves the other carrying. The kernel decides, at the bind, whether two sockets may hold one address: on
 * Linux (and Android) both need `SO_REUSEADDR` (socket(7); `udp_lib_lport_inuse` in net/ipv4/udp.c refuses when either
 * socket has it off). `SO_REUSEPORT` is not set: there it spreads datagrams over every socket that holds the port. The
 * option goes on for the length of the bind only, so no other socket can take the port by sharing it afterwards.
 *
 * Only Linux and Android are served. Darwin and the BSDs would share the bind with `SO_REUSEPORT` (`in_pcbbind`), but the
 * second `connect` to the 4-tuple the old socket holds is refused with EADDRINUSE (checked on macOS), so no order keeps the
 * old socket there. Windows has not been checked. On every other host [beside] is false and [reopenedChannel] closes the old
 * socket first, as it always did.
 */
internal object AddressSharing {
    /** Whether this host's kernel is Linux's (Android's too), the one checked to let a connected socket be replaced by one bound beside it. */
    val beside: Boolean get() = System.getProperty("os.name").lowercase().contains("linux")

    /** Whether a socket asks to share its address. */
    enum class Reuse { Off, On }

    /** What asking two sockets to share did. */
    sealed interface Sharing {
        /** Both share; [oldWas] is what the old socket had, to put back. */
        class On(
            val oldWas: Reuse,
        ) : Sharing

        /** The old socket is as it was. */
        class Refused(
            val thrown: Thrown,
        ) : Sharing
    }

    /** Both sockets ask to share. */
    fun begin(
        old: DatagramChannel,
        fresh: DatagramChannel,
    ): Sharing {
        val was =
            try {
                if (old.getOption(StandardSocketOptions.SO_REUSEADDR)) Reuse.On else Reuse.Off
            } catch (refused: IOException) {
                return Sharing.Refused(Thrown(refused))
            }
        return try {
            old.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            fresh.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            Sharing.On(was)
        } catch (refused: IOException) {
            restore(old, was)
            Sharing.Refused(Thrown(refused))
        }
    }

    /** The bind is done: [fresh] holds its address alone. */
    fun end(fresh: DatagramChannel) {
        fresh.setOption(StandardSocketOptions.SO_REUSEADDR, false)
    }

    /** [old] has the setting it had before [begin]; one closed under the restore has nothing to put back. */
    fun restore(
        old: DatagramChannel,
        was: Reuse,
    ) {
        if (!old.isOpen) return
        try {
            old.setOption(StandardSocketOptions.SO_REUSEADDR, was == Reuse.On)
        } catch (_: IOException) {
            // Closed under the restore: nothing to put back.
        }
    }
}
