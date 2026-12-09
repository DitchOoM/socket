package com.ditchoom.socket.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.BoundServer
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.allocate
import com.ditchoom.socket.bind
import com.ditchoom.socket.connect
import com.ditchoom.socket.read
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

/**
 * The same long-lived round trip as [QuicLongLivedStreamRoundTrip], over this library's TCP socket:
 * the reference that says how much of a QUIC round trip is QUIC (crypto, quiche, the driver loop)
 * and how much is the coroutine and socket plumbing both transports share.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class TcpRoundTrip {
    @Param("64", "1024")
    var size: Int = 0

    /** The deadline passed to every read and write: `30s`, or `infinite`, the default policy. */
    @Param("30s")
    var deadline: String = "30s"

    private var ioDeadline: Duration = IO_TIMEOUT

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: BoundServer
    private lateinit var client: ClientSocket
    private lateinit var request: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        ioDeadline = if (deadline == "infinite") Duration.INFINITE else IO_TIMEOUT
        runBlocking {
            server = ServerSocket.bind(0, host = "127.0.0.1").orReturn { error("not bound: $it") }
            serverScope.launch { server.serve { echo(this) } }
            client = ClientSocket.connect("127.0.0.1", server.port).orReturn { error("no connection: $it") }
        }
        request = BufferFactory.Default.allocate(size)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking {
            client.close()
            server.close()
        }
        serverScope.cancel()
        request.freeIfNeeded()
    }

    @Benchmark
    fun roundTrip(): Int =
        runBlocking {
            request.position(0)
            client.writeFully(request, ioDeadline)
            var got = 0
            while (got < size) {
                got +=
                    client
                        .read(policy(ioDeadline)) {
                            val n = it.remaining
                            it.skip()
                            n
                        }.fold({ it }, { break })
            }
            got
        }

    private suspend fun echo(peer: ClientSocket) {
        val scratch = BufferFactory.Default.allocate(SCRATCH_BYTES)
        try {
            while (true) {
                peer
                    .read(policy(if (ioDeadline.isInfinite()) ioDeadline else ioDeadline * 20)) { lent ->
                        while (lent.remaining > 0) {
                            scratch.resetForWrite()
                            lent.readInto(scratch)
                            scratch.resetForRead()
                            peer.writeFully(scratch, ioDeadline)
                        }
                    }.fold({ }, { break })
            }
        } catch (_: Exception) {
            // Trial teardown closed the connection.
        } finally {
            scratch.freeNativeMemory()
            peer.close()
        }
    }
}

private const val SCRATCH_BYTES = 64 * 1024

private fun policy(deadline: Duration): ReadPolicy = if (deadline.isInfinite()) ReadPolicy.UntilClosed else ReadPolicy.Bounded(deadline)
