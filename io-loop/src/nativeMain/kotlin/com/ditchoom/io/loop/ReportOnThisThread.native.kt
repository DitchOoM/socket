package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

@InternalIoApi
actual fun reportOnThisThread(failure: Throwable) {
    try {
        failure.printStackTrace()
    } catch (_: Throwable) {
        // Nothing left to tell: the timer thread must survive a failure to report.
    }
}
