@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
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
 * A server's accepted connection takes the config's TCP options as a dialled one does: `withNoDelay` and `withKeepAlive` mean
 * the same on both ends. The option is read from the accepted socket itself, on every platform.
 */
class AcceptedConnectionOptionsTests {
    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    private suspend fun heldByAccepted(config: TcpConfig): HeldTcpOptions {
        prepareToReadTcpOptions()
        val server = PlatformTcpListener.allocate(config)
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
            return connectTcp(Dial(LOOPBACK_V4, server.port())) { held.await() }
                .orReturn { error("no connection: $it") }
        } finally {
            release.complete(Unit)
            serverJob.cancel()
            server.close()
        }
    }

    @Test
    fun anAcceptedConnectionHasNoDelayWhenTheConfigAsksForIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            assertEquals(
                HeldTcpOptions(noDelay = true, keepAlive = false),
                heldByAccepted(TcpConfig.server(TransportConfig.Default.leaked(), options = TcpOptions.Default.withNoDelay())),
            )
        }

    @Test
    fun anAcceptedConnectionHasKeepAliveWhenTheConfigAsksForIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config = TcpConfig.server(TransportConfig.Default.leaked(), options = TcpOptions.Default.withKeepAlive())
            assertEquals(HeldTcpOptions(noDelay = false, keepAlive = true), heldByAccepted(config))
        }

    @Test
    fun anAcceptedConnectionKeepsTheDefaultsWhenTheConfigDoesNotAsk() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            assertEquals(
                HeldTcpOptions(noDelay = false, keepAlive = false),
                heldByAccepted(TcpConfig.server(TransportConfig.Default.leaked())),
            )
        }
}
