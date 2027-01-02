package com.ditchoom.udp

import com.ditchoom.io.onAndroidMainThread

/** Runs [block] with the calling thread's StrictMode network detection off when it is the Android main thread; in place anywhere else. */
internal inline fun <T> permittingNetworkOnAndroidMain(block: () -> T): T =
    if (!onAndroidMainThread()) block() else withNetworkPermitted(block)

/**
 * Runs [block] with the calling thread's StrictMode network detection off, and the thread's policy exactly as it was after.
 * Android-only (a desktop JVM has no policy: it just runs [block]); declared here so this source set holds no Android reference.
 */
internal expect inline fun <T> withNetworkPermitted(block: () -> T): T
