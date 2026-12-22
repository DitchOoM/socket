package com.ditchoom.tcp

/**
 * The local addresses this process listens on at [port], as the operating system reports them (lsof, ss, the runtime's own
 * table), written one of `*` (every address), `0.0.0.0`, `[::]`, `127.0.0.1`, `[::1]` or an address literal; null where the
 * platform has no way to ask (a browser).
 */
internal expect fun listeningLocalAddresses(port: Int): List<String>?

/** An address of this machine's own on a network that is not loopback, or null when it has none. */
internal expect fun lanAddress(): String?
