package com.ditchoom.udp

import android.os.Looper

private sealed interface MainThread {
    class Known(
        val thread: Thread,
    ) : MainThread

    /** No Looper to ask: a plain JVM unit test of Android code runs against the stub android.jar, whose `Looper.getMainLooper()` throws. */
    data object Unknown : MainThread
}

private val mainThread: MainThread =
    try {
        MainThread.Known(Looper.getMainLooper().thread)
    } catch (_: RuntimeException) {
        MainThread.Unknown
    }

/** The main looper's thread, asked of the platform once; a reference comparison per call. */
internal actual fun onAndroidMainThread(): Boolean =
    when (val main = mainThread) {
        is MainThread.Known -> Thread.currentThread() === main.thread
        MainThread.Unknown -> false
    }
