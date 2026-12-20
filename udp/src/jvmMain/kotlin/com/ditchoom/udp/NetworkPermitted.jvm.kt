package com.ditchoom.udp

internal actual inline fun <T> withNetworkPermitted(block: () -> T): T = block()
