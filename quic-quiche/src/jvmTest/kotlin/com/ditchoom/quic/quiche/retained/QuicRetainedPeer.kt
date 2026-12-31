@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic.quiche.retained

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ExperimentalMultipathApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.fold
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.connectOnTheCore
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.echoConnection
import com.ditchoom.quic.quiche.serveQuic
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.tls.ApplicationProtocol
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** The QUIC clients of a server-side retained-memory case, in a JVM of its own: `<port>` and what they do as the arguments, then a connection count per stdin line; prints `DONE <total>`. Dies with its parent. */
internal object QuicRetainedPeer {
    private val held = ArrayList<QuicConnection>()

    /** Streams opened and ended, on the one connection of the mode `streams`. */
    private var streams = 0

    @JvmStatic
    fun main(args: Array<String>) {
        if (args[0] == "serve") return serve(args[1], args[2], args.getOrNull(3))
        val port = args[0].toInt()
        val mode = args.getOrNull(1)
        val stdin = BufferedReader(InputStreamReader(System.`in`))
        Thread {
            while (true) {
                val line = stdin.readLine() ?: break
                try {
                    recordedBlocking { dial(port, line.trim().toInt(), mode) }
                    println("DONE ${if (mode == STREAMS) streams else held.size}")
                } catch (e: Throwable) {
                    println("FAIL $e")
                }
                System.out.flush()
            }
            Runtime.getRuntime().halt(0)
        }.also { it.isDaemon = true }.start()
        println("READY")
        System.out.flush()
        Thread.sleep(Long.MAX_VALUE)
    }

    /** An echo server whose connections idle for 30 minutes, not the 30 s of QuicEchoTestServer: the client side's thousands of connections take longer than that to open. Prints `READY port=<p>`. */
    private fun serve(
        certificate: String,
        key: String,
        mode: String?,
    ) {
        Thread {
            while (System.`in`.read() >= 0) Unit
            Runtime.getRuntime().halt(0)
        }.also { it.isDaemon = true }.start()
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .let { if (mode == SEVERAL) it.withMultipath(QuicMultipath.OneSpare) else it }
        recordedBlocking {
            serveQuic(
                QuicTlsConfig.of(pemIdentity(pathOf(certificate), pathOf(key))),
                options.forServer(),
                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
            ) { listener ->
                println("READY port=${listener.port.number}")
                System.out.flush()
                listener.serve { echoConnection(this) }
            }
        }
    }

    private suspend fun dial(
        port: Int,
        count: Int,
        mode: String?,
    ) {
        if (mode == STREAMS) {
            if (held.isEmpty()) held += connectEchoed(port, echoed = false)
            repeat(count) { echoStream(held.single()) }
            streams += count
            return
        }
        repeat(count) {
            held +=
                when (mode) {
                    "ends-unread" -> connectEchoed(port, echoed = false).also { sendOneAndClose(it) }
                    SEVERAL -> connectEchoed(port, options = retainedSeveralOptions)
                    else -> connectEchoed(port, echoed = mode != "no-stream")
                }
        }
    }

    /** The mode in which both ends agree on multipath; on the loopback interface no second path is there to open. */
    const val SEVERAL = "several"

    /** The mode in which every count is of streams, on one connection. */
    const val STREAMS = "streams"

    /** One byte on a finished stream, which the server's quiche acknowledges, and the connection's close. */
    private suspend fun sendOneAndClose(connection: QuicConnection) {
        val (send, _) = connection.open().getOrElse { error("no stream: $it") }
        val one = connection.bufferFactory.allocate(1.bytes)
        one.writeByte(7)
        one.resetForRead()
        try {
            send.seam.write(one, SendEnd.Finish, Deadline.Within(30.seconds))
        } finally {
            one.freeIfNeeded()
        }
        connection.close()
    }
}

internal val retainedClientOptions =
    QuicClientOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("test")))
        .withCertificateCheck(QuicCertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(30.minutes) as IdleTimeout.After.Made.Ok).timeout)

internal val retainedSeveralOptions = retainedClientOptions.withMultipath(QuicMultipath.OneSpare)

/** Connects to a server on loopback [port], sends one byte on a stream, reads it back and finishes the stream: the connection is then idle. */
internal suspend fun connectEchoed(
    port: Int,
    echoed: Boolean = true,
    options: QuicClientOptions = retainedClientOptions,
): QuicConnection =
    connectEchoedWith(
        port,
        com.ditchoom.transport.TransportConfig.Default
            .leaked(),
        {},
        echoed,
        options = options,
    )

internal suspend fun connectEchoedWith(
    port: Int,
    transport: com.ditchoom.transport.TransportConfig,
    phase: (String) -> Unit,
    echoed: Boolean = true,
    factory: com.ditchoom.buffer.BufferFactory? = null,
    options: QuicClientOptions = retainedClientOptions,
): QuicConnection {
    val connection: QuicConnection =
        if (factory == null) {
            connectQuic(
                Dial("127.0.0.1", port),
                options,
                transport,
                timeout = 60.seconds,
            ).getOrElse { error("no connection: $it") }
        } else {
            com.ditchoom.quic.quiche.core.edge
                .connectOnTheCore(
                    Dial("127.0.0.1", port),
                    options,
                    transport,
                    com.ditchoom.quic.quiche.core.edge.ConnectDeadline
                        .after(60.seconds, realClock.clocks),
                    factory,
                    loops = realClock.loops,
                ).getOrElse { error("no connection: $it") }
        }
    if (!echoed) return connection
    phase("stream")
    echoStream(connection)
    return connection
}

/** Opens a stream on [connection], sends one byte and finishes it, reads the echo and the end. */
internal suspend fun echoStream(connection: QuicConnection) {
    val (send, receive) = connection.open().getOrElse { error("no stream: $it") }
    val one = connection.bufferFactory.allocate(1.bytes)
    try {
        one.writeByte(7)
        one.position(0)
        one.setLimit(1)
        send.seam.write(one, SendEnd.Finish, Deadline.Within(30.seconds))
    } finally {
        one.freeIfNeeded()
    }
    var got = 0
    val policy = Deadline.Within(30.seconds)
    while (got < 1) {
        if (receive.seam.read(policy) { got += it.remaining() }.fold({ false }, { true })) break
    }
    check(got == 1) { "no echo" }
    while (receive.seam.read(policy) { }.fold({ true }, { false })) Unit
}
