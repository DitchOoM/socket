package com.ditchoom.udp

import com.ditchoom.address.InterfaceName

/** Node takes an address as text, and libuv reads a zone by name there: a name stays one, and no sockaddr is made here. */
internal actual fun interfaceNamed(name: InterfaceName): InterfaceFound = InterfaceFound.None
