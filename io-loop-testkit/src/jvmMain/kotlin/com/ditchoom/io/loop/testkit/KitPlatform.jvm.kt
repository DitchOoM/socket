package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.SocketRef
import java.lang.management.ManagementFactory
import java.util.function.IntSupplier

internal actual fun startThread(
    name: String,
    body: () -> Unit,
) {
    Thread(body, name).apply { isDaemon = true }.start()
}

internal actual fun pauseMillis(millis: Long) = Thread.sleep(millis)

// Thread.id, not threadId(): the bytecode is 17 and threadId() is Java 19+; ThreadMXBean takes this same id on every JDK.
@Suppress("DEPRECATION")
internal actual fun currentThreadKey(): Long = Thread.currentThread().id

private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

internal actual fun allocatedBytes(key: Long): Allocated =
    when (threads.getThreadAllocatedBytes(key)) {
        // The thread has ended, or the JVM does not count: nothing to compare.
        -1L -> Allocated.NotCounted
        else -> Allocated.Counted { threads.getThreadAllocatedBytes(key) }
    }

/** A descriptor no poller of this process holds: a fake poller tells sources apart by the handle's identity. */
internal actual fun opaqueRef(): SocketRef = SocketRef(IntSupplier { -1 })

internal actual typealias JupiterTest = org.junit.jupiter.api.Test
