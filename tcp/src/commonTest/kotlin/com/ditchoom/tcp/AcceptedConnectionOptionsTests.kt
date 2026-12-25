@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the platform holds for one TCP socket's options. */
internal data class HeldTcpOptions(
    val noDelay: Boolean,
    val keepAlive: Boolean,
)

/** Sets up whatever [heldTcpOptions] needs before the connection it reads is accepted (a no-op where the OS can be asked at any time). */
internal expect fun prepareToReadTcpOptions()

/** The TCP options the platform really holds for the accepted [connection]: read from the socket, not from the config. */
internal expect suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions

/**
 * TCP_NODELAY is on for every socket, dialled or accepted, whatever the options say: each awaited write must go out at once. And a
 * server's accepted connection takes the config's other TCP options as a dialled one does. Each is read from the socket itself on
 * every platform that lets it be read (Node's `net.Socket` has setters only, so there the call is recorded).
 */
class AcceptedConnectionOptionsTests {
    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    /** Null where the platform cannot terminate TLS (recorded as a skip). */
    private suspend fun heldByAccepted(
        config: TcpConfig,
        clientTls: ClientTls = ClientTls.Plaintext,
    ): HeldTcpOptions? {
        prepareToReadTcpOptions()
        val server = PlatformTcpListener.allocate(config)
        if (config.serverTlsMode != ServerTls.Plaintext && server !is TlsTerminatingServer) {
            server.close()
            recordSkip(
                AcceptedConnectionOptionsTests::class,
                SkipReason.TransportUnavailable("TCP server TLS is not implemented on this platform yet"),
                gate = SkipGate.HostCannotProvideIt("server TLS"),
            )
            return null
        }
        val accepted = server.bind(BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral))
        val held = CompletableDeferred<HeldTcpOptions>()
        val release = CompletableDeferred<Unit>()
        val serverJob =
            CoroutineScope(Dispatchers.Default).launch {
                accepted.collect { connection ->
                    try {
                        held.complete(heldTcpOptions(connection))
                    } catch (e: Throwable) {
                        held.completeExceptionally(e)
                    }
                    release.await()
                    connection.close()
                }
            }
        try {
            return connectTcp(Dial(LOOPBACK_V4, server.port()), tls = clientTls) { held.await() }
                .orReturn { error("no connection: $it") }
        } finally {
            release.complete(Unit)
            serverJob.cancel()
            server.close()
        }
    }

    private suspend fun heldByDialled(
        options: TcpOptions,
        clientTls: ClientTls = ClientTls.Plaintext,
        serverConfig: TcpConfig = TcpConfig.server(TransportConfig.Default.leaked()),
    ): HeldTcpOptions {
        prepareToReadTcpOptions()
        val server = PlatformTcpListener.allocate(serverConfig)
        val accepted = server.bind(BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral))
        val release = CompletableDeferred<Unit>()
        val serverJob =
            CoroutineScope(Dispatchers.Default).launch {
                accepted.collect { connection ->
                    release.await()
                    connection.close()
                }
            }
        try {
            return connectTcp(Dial(LOOPBACK_V4, server.port()), options = options, tls = clientTls) { heldTcpOptions(this) }
                .orReturn { error("no connection: $it") }
        } finally {
            release.complete(Unit)
            serverJob.cancel()
            server.close()
        }
    }

    @Test
    fun anAcceptedConnectionHasNoDelayWithNoOptionsAsked() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            assertEquals(
                HeldTcpOptions(noDelay = true, keepAlive = false),
                heldByAccepted(TcpConfig.server(TransportConfig.Default.leaked())),
            )
        }

    @Test
    fun aDialledConnectionHasNoDelayWithNoOptionsAsked() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            assertEquals(HeldTcpOptions(noDelay = true, keepAlive = false), heldByDialled(TcpOptions.Default))
        }

    @Test
    fun anAcceptedConnectionHasKeepAliveWhenTheConfigAsksForIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config = TcpConfig.server(TransportConfig.Default.leaked(), options = TcpOptions.Default.withKeepAlive())
            assertEquals(HeldTcpOptions(noDelay = true, keepAlive = true), heldByAccepted(config))
        }

    /** Over TLS the option is held from the first byte of the handshake, on the socket the handshake runs on: read at both ends. */
    @Test
    fun anAcceptedTlsConnectionHasNoDelay() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config = TcpConfig.server(TransportConfig.Default.leaked(), tls = testServerTls())
            val held = heldByAccepted(config, clientTls = TlsConfig.Insecure) ?: return@runTestNoTimeSkipping
            assertEquals(HeldTcpOptions(noDelay = true, keepAlive = false), held)
        }

    @Test
    fun aDialledTlsConnectionHasNoDelay() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            // The server only has to complete the handshake: the dialled end is the one read.
            val config = TcpConfig.server(TransportConfig.Default.leaked(), tls = testServerTls())
            if (!serverTlsAvailable(config)) return@runTestNoTimeSkipping
            assertEquals(HeldTcpOptions(noDelay = true, keepAlive = false), heldByDialled(TcpOptions.Default, TlsConfig.Insecure, config))
        }

    private suspend fun serverTlsAvailable(config: TcpConfig): Boolean {
        val probe = PlatformTcpListener.allocate(config)
        val available = probe is TlsTerminatingServer
        probe.close()
        if (!available) {
            recordSkip(
                AcceptedConnectionOptionsTests::class,
                SkipReason.TransportUnavailable("TCP server TLS is not implemented on this platform yet"),
                gate = SkipGate.HostCannotProvideIt("server TLS"),
            )
        }
        return available
    }
}
