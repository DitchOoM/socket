package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.testkit.edge.HostSystem
import java.lang.management.ManagementFactory
import java.util.concurrent.locks.LockSupport
import java.util.function.IntSupplier

internal actual fun startThread(
    name: String,
    body: () -> Unit,
) {
    Thread(body, name).apply { isDaemon = true }.start()
}

// Not Thread.sleep: it allocates 40 B a call on JDK 25 (C1 and C2 alike), and a SpinPoller's wait runs on a loop thread whose
// allocation a gate counts; under load the wait parks more often, so the bytes would vary with the machine. parkNanos allocates nothing.
internal actual fun pauseMillis(millis: Long) {
    if (millis <= 0L) return Thread.yield()
    val end = System.nanoTime() + millis * NANOS_PER_MILLI
    while (true) {
        val left = end - System.nanoTime()
        if (left <= 0L) return
        LockSupport.parkNanos(left)
    }
}

private const val NANOS_PER_MILLI = 1_000_000L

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

internal actual fun hostSystem(): HostSystem {
    val name = System.getProperty("os.name")
    return when {
        name.startsWith("Windows") -> HostSystem.Windows
        name.startsWith("Mac") -> HostSystem.MacOs
        else -> HostSystem.Linux
    }
}

internal actual typealias JupiterTest = org.junit.jupiter.api.Test
