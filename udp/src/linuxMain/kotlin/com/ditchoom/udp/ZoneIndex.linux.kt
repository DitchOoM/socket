@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.InterfaceName
import com.ditchoom.udp.linux.socket_if_index

internal actual fun interfaceNamed(name: InterfaceName): InterfaceFound =
    when (val index = socket_if_index(name.value)) {
        0u -> InterfaceFound.None
        else -> InterfaceFound.At(InterfaceIndex(index.toLong()))
    }
