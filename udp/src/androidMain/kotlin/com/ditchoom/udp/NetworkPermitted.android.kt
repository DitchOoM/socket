package com.ditchoom.udp

import android.os.StrictMode

/**
 * A caller on the main thread must not trip StrictMode's network detection with a non-blocking datagram send (the detector
 * cannot tell it from a blocking one): the thread's policy is swapped for [StrictMode.ThreadPolicy.LAX] for the one call, and the
 * app's own policy object put back as it was. LAX is a platform constant, so the swap builds nothing; only the platform's own
 * snapshot of the app's policy is made per call. Nothing but the one system call runs inside, so no other detector has anything
 * to see.
 */
internal actual inline fun <T> withNetworkPermitted(block: () -> T): T {
    val app = StrictMode.getThreadPolicy()
    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
    try {
        return block()
    } finally {
        StrictMode.setThreadPolicy(app)
    }
}
