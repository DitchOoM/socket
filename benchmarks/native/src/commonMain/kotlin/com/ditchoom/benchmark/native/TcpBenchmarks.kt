@file:OptIn(InternalBufferApi::class, ExperimentalAtomicApi::class, EngineApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/** What a benchmark's connection carries on the socket. */
internal enum class Carries(
    val label: String,
) {
    Plain("tcp"),
    Tls("tls"),
    ;

    suspend fun listener(config: Config): TcpListener =
        when (this) {
            Plain -> tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext)
            Tls -> tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), tls = TlsServerConfig.of(identityIn(config.certDir)))
        }.orReturn { error("not bound: $it") }

    suspend fun dial(server: TcpListener): TcpConnection =
        when (this) {
            Plain -> tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext)
            Tls -> tcpOwner.connectTcp(Dial("127.0.0.1", server.port), tls = TlsConfig.Insecure)
        }.orReturn { error("no connection: $it") }

    private fun identityIn(dir: String) = TlsIdentity.pem(pem("$dir/cert.crt"), pem("$dir/cert.key"))

    private fun pem(path: String): ReadBuffer = BufferFactory.Default.wrap(readText(path).encodeToByteArray())
}

/** The long-lived TCP round trip of benchmarks/jvm's TcpRoundTrip: [size] bytes written, echoed, read back. */
internal class TcpRoundTrip(
    private val size: Int,
    private val carries: Carries = Carries.Plain,
) : Bench("${carries.label}RoundTrip$size", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        server = carries.listener(config)
        serverScope.launch { server.serve { echo(this) } }
        client = carries.dial(server)
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        client.abort()
        server.stopAccepting()
        serverScope.cancel()
        request.freeIfNeeded()
    }

    override suspend fun op() {
        request.position(0)
        client.write(request, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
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
                    .read(
                        Deadline.Within(IO_TIMEOUT * 20),
                    ) { peer.write(unguarded(), Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") } }
                    .fold({ }, { break })
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.abort()
        }
    }
}

/** benchmarks/jvm's TcpGatheredRoundTrip: a 64-byte header and a [size]-byte body written in one gathered write, echoed, read back. */
internal class TcpGatheredRoundTrip(
    private val size: Int,
) : Bench("tcpGathered$size", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var header: PlatformBuffer
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { echo(this) } }
        client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
        header = BufferFactory.Default.allocate(HEADER.bytes)
        repeat(HEADER) { header.writeByte('h'.code.toByte()) }
        header.resetForRead()
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        client.abort()
        server.stopAccepting()
        serverScope.cancel()
        header.freeIfNeeded()
        request.freeIfNeeded()
    }

    override suspend fun op() {
        header.position(0)
        request.position(0)
        client.write(foreignByteSegments(listOf(header, request)) { }, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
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
                    .read(
                        Deadline.Within(IO_TIMEOUT * 20),
                    ) { peer.write(unguarded(), Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") } }
                    .fold({ }, { break })
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.abort()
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
        server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { drain(this) } }
        client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
        messages =
            Array(WRITERS * PER_WRITER) {
                BufferFactory.Default.allocate(size.bytes).also { b ->
                    repeat(size) { b.writeByte(7) }
                    b.resetForRead()
                }
            }
    }

    override suspend fun tearDown() {
        client.abort()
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
                            client.write(m, Deadline.UntilClosed).orReturn { error("write failed: $it") }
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
            peer.abort()
        }
    }

    private companion object {
        const val WRITERS = 16
        const val PER_WRITER = 64
    }
}

