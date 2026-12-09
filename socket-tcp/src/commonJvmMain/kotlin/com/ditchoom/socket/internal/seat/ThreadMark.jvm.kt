package com.ditchoom.socket.internal.seat

internal actual class ThreadMark private constructor(
    private val thread: Thread,
) {
    actual val name: String get() = thread.name

    actual val isCurrent: Boolean get() = Thread.currentThread() === thread

    actual companion object {
        actual fun ofCurrent(): ThreadMark = ThreadMark(Thread.currentThread())
    }
}
