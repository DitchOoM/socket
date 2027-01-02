@file:OptIn(InternalIoApi::class, InternalSocketApi::class, EngineApi::class)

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
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * The same long-lived round trip as [QuicLongLivedStreamRoundTrip], over this library's TCP socket:
 * the reference that says how much of a QUIC round trip is QUIC (crypto, quiche, the driver loop)
 * and how much is the coroutine and socket plumbing both transports share.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@OptIn(InternalSocketApi::class)
open class TcpRoundTrip {
    @Param("64", "1024")
    var size: Int = 0

    /** The deadline passed to every read and write: `30s`, or `infinite`, the default policy. */
    @Param("30s")
    var deadline: String = "30s"

    private var ioDeadline: Duration = IO_TIMEOUT

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var request: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        ioDeadline = if (deadline == "infinite") Duration.INFINITE else IO_TIMEOUT
        runBlocking {
            server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
            serverScope.launch { server.serve { echo(this) } }
            client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
        }
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking {
            client.close(Shutdown.DEFAULT_WITHIN)
            server.stopAccepting()
        }
        serverScope.cancel()
        request.freeIfNeeded()
    }

    @Benchmark
    fun roundTrip(): Int =
        runBlocking {
            request.position(0)
            client.write(request, policy(ioDeadline)).orReturn { error("write failed: $it") }
            var got = 0
            while (got < size) {
                got +=
                    client
                        .read(policy(ioDeadline)) {
                            val n = remaining
                            skip()
                            n
                        }.fold({ it }, { break })
            }
            got
        }

    private suspend fun echo(peer: TcpConnection) {
        try {
            while (true) {
                peer
                    .read(policy(if (ioDeadline.isInfinite()) ioDeadline else ioDeadline * 20)) {
                        peer.write(unguarded(), policy(ioDeadline)).orReturn { error("write failed: $it") }
                    }.fold({ }, { break })
            }
        } catch (_: Exception) {
            // Trial teardown closed the connection.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }
}

private fun policy(deadline: Duration): Deadline = if (deadline.isInfinite()) Deadline.UntilClosed else Deadline.Within(deadline)
