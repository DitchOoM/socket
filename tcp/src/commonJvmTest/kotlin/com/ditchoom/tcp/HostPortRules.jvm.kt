package com.ditchoom.tcp

internal actual val hostLetsAnyoneListenBelow1024OnEveryAddress: Boolean =
    System
        .getProperty("os.name")
        .orEmpty()
        .lowercase()
        .let { os -> os.startsWith("mac") || os.startsWith("windows") }
