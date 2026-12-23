package com.ditchoom.udp

/** A desktop JVM has no Android main thread. */
internal actual fun onAndroidMainThread(): Boolean = false
