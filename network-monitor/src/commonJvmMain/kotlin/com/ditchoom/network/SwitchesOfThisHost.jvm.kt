package com.ditchoom.network

import java.io.File

internal actual fun interfaceEntries(iface: String): List<String> =
    try {
        File("/sys/class/net", iface).list().orEmpty().asList()
    } catch (_: SecurityException) {
        emptyList()
    }
