package com.ditchoom.udp

/** A desktop JVM has no Android main thread. */
internal actual val androidMainThread: Thread? = null
