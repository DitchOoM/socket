@file:OptIn(ObsoleteWorkersApi::class)

package com.ditchoom.socket.internal.seat

import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** A Kotlin/Native thread is a [Worker]: its identity and its name. */
internal actual class ThreadMark private constructor(
    private val worker: Worker,
) {
    actual val name: String get() = worker.name

    actual val isCurrent: Boolean get() = Worker.current == worker

    actual companion object {
        actual fun ofCurrent(): ThreadMark = ThreadMark(Worker.current)
    }
}
