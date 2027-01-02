@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp.bogo

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindLoopback
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.writeAll
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TlsResumption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** What one shim run answers the runner: the exit code, and the text its stderr carries (the runner matches expected errors in it). */
internal class ShimAnswer(
    val exit: Int,
    val stderr: String,
) {
    companion object {
        val Passed = ShimAnswer(0, "")

        fun failed(why: String) = ShimAnswer(1, why + "\n")

        fun unimplemented(flag: String) = ShimAnswer(BogoFlags.SHIM_UNIMPLEMENTED, "unimplemented flag $flag\n")
    }
}

/** How a shim reads the runner's key and certificate files: the platform's, handed in. */
internal fun interface BogoFiles {
    fun read(path: String): ByteArray
}

/**
 * BoGo's shim over our PUBLIC connection types ([TcpConnection.connect], [TcpListener]): what the runner asks of the shim
 * (`bssl_shim.cc` DoExchange) is done on a [TcpConnection]: handshake, the "hello" the shim may write first, then every byte read
 * is written back xor 0xff until the peer's close_notify, then our own close_notify.
 *
 * The runner always listens and the shim always dials, also as a TLS server. A [TcpConnection] has no server role on a
 * connection we dialled, so the server shim binds our TLS [TcpListener] on loopback and BRIDGES: the runner's TCP connection and
 * a connection to our listener are joined by a byte pump, which changes no byte (and splits no record the runner sent beyond what
 * TCP does itself).
 */
