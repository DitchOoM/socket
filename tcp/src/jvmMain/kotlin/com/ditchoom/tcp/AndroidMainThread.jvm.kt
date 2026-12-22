package com.ditchoom.tcp

/** A desktop JVM has no Android main thread. */
internal actual val androidMainThread: Thread? = null
