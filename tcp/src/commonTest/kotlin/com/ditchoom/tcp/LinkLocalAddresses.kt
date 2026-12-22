package com.ditchoom.tcp

/** This machine's link-local IPv6 addresses written with the zone of their interface by name (`fe80::1%eth0`); empty where it has none or cannot say. */
internal expect fun linkLocalAddressesWithZones(): List<String>

/** The number the system gives the interface [name]. */
internal expect fun interfaceIndex(name: String): Int
