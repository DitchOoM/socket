@file:OptIn(InternalSocketApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/** The long-lived TCP round trip of benchmarks/jvm's TcpRoundTrip: [size] bytes written, echoed, read back. */
internal class TcpRoundTrip(
    private val size: Int,
) : Bench("tcpRoundTrip$size", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral)).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { echo(this) } }
        client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port)).orReturn { error("no connection: $it") }
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        client.close()
        server.stopAccepting()
        serverScope.cancel()
        request.freeIfNeeded()
    }

    override suspend fun op() {
        request.position(0)
        client.writeFully(request, IO_TIMEOUT)
        var got = 0
        while (got < size) {
            got +=
                client
                    .read(Deadline.Within(IO_TIMEOUT)) {
                        val n = remaining
                        skip()
                        n
                    }.fold({ it }, { break })
        }
    }

    private suspend fun echo(peer: TcpConnection) {
        try {
            while (true) {
                peer
                    .read(Deadline.Within(IO_TIMEOUT * 20)) { peer.writeFully(unguarded(), IO_TIMEOUT) }
                    .fold({ }, { break })
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.close()
        }
    }
}

/** benchmarks/jvm's TcpGatheredRoundTrip: a 64-byte header and a [size]-byte body written in one `writeGathered`, echoed, read back. */
internal class TcpGatheredRoundTrip(
    private val size: Int,
) : Bench("tcpGathered$size", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var header: PlatformBuffer
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral)).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { echo(this) } }
        client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port)).orReturn { error("no connection: $it") }
        header = BufferFactory.Default.allocate(HEADER.bytes)
        repeat(HEADER) { header.writeByte('h'.code.toByte()) }
        header.resetForRead()
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        client.close()
        server.stopAccepting()
        serverScope.cancel()
        header.freeIfNeeded()
        request.freeIfNeeded()
    }

    override suspend fun op() {
        header.position(0)
        request.position(0)
        client.writeGathered(listOf(header, request), IO_TIMEOUT)
        var got = 0
        while (got < HEADER + size) {
            got +=
                client
                    .read(Deadline.Within(IO_TIMEOUT)) {
                        val n = remaining
                        skip()
                        n
                    }.fold({ it }, { break })
        }
    }

    private suspend fun echo(peer: TcpConnection) {
        try {
            while (true) {
                peer
                    .read(Deadline.Within(IO_TIMEOUT * 20)) { peer.writeFully(unguarded(), IO_TIMEOUT) }
                    .fold({ }, { break })
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.close()
        }
    }

    private companion object {
        const val HEADER = 64
    }
}

/**
 * benchmarks/jvm's TcpBurst: many small writes from concurrent callers on one connection until the peer has read every byte.
 * One op is [WRITERS] * [PER_WRITER] messages of 16 bytes; the score is messages a second.
 */
internal class TcpBurst : Bench("tcpBurst16", Bench.Kind.Throughput, unitsPerOp = WRITERS * PER_WRITER, unit = "msgs") {
    private val size = 16
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private val received = AtomicLong(0)
    private lateinit var messages: Array<PlatformBuffer>

    override val allocationOps: Int = 50

    override suspend fun setUp(config: Config) {
        server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral)).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { drain(this) } }
        client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port)).orReturn { error("no connection: $it") }
        messages =
            Array(WRITERS * PER_WRITER) {
                BufferFactory.Default.allocate(size.bytes).also { b ->
                    repeat(size) { b.writeByte(7) }
                    b.resetForRead()
                }
            }
    }

    override suspend fun tearDown() {
        client.close()
        server.stopAccepting()
        serverScope.cancel()
        messages.forEach { it.freeIfNeeded() }
    }

    override suspend fun op() {
        val target = received.load() + WRITERS.toLong() * PER_WRITER * size
        withContext(Dispatchers.Default) {
            coroutineScope {
                repeat(WRITERS) { w ->
                    launch {
                        repeat(PER_WRITER) { i ->
                            val m = messages[w * PER_WRITER + i]
                            m.position(0)
                            client.writeFully(m, Duration.INFINITE)
                        }
                    }
                }
            }
        }
        while (received.load() < target) yield()
    }

    private suspend fun drain(peer: TcpConnection) {
        try {
            while (true) {
                received.addAndFetch(
                    peer
                        .read(Deadline.UntilClosed) {
                            val n = remaining
                            skip()
                            n.toLong()
                        }.fold({ it }, { break }),
                )
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.close()
        }
    }

    private companion object {
        const val WRITERS = 16
        const val PER_WRITER = 64
    }
}
