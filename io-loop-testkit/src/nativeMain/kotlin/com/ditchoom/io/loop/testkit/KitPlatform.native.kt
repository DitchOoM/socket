@file:OptIn(ObsoleteWorkersApi::class)

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.socketRefOf
import platform.posix.usleep
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.concurrent.Worker

internal actual fun startThread(
    name: String,
    body: () -> Unit,
) {
    val worker = Worker.start(name = name)
    worker.executeAfter(0L) {
        body()
        worker.requestTermination(processScheduledJobs = false)
    }
}

internal actual fun pauseMillis(millis: Long) {
    usleep((millis * 1_000L).toUInt())
}

private val threadKeys = AtomicLong(0L)

/** Each thread's key, taken the first time the thread asks. */
@ThreadLocal
private object ThisThread {
    val key: Long = threadKeys.incrementAndFetch()
}

internal actual fun currentThreadKey(): Long = ThisThread.key

internal actual fun allocatedBytes(key: Long): Allocated = Allocated.NotCounted

internal actual fun opaqueRef(): SocketRef = socketRefOf { PollHandle.NotPolled }
