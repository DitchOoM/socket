@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PutOn
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCodes
import com.ditchoom.udp.natives.QnetLibrary
import com.ditchoom.udp.natives.QnetLoadRefusal
import java.nio.channels.DatagramChannel

internal actual val networksAre: NetworksAre = NetworksAre.Interfaces

/** The library's call on the channel's descriptor: `SO_BINDTOIFINDEX` on Linux, `IP_BOUND_IF` on macOS. Without the library, or on Windows, no socket is put anywhere. */
internal actual fun DatagramChannel.putOnNetwork(pin: NetworkPin): PutOn {
    if (pin !is NetworkPin.Interface) return PutOn.Refused(NetworkRefusal.CannotChoose)
    val qnet =
        try {
            QnetLibrary.jni()
        } catch (_: QnetLoadRefusal) {
            return PutOn.Refused(NetworkRefusal.CannotChoose)
        }
    return when (qnet.channelOnInterface(this, pin.index)) {
        0 -> PutOn.TheNetwork
        -QnetCodes.QN_EPERM -> PutOn.Refused(NetworkRefusal.NotPermitted)
        -QnetCodes.QN_ENODEV -> PutOn.Refused(NetworkRefusal.NoneIsHere)
        else -> PutOn.Refused(NetworkRefusal.CannotChoose)
    }
}
