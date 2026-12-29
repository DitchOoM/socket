@file:OptIn(InternalTcpNatApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.natives.InternalTcpNatApi
import com.ditchoom.tcp.natives.TcpNatLibrary
import com.ditchoom.tcp.natives.TcpNatLoadRefusal
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PutOn
import java.nio.channels.SocketChannel

/** The library's call on the channel's descriptor: `SO_BINDTOIFINDEX` on Linux, `IP_BOUND_IF` on macOS. Without the library, or on Windows, no socket is put anywhere. */
internal actual fun SocketChannel.putOnNetwork(pin: NetworkPin): PutOn {
    if (pin !is NetworkPin.Interface) return PutOn.Refused(NetworkRefusal.CannotChoose)
    val nat =
        try {
            // Loaded where the open was prepared, never on this thread.
            TcpNatLibrary.opened()
        } catch (_: TcpNatLoadRefusal) {
            return PutOn.Refused(NetworkRefusal.CannotChoose)
        } catch (_: java.io.IOException) {
            return PutOn.Refused(NetworkRefusal.CannotChoose)
        } catch (_: LinkageError) {
            return PutOn.Refused(NetworkRefusal.CannotChoose)
        }
    val fd = nat.fdOf(this)
    if (fd < 0) return PutOn.Refused(NetworkRefusal.CannotChoose)
    return when (nat.putOnInterface(fd, pin.index)) {
        0 -> PutOn.TheNetwork
        TN_EPERM -> PutOn.Refused(NetworkRefusal.NotPermitted)
        TN_ENODEV -> PutOn.Refused(NetworkRefusal.NoneIsHere)
        else -> PutOn.Refused(NetworkRefusal.CannotChoose)
    }
}

/** `-TN_EPERM` and `-TN_ENODEV` of `tcpnat.h`. */
private const val TN_EPERM = -4
private const val TN_ENODEV = -5
