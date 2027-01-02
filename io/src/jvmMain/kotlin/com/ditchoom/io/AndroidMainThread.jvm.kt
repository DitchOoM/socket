package com.ditchoom.io

/** A desktop JVM has no Android main thread. */
actual fun onAndroidMainThread(): Boolean = false
