@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.Tls
import kotlin.test.assertTrue
import kotlin.test.fail

/** What this socket's TLS handshake settled; fails the test on a plaintext socket. */
internal val TcpConnection.negotiated: Tls.Negotiated
    get() = tls as? Tls.Negotiated ?: fail("expected a TLS connection, got $tls")

/** Why connecting to [host]:[port] with [config] made no connection; fails the test when it connected. */
internal suspend fun dialFailure(
    host: String,
    port: Int,
    config: TransportConfig = TransportConfig.Default.leaked(),
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): Failure = connectTcp(Dial(host, port), config, tls = tls, options = options) { }.fold({ fail("connected to $host:$port") }, { it })

/** [dialFailure] over a [TcpConfig]. */
internal suspend fun dialFailure(
    host: String,
    port: Int,
    config: TcpConfig,
): Failure = connectTcp(Dial(host, port), config) { }.fold({ fail("connected to $host:$port") }, { it })

/** [why] is a TLS handshake that failed: the certificate ([Untrusted]), or the handshake itself. */
internal fun assertTlsRefused(why: Failure) {
    when (why) {
        is Untrusted -> Unit
        is Unreachable ->
            assertTrue(
                why.why is TransportFailure.Tls ||
                    why.why is TlsFault.HandshakeFailed ||
                    why.why is TlsFault.RefusedByPeer ||
                    why.why is TlsFault.Platform,
                "not a TLS refusal: $why",
            )
        else -> fail("not a TLS refusal: $why")
    }
}

/**
 * The socket a raw `allocate` + `open` made, throwing what the platform threw: for tests of how a platform maps its own
 * failures, below the Outcome a connect answers.
 */
internal suspend fun openOrThrow(
    host: String,
    port: Int,
    config: TransportConfig = TransportConfig.Default.leaked(),
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
): TcpConnection {
    val socket = TcpConnection.allocate(TcpConfig.client(config, tls, options))
    try {
        socket.open(Dial(host, port))
    } catch (e: Throwable) {
        socket.close()
        throw e
    }
    return socket
}
