@file:OptIn(InternalBufferApi::class, InternalIoApi::class, InternalSocketApi::class, EngineApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.foreignByteSegments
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
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.TlsIdentity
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
import java.io.File
import java.util.concurrent.TimeUnit

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * A request written as a header and a body in one gathered write, echoed back and read in full: the shape of an
 * HTTP/1 or MQTT write that holds its header apart from its payload. The score is the round trip's latency; the same
 * source runs on a tree where a write of several buffers is two serial writes and on one where it is one operation.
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

    /** `gather`: one gathered write; `serial`: the header, then the body, as two writes (what a tree without the gather did). */
    @Param("gather")
    var mode: String = "gather"

    /** `true`: both ends over TLS (the test certificate in `bench.certDir`; the client trusts any). */
    @Param("false")
    var tls: Boolean = false

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var header: PlatformBuffer
    private lateinit var payload: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        runBlocking {
            val plain =
                if (readChunkKib == 0) {
                    TransportConfig.Default
                } else {
                    TransportConfig.Default.withIo(IoTuning.Default.withReadBufferSize(readChunkKib.KiB))
                }
            val serverTls: ServerTls = if (tls) TlsServerConfig.of(identity()) else ServerTls.Plaintext
            val clientTls: ClientTls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext
            server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), serverTls, config = plain).orReturn { error("not bound: $it") }
            serverScope.launch { server.serve { echo(this) } }
            client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), clientTls, config = plain).orReturn { error("no connection: $it") }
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
            client.close(Shutdown.DEFAULT_WITHIN)
            server.stopAccepting()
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
                client.write(header, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
                client.write(payload, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
            } else {
                client
                    .write(
                        foreignByteSegments(listOf(header, payload)) { },
                        Deadline.Within(IO_TIMEOUT),
                    ).orReturn { error("write failed: $it") }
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
            // Trial teardown closed the connection.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }

    private fun identity(): TlsIdentity {
        val dir = System.getProperty("bench.certDir") ?: error("bench.certDir is not set")
        return TlsIdentity.Pem(
            BufferFactory.Default.wrap(File(dir, "cert.crt").readBytes()),
            BufferFactory.Default.wrap(File(dir, "cert.key").readBytes()),
        )
    }

    private companion object {
        const val HEADER = 64
    }
}
