@file:OptIn(InternalSocketApi::class, ExperimentalAtomicApi::class, InternalIoApi::class, ExperimentalDatagramApi::class, InternalDatagramLoopApi::class, EngineApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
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
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.OnePeerDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/** One UDP echo pair on loopback: a bound echo server and a connected client. */
internal class UdpPair(
    private val size: Int,
    private val host: String,
) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: AnyPeerDatagramChannel
    private lateinit var client: OnePeerDatagramChannel
    private lateinit var request: PlatformBuffer

    suspend fun setUp() {
        server = UdpSocket.bind(BindTo.at(IpAddress(host), LocalPort.Ephemeral))
        serverScope.launch {
            try {
                while (true) {
                    val got = server.receiveCopied() as? CopiedReceive.Received ?: break
                    val d = got.datagram
                    server.send(d.peer, d.payload)
                    d.payload.freeIfNeeded()
                }
            } catch (_: Exception) {
                // Teardown closed the channel.
            }
        }
        client = UdpSocket.connect(Dial(host, server.localAddress.port.number), BindTo.at(IpAddress(host), LocalPort.Ephemeral))
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('u'.code.toByte()) }
        request.resetForRead()
    }

    suspend fun roundTrip() {
        request.position(0)
        client.send(request)
        val got = client.receiveCopied() as CopiedReceive.Received
        got.datagram.payload.freeIfNeeded()
    }

    fun tearDown() {
        client.close()
        server.close()
        serverScope.cancel()
        request.freeIfNeeded()
    }
}

/** A [size]-byte datagram sent to a UDP echo and read back: UDP's round trip on one connected channel. */
internal class UdpEcho(
    private val size: Int,
    private val host: String = "127.0.0.1",
) : Bench("udpEcho$size${hostSuffix(host)}", Bench.Kind.Latency) {
    private val pair = UdpPair(size, host)

    override suspend fun setUp(config: Config) = pair.setUp()

    override suspend fun tearDown() = pair.tearDown()

    override suspend fun op() = pair.roundTrip()
}

/**
 * One process using TCP and UDP together: an op is a [size]-byte TCP round trip and a [size]-byte UDP round trip, started at the same
 * time, so their operations are in the process's ring (or rings) at once. The latency is the pair's, the later of the two.
 */
internal class TcpUdpMixed(
    private val size: Int,
    private val host: String = "127.0.0.1",
) : Bench("tcpUdpMixed$size${hostSuffix(host)}", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var request: PlatformBuffer
    private val udp = UdpPair(size, host)

    override suspend fun setUp(config: Config) {
        server = tcpOwner.bindTcp(BindTo.at(IpAddress(host), LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { echo(this) } }
        client = tcpOwner.connectTcp(Dial(host, server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
        udp.setUp()
    }

    override suspend fun tearDown() {
        client.close()
        server.stopAccepting()
        serverScope.cancel()
        request.freeIfNeeded()
        udp.tearDown()
    }

    override suspend fun op() {
        coroutineScope {
            val u = async(Dispatchers.Default) { udp.roundTrip() }
            tcpRoundTrip()
            u.await()
        }
    }

    private suspend fun tcpRoundTrip() {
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
                    .read(Deadline.Within(IO_TIMEOUT * 20)) { peer.write(unguarded(), Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") } }
                    .fold({ }, { break })
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.close()
        }
    }
}

private fun hostSuffix(host: String): String = if (host == "::1") "V6" else ""