internal class BogoShim(
    private val files: BogoFiles,
) {
    suspend fun run(args: List<String>): ShimAnswer {
        val flags =
            when (val parsed = BogoFlags.parse(args)) {
                is BogoFlags.Parsed.Unsupported -> return ShimAnswer.unimplemented(parsed.flag)
                is BogoFlags.Parsed.Ok -> parsed
            }
        flags.refusedByOurApi()?.let { return ShimAnswer.unimplemented(it) }
        val port = flags.int("-port") ?: return ShimAnswer.failed("no -port")
        val connections = (flags.int("-resume-count") ?: 0) + 1
        return try {
            if (flags.has("-server")) serve(flags, port, connections) else dial(flags, port, connections)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ShimAnswer.failed("shim threw ${e::class.simpleName}: ${e.message}")
        }
    }

    /** The flag (with its reason) whose value or meaning no option of ours can honour, or null. */
    private fun BogoFlags.Parsed.Ok.refusedByOurApi(): String? {
        // The client's minimum version is not an option (TlsConfig has none), the server's is Tls12 or Tls13 only.
        int("-min-version")?.let { v ->
            if (!has("-server") || (v != WIRE_TLS12 && v != WIRE_TLS13)) return "-min-version=$v"
        }
        // A session is resumed by the connection when its cache has one; there is no way to forbid it, or to ask for none.
        if (has("-no-ticket")) return "-no-ticket"
        if (has("-expect-no-session")) return "-expect-no-session"
        text("-advertise-alpn")?.let { if (BogoFlags.alpnList(it) == null) return "-advertise-alpn=malformed" }
        return null
    }

    private fun protocolsOf(names: List<String>): List<ApplicationProtocol>? =
        try {
            names.map(::ApplicationProtocol)
            // swallowed-cause-ok: ApplicationProtocol's own typed refusal of the name is the answer (unimplemented)
        } catch (e: Exception) {
            null
        }

    private suspend fun dial(
        flags: BogoFlags.Parsed.Ok,
        port: Int,
        connections: Int,
    ): ShimAnswer {
        var tls = TlsConfig.Insecure
        // A client with its own certificate (the runner asks for one with ClientAuth tests): the same two files a server takes.
        val certFile = flags.text("-cert-file")
        val keyFile = flags.text("-key-file")
        if (certFile != null && keyFile != null) {
            tls =
                tls.withClientIdentity(
                    TlsIdentity.Pem(BufferFactory.Default.wrap(files.read(certFile)), BufferFactory.Default.wrap(files.read(keyFile))),
                )
        }
        flags.text("-advertise-alpn")?.let { wire ->
            val offered =
                protocolsOf(BogoFlags.alpnList(wire)!!) ?: return ShimAnswer.unimplemented("-advertise-alpn=invalid-by-construction")
            tls = tls.withApplicationProtocols(offered)
        }
        for (index in 0 until connections) {
            val resumed = index > 0
            val outcome = TcpConnection.connect(Dial(RUNNER_HOST, port), tls, config = TransportConfig.Default)
            val connection =
                outcome.fold(
                    { it },
                    { failure -> return ShimAnswer.failed("connection $index: handshake failed: ${failure::class.simpleName}: $failure") },
                )
            try {
                exchange(connection, flags, index, resumed)?.let { return it }
            } finally {
                connection.abort()
            }
        }
        return ShimAnswer.Passed
    }

    /** One connection's checks and exchange; null when it went as asked. */
    private suspend fun exchange(
        connection: TcpConnection,
        flags: BogoFlags.Parsed.Ok,
        index: Int,
        resumed: Boolean,
    ): ShimAnswer? {
        val negotiated =
            connection.tls as? Tls.Negotiated ?: return ShimAnswer.failed("connection $index: no TLS was negotiated")
        flags.int("-expect-version")?.let { want ->
            if (negotiated.version.wire != want) {
                return ShimAnswer.failed("connection $index: version ${negotiated.version.wire}, expected $want")
            }
        }
        flags.text("-expect-alpn")?.let { want ->
            val got = (negotiated.alpn as? ProtocolNegotiation.Agreed)?.protocol?.name
            if (got != want) return ShimAnswer.failed("connection $index: ALPN $got, expected $want")
        }
        if (resumed) {
            val reused =
                when (negotiated.resumption) {
                    TlsResumption.Ticket, TlsResumption.SessionId, TlsResumption.Resumed -> true
                    TlsResumption.Full -> false
                    TlsResumption.Unreported -> return ShimAnswer.failed("connection $index: the resumption is not reported")
                }
            if (reused == flags.has("-expect-session-miss")) {
                return ShimAnswer.failed("connection $index: session ${if (reused) "reused" else "not reused"}, expected the opposite")
            }
        }
        return echo(connection, flags, resumed)
    }

    /** DoExchange: "hello" first when asked, then the xor echo until the peer ends, then our close_notify. */
    private suspend fun echo(
        connection: TcpConnection,
        flags: BogoFlags.Parsed.Ok,
        resumed: Boolean,
    ): ShimAnswer? {
        val writesFirst = if (resumed && flags.has("-on-resume-shim-writes-first")) true else flags.has("-shim-writes-first")
        if (writesFirst) {
            send(connection, "hello".encodeToByteArray())?.let { return ShimAnswer.failed("write: $it") }
        }
        if (!flags.has("-shim-shuts-down")) {
            while (true) {
                val chunk = receive(connection)
                when (chunk) {
                    is Received.Data -> {
                        val flipped = ByteArray(chunk.bytes.size) { (chunk.bytes[it].toInt() xor 0xff).toByte() }
                        send(connection, flipped)?.let { return ShimAnswer.failed("write: $it") }
                    }
                    is Received.Ended -> if (chunk.clean) break else return ShimAnswer.failed("read ended: ${chunk.why}")
                }
            }
        }
        val closed = connection.closeWrite()
        var closeFailure: String? = null
        // Network.framework says goodbye only with a close of both directions (HalfCloseNotOnTheWire): the caller's close, right after this.
        closed.fold({ }, { if (it != HalfCloseNotOnTheWire) closeFailure = "close_notify not sent: $it" })
        closeFailure?.let { return ShimAnswer.failed(it) }
        if (flags.has("-shim-shuts-down") && flags.has("-check-close-notify")) {
            val after = receive(connection)
            if (!(after is Received.Ended && after.clean)) return ShimAnswer.failed("peer's close_notify not read: $after")
        }
        return null
    }

    private sealed interface Received {
        class Data(
            val bytes: ByteArray,
        ) : Received

        class Ended(
            val clean: Boolean,
            val why: String,
        ) : Received
    }

    private suspend fun receive(connection: TcpConnection): Received =
        connection.read(Deadline.Within(READ_LIMIT)) { copy() }.fold(
            { buffer ->
                val bytes = buffer.readByteArray(buffer.remaining())
                buffer.freeIfNeeded()
                Received.Data(bytes)
            },
            { why -> Received.Ended(why === End.PeerFinished, "${why::class.simpleName}: $why") },
        )

    private suspend fun send(
        connection: TcpConnection,
        bytes: ByteArray,
    ): String? =
        try {
            val buffer = BufferFactory.Default.wrap(bytes)
            connection.writeAll(buffer)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            "${e::class.simpleName}: ${e.message}"
        }

    // ---- the server role ----------------------------------------------------------------------------------------------

    private suspend fun serve(
        flags: BogoFlags.Parsed.Ok,
        runnerPort: Int,
        connections: Int,
    ): ShimAnswer {
        val certFile = flags.text("-cert-file") ?: return ShimAnswer.unimplemented("server-without-cert")
        val keyFile = flags.text("-key-file") ?: return ShimAnswer.unimplemented("server-without-key")
        var tls =
            TlsServerConfig.of(
                TlsIdentity.Pem(
                    BufferFactory.Default.wrap(files.read(certFile)),
                    BufferFactory.Default.wrap(files.read(keyFile)),
                ),
            )
        flags.text("-select-alpn")?.let { name ->
            tls =
                tls.withApplicationProtocols(
                    protocolsOf(listOf(name)) ?: return ShimAnswer.unimplemented("-select-alpn=invalid-by-construction"),
                )
        }
        flags.int("-min-version")?.let {
            tls =
                tls.withMinimumVersion(if (it == WIRE_TLS13) MinimumTlsVersion.Tls13 else MinimumTlsVersion.Tls12)
        }
        val listener =
            TcpListener
                .bindLoopback(0, TransportConfig.Default, tls = tls)
                .fold({ it }, { return ShimAnswer.failed("our TLS listener did not bind: $it") })
        var answer: ShimAnswer = ShimAnswer.Passed
        try {
            coroutineScope {
                val handled = Handoff()
                val serving =
                    launch(Dispatchers.Default) {
                        listener.serve {
                            val connection = this
                            handled.result.complete(
                                try {
                                    handled.started.complete(Unit)
                                    val negotiated = connection.tls as? Tls.Negotiated
                                    val index = handled.index
                                    when {
                                        negotiated == null -> ShimAnswer.failed("connection $index: no TLS was negotiated")
                                        else -> exchange(connection, flags, index, index > 0) ?: ShimAnswer.Passed
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    ShimAnswer.failed("handler threw ${e::class.simpleName}: ${e.message}")
                                },
                            )
                        }
                    }
                try {
                    for (index in 0 until connections) {
                        handled.next(index)
                        val wire = bridge(runnerPort, listener.port.number)
                        if (!handled.started.isCompleted) {
                            answer = ShimAnswer.failed("connection $index: the handshake did not finish; ${wire.describe()}")
                            break
                        }
                        val result = withTimeoutOrNull(HANDLER_GRACE) { handled.result.await() }
                        if (result == null || result.exit != 0) {
                            answer = result ?: ShimAnswer.failed("connection $index: the handler did not end")
                            break
                        }
                    }
                } finally {
                    serving.cancelAndJoin()
                }
            }
        } finally {
            listener.stopAccepting()
        }
        return answer
    }

    /** The handler's side of the current connection. */
    private class Handoff {
        var index = 0
        var started = CompletableDeferred<Unit>()
        var result = CompletableDeferred<ShimAnswer>()

        fun next(i: Int) {
            index = i
            started = CompletableDeferred()
            result = CompletableDeferred()
        }
    }

    /** What the bridge saw our server put on the wire. */
    private class Wire {
        val fromServer = ArrayList<Byte>()

        /** The plaintext alerts (record type 21) our server sent: handshake refusals before encryption starts. */
        fun describe(): String {
            val alerts = ArrayList<String>()
            var at = 0
            while (at + 5 <= fromServer.size) {
                val type = fromServer[at].toInt() and 0xff
                val length = ((fromServer[at + 3].toInt() and 0xff) shl 8) or (fromServer[at + 4].toInt() and 0xff)
                if (at + 5 + length > fromServer.size) break
                if (type == 21 && length == 2) {
                    alerts += "alert level ${fromServer[at + 5]} description ${fromServer[at + 6].toInt() and 0xff}"
                }
                at += 5 + length
            }
            return "server sent ${fromServer.size} bytes" + if (alerts.isEmpty()) ", no plaintext alert" else ", " + alerts.joinToString()
        }
    }

    /** Joins the runner's connection and one to our listener until both directions have ended. */
    private suspend fun bridge(
        runnerPort: Int,
        listenerPort: Int,
    ): Wire {
        val wire = Wire()
        val toRunner =
            TcpConnection.connect(Dial(RUNNER_HOST, runnerPort), ClientTls.Plaintext, config = TransportConfig.Default).fold({
                it
            }, { error("runner not reached: $it") })
        val toServer =
            TcpConnection
                .connect(
                    Dial("127.0.0.1", listenerPort),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default,
                ).fold({ it }, { error("listener not reached: $it") })
        try {
            coroutineScope {
                val a = launch(Dispatchers.Default) { pump(toRunner, toServer, null) }
                val b = launch(Dispatchers.Default) { pump(toServer, toRunner, wire) }
                a.join()
                b.join()
            }
        } finally {
            toRunner.abort()
            toServer.abort()
        }
        return wire
    }

    private suspend fun pump(
        from: TcpConnection,
        to: TcpConnection,
        record: Wire?,
    ) {
        while (true) {
            val chunk = receive(from)
            if (chunk !is Received.Data) {
                if (chunk is Received.Ended && chunk.clean) {
                    to.closeWrite()
                } else {
                    to.abort()
                }
                return
            }
            record?.let { w -> chunk.bytes.forEach { w.fromServer += it } }
            if (send(to, chunk.bytes) != null) {
                from.abort()
                return
            }
        }
    }

    companion object {
        /** The runner listens on IPv6 loopback (`accept tcp [::1]:port`). */
        const val RUNNER_HOST = "[::1]"
        const val WIRE_TLS12 = 0x0303
        const val WIRE_TLS13 = 0x0304
        val READ_LIMIT = 15.seconds
        val HANDLER_GRACE = 15.seconds
    }
}
