@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The test certificate ([AlpnTestCertificate]) as a server identity, from buffers the library does not keep. */
internal fun testServerIdentity(): TlsIdentity =
    TlsIdentity.Pem(
        BufferFactory.Default.wrap(AlpnTestCertificate.CERT_PEM.encodeToByteArray()),
        BufferFactory.Default.wrap(AlpnTestCertificate.KEY_PEM.encodeToByteArray()),
    )

internal fun testServerTls(): TlsServerConfig = TlsServerConfig.of(testServerIdentity())

/** Every event the server's observer saw. */
internal class ServerEvents {
    val channel = Channel<Observed>(Channel.UNLIMITED)
    val observer = Observer { channel.trySend(it) }

    suspend inline fun <reified T : Observed> next(): T {
        while (true) {
            val e = withTimeout(10.seconds) { channel.receive() }
            if (e is T) return e
        }
    }
}

/**
 * Binds a TLS server on loopback answering with [handler] (echo by default), runs [block] with its port, and unbinds. Where
 * the platform cannot terminate TLS on a TCP server the test is recorded as skipped, with the typed reason, and [block] does
 * not run: the bind answers [ConnectionFailureReason.TlsIdentityUnusable] with [TlsIdentityFault.ServerTlsUnsupported].
 */
internal suspend fun withTlsServer(
    site: KClass<*>,
    tls: TlsServerConfig = testServerTls(),
    config: TransportConfig = TransportConfig.Default.leaked(),
    handler: suspend TcpConnection.() -> Unit = { echoUntilEnd() },
    at: IpAddress = IpAddress("127.0.0.1"),
    block: suspend CoroutineScope.(port: Int) -> Unit,
) {
    val bound = TcpListener.bind(BindTo.at(at, LocalPort.Ephemeral), tls, config = config)
    val server =
        bound.fold({ it }, { why ->
            val reason = (why as? com.ditchoom.transport.NotBound.BadSetup.TlsSetup)?.fault
            if (reason == TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported)) {
                recordSkip(
                    site,
                    SkipReason.TransportUnavailable("TCP server TLS is not implemented on this platform yet: $why"),
                    gate = SkipGate.HostCannotProvideIt("server TLS"),
                )
                return
            }
            error("not bound: $why")
        })
    try {
        coroutineScope {
            // Off the test's own thread: a test may block it (JSSE's blocking calls) while its server must go on.
            val serving = launch(Dispatchers.Default) { server.serve(handler = handler) }
            try {
                block(server.port.number)
            } finally {
                serving.cancelAndJoin()
            }
        }
    } finally {
        server.stopAccepting()
    }
}

/** Writes back everything read, until the peer ends its direction; then ends ours (close_notify, FIN). */
internal suspend fun TcpConnection.echoUntilEnd() {
    while (true) {
        val chunk = readCopyOrNull(Deadline.Within(20.seconds)) ?: break
        writeAll(chunk)
        chunk.freeIfNeeded()
    }
    closeWriteIfPossible()
}

/** [echoUntilEnd] for an engine no connection was made over. */
@kotlin.jvm.JvmName("echoEngineUntilEnd")
internal suspend fun TcpEngine.echoUntilEnd() {
    while (true) {
        val chunk = readCopyOrNull(Deadline.Within(20.seconds)) ?: break
        writeAll(chunk)
        chunk.freeIfNeeded()
    }
    closeWriteIfPossible()
}

internal suspend fun TcpConnection.writeAll(buffer: ReadBuffer) {
    while (buffer.hasRemaining()) writeOrThrow(buffer, Duration.INFINITE)
}

@kotlin.jvm.JvmName("writeAllToEngine")
internal suspend fun TcpEngine.writeAll(buffer: ReadBuffer) {
    while (buffer.hasRemaining()) writeOrThrow(buffer, Duration.INFINITE)
}
