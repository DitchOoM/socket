@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.transport.SocketObserved
import com.ditchoom.transport.put
import kotlin.time.Duration

/**
 * Why a connection has no unsent limit: the platform keeps its own send queue behaviour for it, as it did before the limit
 * existed. Told once, as [UnsentLimitUnavailable].
 */
sealed interface NoLimitReason {
    /** Apple's Network.framework owns the socket and keeps its queue short itself; it offers no option to limit it. */
    data object NetworkFramework : NoLimitReason

    /** Node.js exposes neither the descriptor nor a socket option. */
    data object Node : NoLimitReason

    /** Kotlin/Native on Linux (io_uring): the limit is not built there yet. */
    data object LinuxNative : NoLimitReason

    /** This host's kernel is not one the limit is built for (Windows sizes its send backlog itself). */
    data class UnsupportedHost(
        val osName: String,
    ) : NoLimitReason

    /**
     * The native calls could not be made: [artifact] is the Maven artifact (`tcp-natives-<host>`, or `tcp-natives-all`) the
     * application needs on its runtime classpath, and [detail] says what the loader found. The connection works as it did
     * before the limit existed.
     */
    data class NativeCallUnavailable(
        val artifact: String,
        val detail: String,
    ) : NoLimitReason {
        override fun toString(): String = "NativeCallUnavailable(add $artifact: $detail)"
    }
}

/** The connection [at] has no unsent limit, for [why]; it behaves as before. Told once per connection. A [Level.Info] fact. */
@ConsistentCopyVisibility
data class UnsentLimitUnavailable internal constructor(
    override val at: Where.Link,
    val why: NoLimitReason,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) = out.put("why", Shown(why.toString()))
}

/**
 * The unsent limit of the connection [at] moved to [limit]: what the kernel may hold unsent. [rate] is the bytes a second the
 * connection moved in the cycle that set it, and [absence] how long of that cycle nobody was there to refill the kernel. A
 * [Level.Debug] fact, told when the limit changes by a quarter or more.
 */
@ConsistentCopyVisibility
data class UnsentLimitMoved internal constructor(
    override val at: Where.Link,
    val limit: ByteCount,
    val rate: ByteCount,
    val absence: Duration,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) {
        out.put("limit", limit)
        out.put("rate", rate)
        out.put("absence", absence)
    }
}

/**
 * A write of the connection [at] waits on its unsent limit: the kernel holds [unsent] bytes never sent, against its [limit].
 * A [Level.Debug] fact, told each time a write begins to wait.
 */
@ConsistentCopyVisibility
data class UnsentWait internal constructor(
    override val at: Where.Link,
    val unsent: ByteCount,
    val limit: ByteCount,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) {
        out.put("unsent", unsent)
        out.put("limit", limit)
    }
}
