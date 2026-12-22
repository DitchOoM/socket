package com.ditchoom.tcp

/** The browser has no listening sockets. */
internal actual fun listeningLocalAddresses(port: Int): List<String>? = null

internal actual fun lanAddress(): String? = null
