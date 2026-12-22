package com.ditchoom.udp

/** A program this process started that does nothing and holds every descriptor it inherited. */
internal fun interface IdleChild {
    /** Ends the program; the caller does it in a `finally`, whatever the test found. */
    fun stop()
}

/**
 * Starts [IdleChild], or returns null where the platform starts no program (a browser, a host without `sleep`). A program a
 * server starts for its own work (a helper, a build step) is the case: it holds whatever the server's process left open to it.
 */
internal expect fun startIdleChild(): IdleChild?
