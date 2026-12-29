package com.ditchoom.udp

import android.net.Network
import android.system.ErrnoException
import android.system.OsConstants
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PutOn
import java.io.IOException
import java.nio.channels.DatagramChannel

internal actual val networksAre: NetworksAre = NetworksAre.Handles

/** `Network.bindSocket`: the network's own routes and source address from then on. The system refuses it beside a VPN that allows no bypass. */
internal actual fun DatagramChannel.putOnNetwork(pin: NetworkPin): PutOn =
    when (pin) {
        is NetworkPin.Handle ->
            try {
                Network.fromNetworkHandle(pin.value).bindSocket(socket())
                PutOn.TheNetwork
            } catch (e: IOException) {
                PutOn.Refused(refusalOf(e))
            }
        is NetworkPin.Interface, is NetworkPin.Kind -> PutOn.Refused(NetworkRefusal.CannotChoose)
    }

private fun refusalOf(e: IOException): NetworkRefusal {
    val errno = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<ErrnoException>().firstOrNull()?.errno
    return when (errno) {
        OsConstants.EPERM, OsConstants.EACCES -> NetworkRefusal.NotPermitted
        else -> NetworkRefusal.NoneIsHere
    }
}
