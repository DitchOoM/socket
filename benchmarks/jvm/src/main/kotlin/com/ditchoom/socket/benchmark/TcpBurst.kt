package com.ditchoom.socket.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.allocate
import com.ditchoom.socket.connect
import com.ditchoom.socket.nio.SelectorServerSocket
import com.ditchoom.socket.useAsyncChannels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/**
 * Many small writes from concurrent callers on one connection, until the peer has read every byte: where packing
 * (several callers' writes in one `writev`) and the caller's inline write show. Messages per second.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
open class TcpBurst {
    /** `nio2`, `nio` or `loop`, as in [TcpRoundTrip]. */
    @Param("nio2")
    var backend: String = "nio2"

    @Param("16")
    var size: Int = 0

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: ServerSocket
    private lateinit var client: ClientToServerSocket
    private val received = AtomicLong()
    private lateinit var messages: Array<PlatformBuffer>

    @Setup(Level.Trial)
    fun setUp() {
        useAsyncChannels = backend == "nio2"
        useOwnedLoop(backend == "loop")
        runBlocking {
            server = if (backend == "nio") SelectorServerSocket() else ServerSocket.allocate()
            val accepted = server.bind(0, "127.0.0.1")
            serverScope.launch { accepted.collect { peer -> launch { drain(peer) } } }
            client = ClientSocket.connect(server.port(), "127.0.0.1")
        }
        messages =
            Array(WRITERS * PER_WRITER) {
                BufferFactory.Default.allocate(size).also { b ->
                    repeat(size) { b.writeByte(7) }
                    b.resetForRead()
                }
            }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking {
            client.close()
            server.close()
        }
        serverScope.cancel()
        messages.forEach { it.freeIfNeeded() }
    }

    @Benchmark
    @OperationsPerInvocation(WRITERS * PER_WRITER)
    fun burst() {
        val target = received.get() + WRITERS.toLong() * PER_WRITER * size
        runBlocking(Dispatchers.Default) {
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
        while (received.get() < target) Thread.onSpinWait()
    }

    private suspend fun drain(peer: ClientSocket) {
        try {
            while (true) {
                when (val r = peer.read(Duration.INFINITE)) {
                    is ReadResult.Data ->
                        try {
                            received.addAndGet(r.buffer.remaining().toLong())
                        } finally {
                            r.buffer.freeIfNeeded()
                        }
                    ReadResult.End, ReadResult.Reset -> break
                }
            }
        } catch (_: Exception) {
            // Trial teardown closed the connection.
        } finally {
            peer.close()
        }
    }

    private companion object {
        const val WRITERS = 16
        const val PER_WRITER = 64
    }
}
