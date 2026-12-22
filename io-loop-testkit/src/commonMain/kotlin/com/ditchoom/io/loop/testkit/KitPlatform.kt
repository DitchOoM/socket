@file:OptIn(ExperimentalMultiplatform::class)

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.outcome.Value

/** Runs [body] on a new platform thread named [name]. */
internal expect fun startThread(
    name: String,
    body: () -> Unit,
)

/** Blocks the calling thread for about [millis]. */
internal expect fun pauseMillis(millis: Long)

/** The calling thread's identity: equal on one thread, different on two. */
internal expect fun currentThreadKey(): Long

/** The count of what the thread [key] allocates, where the runtime keeps one. */
internal expect fun allocatedBytes(key: Long): Allocated

/** A socket handle no OS poller watches, new each call: what a fake poller is told to watch. */
internal expect fun opaqueRef(): SocketRef

/** The system this runs on. */
internal expect fun hostSystem(): HostSystem

/** A thread's allocation, as the runtime counts it. */
sealed interface Allocated {
    /** [bytes] reads the thread's total so far, allocating nothing itself. */
    @Value
    class Counted(
        val bytes: ThreadBytes,
    ) : Allocated

    /** This runtime keeps no per-thread allocation count (Kotlin/Native). */
    data object NotCounted : Allocated
}

/** The bytes one thread has allocated so far. */
fun interface ThreadBytes {
    fun read(): Long
}

/**
 * JUnit 5's test annotation where there is one (the JVM), carried beside kotlin-test's `@Test` (JUnit 4 there) so a suite
 * runs under either framework; dropped on every other target.
 */
@OptionalExpectation
internal expect annotation class JupiterTest()
