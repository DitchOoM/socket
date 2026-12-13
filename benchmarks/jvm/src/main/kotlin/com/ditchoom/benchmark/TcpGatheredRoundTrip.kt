@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.BoundServer
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.ServerSocket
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

/**
 * A request written as a header and a body in one `writeGathered` call, echoed back and read in full: the shape of an
 * HTTP/1 or MQTT write that holds its header apart from its payload. The score is the round trip's latency; the same
 * source runs on a tree where `writeGathered` is two serial writes and on one where it is one operation.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@OptIn(InternalSocketApi::class)
open class TcpGatheredRoundTrip {
    @Param("1024", "65536")
    var body: Int = 0

    /** One read's room in KiB on both ends; 0 keeps the default (64 KiB). A body sweep across the chunk edge reads this. */
    @Param("0")
    var readChunkKib: Int = 0

    /** `gather`: one `writeGathered`; `serial`: the header, then the body, as two writes (what a tree without the gather did). */
    @Param("gather")
    var mode: String = "gather"

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: BoundServer
    private lateinit var client: ClientSocket
    private lateinit var header: PlatformBuffer
    private lateinit var payload: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        runBlocking {
            val config =
                if (readChunkKib == 0) {
                    TransportConfig.Default
                } else {
                    TransportConfig.Default.withIo(IoTuning.Default.withReadBufferSize(readChunkKib.KiB))
                }
            server = ServerSocket.bind(0, config, host = "127.0.0.1").orReturn { error("not bound: $it") }
            serverScope.launch { server.serve { echo(this) } }
            client = ClientSocket.connect("127.0.0.1", server.port, config).orReturn { error("no connection: $it") }
        }
        header = BufferFactory.Default.allocate(HEADER.bytes)
        repeat(HEADER) { header.writeByte('h'.code.toByte()) }
        header.resetForRead()
        payload = BufferFactory.Default.allocate(body.bytes)
        repeat(body) { payload.writeByte('b'.code.toByte()) }
        payload.resetForRead()
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking {
            client.close()
            server.close()
        }
        serverScope.cancel()
        header.freeIfNeeded()
        payload.freeIfNeeded()
    }

    @Benchmark
    fun gatheredRoundTrip(): Int =
        runBlocking {
            header.position(0)
            payload.position(0)
            if (mode == "serial") {
                client.write(header, IO_TIMEOUT)
                client.write(payload, IO_TIMEOUT)
            } else {
                client.writeGathered(listOf(header, payload), IO_TIMEOUT)
            }
            var got = 0
            while (got < HEADER + body) {
                got +=
                    client
                        .read(Deadline.Within(IO_TIMEOUT)) {
                            val n = remaining
                            skip()
                            n
                        }.fold({ it }, { break })
            }
            got
        }

    private suspend fun echo(peer: ClientSocket) {
        try {
            while (true) {
                peer
                    .read(Deadline.Within(IO_TIMEOUT * 20)) { peer.writeFully(unguarded(), IO_TIMEOUT) }
                    .fold({ }, { break })
            }
        } catch (_: Exception) {
            // Trial teardown closed the connection.
        } finally {
            peer.close()
        }
    }

    private companion object {
        const val HEADER = 64
    }
}
