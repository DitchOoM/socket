@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.transport.HandshakesTurnedAway
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Descriptors that both ends of a full server need, and some more. */
internal const val DESCRIPTORS_OF_A_FULL_SERVER = 2 * MAX_PENDING_HANDSHAKES + 500

/** How a test knows that every one of its silent clients has a handshake of the server's. */
internal enum class HandshakesSeen {
    /** Each handshake's limit is waited for on the server's clock, before the next client dials. */
    ByTheirLimits,

    /** The server is one thread that accepts in order: the client that comes last finds the others there. */
    ByTheOrder,
}

/**
 * A TLS server on this platform's real listener with every place taken by a client of `127.0.0.1` that says nothing, and one more
 * client, that dials [host] and is served. The server's clock is held, so no place becomes free by itself: one of the silent clients made room,
 * and the observer is told of one. [serve] is what the server does with the client; it may still run when the server stops.
 */
internal suspend fun aClientIsServedWhileSilentOnesHoldEveryPlace(
    host: String,
    seen: HandshakesSeen,
    serve: suspend TcpConnection.() -> Unit = { echoUntilEnd() },
    listenerOf: (TcpConfig) -> PlatformTcpListener = { PlatformTcpListener.allocate(it) },
) = coroutineScope {
    val clock = HandClock()
    val budget = 5.minutes
    val events = ServerEvents()
    val config = clock.config().withConnectTimeout(budget).observe(AllLayers.Info, events.observer)
    val server = listenerOf(TcpConfig.server(config, testServerTls()))
    val accepted = server.bind(BindTo.anyAddress(LocalPort.Ephemeral))
    val serving = launch(Dispatchers.Default) { accepted.serveEach { it.serve() } }
    val port = server.port().number
    val silent = ArrayList<RawTcpPeer>(MAX_PENDING_HANDSHAKES)
    try {
        val limit = budget.inWholeNanoseconds
        clock.forgetSleeps()
        repeat(MAX_PENDING_HANDSHAKES) {
            silent += connectRawTcpPeer(port)
            // One at a time: the listener's own queue is short, and a system resets the clients it has no room for in there.
            when (seen) {
                HandshakesSeen.ByTheirLimits -> while (clock.sleeps.receive().raw != limit) Unit
                HandshakesSeen.ByTheOrder -> Unit
            }
        }
        connectTcp(
            Dial(host, port),
            TcpConfig.client(TransportConfig.Default.withConnectTimeout(20.seconds), tls = TlsConfig.Insecure),
        ) {
            write { writeText("ping") }.orThrow()
            assertEquals("ping", readString(deadline = 20.seconds))
        }.orReturn { error("no connection: $it") }
        assertEquals(1, events.next<HandshakesTurnedAway>().count)
    } finally {
        silent.forEach { it.close() }
        serving.cancelAndJoin()
        server.close()
    }
}
