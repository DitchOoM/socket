package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.AndroidRuntime
import com.ditchoom.socket.quic.core.observe.androidRuntime

/**
 * The main looper's thread, which Android's thread policy forbids network calls on, blocking or not. Read once:
 * `Looper.getMainLooper` takes a lock, and the check runs on every read and write. Against the stub `android.jar`
 * there is no main looper, and only a main dispatcher marks a main-thread caller.
 */
internal actual val mainThreadsOfThisRuntime: MainThreads =
    when (val runtime = androidRuntime) {
        is AndroidRuntime.Device -> MainThreads.Known(MainThread(runtime.mainThread))
        is AndroidRuntime.StubJar -> MainThreads.ByDispatcher
    }
