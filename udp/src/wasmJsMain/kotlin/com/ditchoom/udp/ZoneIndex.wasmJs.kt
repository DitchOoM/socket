package com.ditchoom.udp

import com.ditchoom.address.InterfaceName

internal actual fun interfaceNamed(name: InterfaceName): InterfaceFound = InterfaceFound.None
