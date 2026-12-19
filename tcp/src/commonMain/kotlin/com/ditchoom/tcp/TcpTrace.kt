@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where
import com.ditchoom.transport.SocketLayerFact
import com.ditchoom.transport.SocketObserved
import com.ditchoom.transport.put

/**
 * The layer of a TCP or TLS connection's facts: `config.observe(Tcp.Info, logger)` tells connects, accepts, ends and
 * waits; `Tcp.Debug` also each chunk each way and each half close.
 */
object Tcp : Layer<SocketObserved>("Tcp", { it is SocketObserved })

/**
 * The facts `:tcp` owns, as one sealed set: what a connection tells about its chunks and half closes ([Received], [Sent],
 * [HalfClosed]) and about its unsent limit ([UnsentLimitMoved], [UnsentLimitUnavailable], [UnsentWait]). The rest of the `Tcp`
 * layer's facts are `SocketObserved`'s own, in the root module.
 */
sealed interface TcpFact : SocketLayerFact

/** [bytes] arrived on the link [at] and went to its session. Their content is never in a fact. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class Received internal constructor(
    override val at: Where.Link,
    val bytes: ByteCount,
) : Fact(),
    TcpFact {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter): Unit = out.put("bytes", bytes)
}

/** [bytes] were written to the link [at]; the write returned. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class Sent internal constructor(
    override val at: Where.Link,
    val bytes: ByteCount,
) : Fact(),
    TcpFact {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter): Unit = out.put("bytes", bytes)
}

/** Our direction of the link [at] ended (a FIN); reads go on. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class HalfClosed internal constructor(
    override val at: Where.Link,
) : Fact(),
    TcpFact {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) = Unit
}
