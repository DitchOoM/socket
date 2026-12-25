package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.InterfaceName
import java.net.NetworkInterface

internal actual fun interfaceNamed(name: InterfaceName): InterfaceFound =
    when (val held = NetworkInterface.getByName(name.value)) {
        null -> InterfaceFound.None
        else -> InterfaceFound.At(InterfaceIndex(held.index.toLong()))
    }
