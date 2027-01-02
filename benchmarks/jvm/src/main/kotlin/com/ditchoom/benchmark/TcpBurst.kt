@file:OptIn(InternalSocketApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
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

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * Many small writes from concurrent callers on one connection, until the peer has read every byte: where packing
 * (several callers' writes in one `writev`) and the caller's inline write show. Messages per second.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
open class TcpBurst {
    @Param("16")
    var size: Int = 0

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private val received = AtomicLong()
    private lateinit var messages: Array<PlatformBuffer>

    @Setup(Level.Trial)
    fun setUp() {
        runBlocking {
            server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
            serverScope.launch { server.serve { drain(this) } }
            client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
        }
        messages =
            Array(WRITERS * PER_WRITER) {
                BufferFactory.Default.allocate(size.bytes).also { b ->
                    repeat(size) { b.writeByte(7) }
                    b.resetForRead()
                }
            }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking {
            client.close(Shutdown.DEFAULT_WITHIN)
            server.stopAccepting()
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
                            client.write(m, Deadline.UntilClosed).orReturn { error("write failed: $it") }
                        }
                    }
                }
            }
        }
        while (received.get() < target) Thread.onSpinWait()
    }

    private suspend fun drain(peer: TcpConnection) {
        try {
            while (true) {
                received.addAndGet(
                    peer
                        .read(Deadline.UntilClosed) {
                            val n = remaining
                            skip()
                            n.toLong()
                        }.fold({ it }, { break }),
                )
            }
        } catch (_: Exception) {
            // Trial teardown closed the connection.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }

    private companion object {
        const val WRITERS = 16
        const val PER_WRITER = 64
    }
}