/** One connection carries [BULK_MIB] MiB an op, client to server, in 64 KiB writes; the op ends when the peer has read every byte. */
internal class TcpBulk(
    private val carries: Carries = Carries.Plain,
) : Bench("${carries.label}Bulk", Bench.Kind.Throughput, unitsPerOp = BULK_MIB, unit = "MiB") {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var chunk: PlatformBuffer
    private val received = AtomicLong(0)

    override suspend fun setUp(config: Config) {
        server = carries.listener(config)
        serverScope.launch { server.serve { drain(this) } }
        client = carries.dial(server)
        chunk = BufferFactory.Default.allocate(CHUNK.bytes)
        repeat(CHUNK) { chunk.writeByte(7) }
        chunk.resetForRead()
    }

    override suspend fun tearDown() {
        client.abort()
        server.stopAccepting()
        serverScope.cancel()
        chunk.freeIfNeeded()
    }

    override suspend fun op() {
        val target = received.load() + BULK_MIB * 1024L * 1024L
        repeat(BULK_MIB * 1024 * 1024 / CHUNK) {
            chunk.position(0)
            client.write(chunk, Deadline.UntilClosed).orReturn { error("write failed: $it") }
        }
        while (received.load() < target) yield()
    }

    private suspend fun drain(peer: TcpConnection) {
        try {
            while (true) {
                val got =
                    peer
                        .read(Deadline.UntilClosed) {
                            val n = remaining
                            skip()
                            n.toLong()
                        }.fold({ it }, { break })
                received.addAndFetch(got)
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.abort()
        }
    }

    private companion object {
        const val BULK_MIB = 16
        const val CHUNK = 64 * 1024
    }
}

/** One op dials, shakes hands in full or by resumption as the platform's client does, moves one byte each way and closes. */
internal class TlsHandshake : Bench("tlsHandshake", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var byte: PlatformBuffer

    override suspend fun setUp(config: Config) {
        server = Carries.Tls.listener(config)
        serverScope.launch {
            server.serve {
                read(
                    Deadline.Within(IO_TIMEOUT),
                ) { write(unguarded(), Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") } }.fold({ }, { })
            }
        }
        byte = BufferFactory.Default.allocate(1.bytes)
        byte.writeByte(1)
        byte.resetForRead()
    }

    override suspend fun tearDown() {
        server.stopAccepting()
        serverScope.cancel()
        byte.freeIfNeeded()
    }

    override suspend fun op() {
        val client = Carries.Tls.dial(server)
        byte.position(0)
        client.write(byte, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
        client.read(Deadline.Within(IO_TIMEOUT)) { skip() }.fold({ }, { error("no answer: $it") })
        client.abort()
    }
}

/** Echoes what [peer] sends until it ends. */
private suspend fun echoAll(peer: TcpConnection) {
    try {
        while (true) {
            peer
                .read(
                    Deadline.Within(IO_TIMEOUT * 20),
                ) { peer.write(unguarded(), Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") } }
                .fold({ }, { break })
        }
    } catch (_: Exception) {
        // Teardown closed the connection.
    } finally {
        peer.abort()
    }
}

private fun filled(size: Int): PlatformBuffer {
    val buffer = BufferFactory.Default.allocate(size.bytes)
    repeat(size) { buffer.writeByte(7) }
    buffer.resetForRead()
    return buffer
}

/** Reads and drops [bytes] bytes. */
private suspend fun TcpConnection.drop(bytes: Int) {
    var got = 0
    while (got < bytes) {
        got +=
            read(Deadline.Within(IO_TIMEOUT)) {
                val n = remaining
                skip()
                n
            }.fold({ it }, { error("ended after $got of $bytes: $it") })
    }
}

/** One op is a round trip of [SIZE] bytes on each of [connections] connections at once. */
internal class TcpRoundTrips(
    private val connections: Int,
    private val carries: Carries = Carries.Plain,
) : Bench("${carries.label}RoundTrip${SIZE}x$connections", Bench.Kind.Throughput, unitsPerOp = connections, unit = "msgs") {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var clients: List<TcpConnection>
    private lateinit var requests: List<PlatformBuffer>

    override suspend fun setUp(config: Config) {
        server = carries.listener(config)
        serverScope.launch { server.serve { echoAll(this) } }
        clients = List(connections) { carries.dial(server) }
        requests = List(connections) { filled(SIZE) }
    }

    override suspend fun tearDown() {
        clients.forEach { it.abort() }
        server.stopAccepting()
        serverScope.cancel()
        requests.forEach { it.freeIfNeeded() }
    }

    override suspend fun op() =
        withContext(Dispatchers.Default) {
            coroutineScope {
                repeat(connections) { i ->
                    launch {
                        requests[i].position(0)
                        clients[i].write(requests[i], Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
                        clients[i].drop(SIZE)
                    }
                }
            }
        }

    private companion object {
        const val SIZE = 64
    }
}

/** Which end of a bulk transfer writes. */
internal enum class Bulk(
    val label: String,
) {
    Up("Up"),
    Down("Down"),
}

/** One op moves [MIB] MiB over [connections] connections at once, in 64 KiB writes; the reader answers, or asks, with one byte. */
internal class TcpBulks(
    private val way: Bulk,
    private val connections: Int,
    private val carries: Carries = Carries.Plain,
) : Bench(
        "${carries.label}Bulk${way.label}x$connections",
        Bench.Kind.Throughput,
        unitsPerOp = connections * (MIB / connections),
        unit = "MiB",
    ) {
    private val each = MIB / connections * 1024 * 1024
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var clients: List<TcpConnection>
    private lateinit var chunks: List<PlatformBuffer>
    private lateinit var asks: List<PlatformBuffer>

    override suspend fun setUp(config: Config) {
        server = carries.listener(config)
        serverScope.launch {
            server.serve {
                val chunk = filled(CHUNK)
                val answer = filled(1)
                try {
                    while (true) {
                        when (way) {
                            Bulk.Up -> {
                                drop(each)
                                say(answer)
                            }
                            Bulk.Down -> {
                                drop(1)
                                pour(chunk)
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Teardown closed the connection.
                }
            }
        }
        clients = List(connections) { carries.dial(server) }
        chunks = List(connections) { filled(CHUNK) }
        asks = List(connections) { filled(1) }
    }

    override suspend fun tearDown() {
        clients.forEach { it.abort() }
        server.stopAccepting()
        serverScope.cancel()
        chunks.forEach { it.freeIfNeeded() }
        asks.forEach { it.freeIfNeeded() }
    }

    override suspend fun op() =
        withContext(Dispatchers.Default) {
            coroutineScope {
                repeat(connections) { i ->
                    launch {
                        when (way) {
                            Bulk.Up -> {
                                clients[i].pour(chunks[i])
                                clients[i].drop(1)
                            }
                            Bulk.Down -> {
                                clients[i].say(asks[i])
                                clients[i].drop(each)
                            }
                        }
                    }
                }
            }
        }

    private suspend fun TcpConnection.say(byte: PlatformBuffer) {
        byte.position(0)
        write(byte, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
    }

    private suspend fun TcpConnection.pour(chunk: PlatformBuffer) =
        repeat(each / CHUNK) {
            chunk.position(0)
            write(chunk, Deadline.UntilClosed).orReturn { error("write failed: $it") }
        }

    private companion object {
        const val MIB = 100
        const val CHUNK = 64 * 1024
    }
}

/**
 * One op is a round trip of [SIZE] bytes on one connection while [beside] others move [chunk] bytes each way of asking: the peer reads a chunk
 * and answers with a byte, and the next chunk follows at once. How long the small one waits for the others is its tail. A [chunk] below the
 * read buffer's room is a read that empties its socket, one at or above it a read that does not.
 */
internal class TcpTail(
    private val beside: Int,
    private val chunk: Int,
    private val carries: Carries = Carries.Plain,
) : Bench("${carries.label}Tail${chunk / 1024}kx$beside", Bench.Kind.Latency) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var echo: TcpListener
    private lateinit var sink: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var others: List<TcpConnection>
    private lateinit var pouring: List<Job>
    private lateinit var request: PlatformBuffer
    private val moved = AtomicLong(0)

    /** 1 once the others begin no further exchange: one that ends in the middle of a chunk keeps its close waiting for the peer. */
    private val ending = AtomicLong(0)

    override suspend fun setUp(config: Config) {
        echo = carries.listener(config)
        sink = carries.listener(config)
        scope.launch { echo.serve { echoAll(this) } }
        scope.launch {
            sink.serve {
                val answer = filled(1)
                try {
                    while (true) {
                        drop(chunk)
                        moved.addAndFetch(chunk.toLong())
                        answer.position(0)
                        write(answer, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
                    }
                } catch (_: Exception) {
                    // Teardown closed the connection.
                }
            }
        }
        client = carries.dial(echo)
        request = filled(SIZE)
        others = List(beside) { carries.dial(sink) }
        pouring =
            others.map { other ->
                scope.launch {
                    val bytes = filled(chunk)
                    while (ending.load() == 0L) {
                        bytes.position(0)
                        other.write(bytes, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
                        other.drop(1)
                    }
                }
            }
    }

    /** An op lasts milliseconds beside the others, and what they allocate is counted with it: a pass of the usual 2000 says nothing and lasts minutes. */
    override val allocationOps: Int = 16

    override fun moved(): Long = moved.load()

    override suspend fun op() {
        request.position(0)
        client.write(request, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
        client.drop(SIZE)
    }

    override suspend fun tearDown() {
        ending.store(1)
        pouring.joinAll()
        client.abort()
        others.forEach { it.abort() }
        scope.cancel()
        echo.stopAccepting()
        sink.stopAccepting()
        request.freeIfNeeded()
    }

    private companion object {
        const val SIZE = 64
    }
}
