package com.ditchoom.socket.quic.core.edge

import android.os.Looper

/**
 * The main looper's thread, which Android's thread policy forbids network calls on, blocking or not. Read once:
 * `Looper.getMainLooper` takes a lock, and the check runs on every read and write. A JVM running Android unit tests
 * against the stub `android.jar` has no main looper: its stub throws, or returns no looper or no thread, and there
 * only a main dispatcher marks a main-thread caller.
 */
internal actual val mainThreadsOfThisRuntime: MainThreads = mainLooperThreads()

private fun mainLooperThreads(): MainThreads {
    val looper: Looper? =
        try {
            Looper.getMainLooper()
        } catch (stub: RuntimeException) {
            return MainThreads.ByDispatcher
        }
    val thread: Thread? = looper?.thread
    return when (thread) {
        null -> MainThreads.ByDispatcher
        else -> MainThreads.Known(MainThread(thread))
    }
}
