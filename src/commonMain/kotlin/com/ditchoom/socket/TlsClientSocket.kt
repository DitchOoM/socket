package com.ditchoom.socket

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.jvm.JvmInline

/**
 * A client socket whose TLS handshake has completed, carrying what that handshake settled.
 *
 * ```
 * val tls = TlsConfig.Default.withApplicationProtocols(listOf(ApplicationProtocol.H2, ApplicationProtocol.Http11))
 * ClientSocket.connectTls(443, "example.com", tls) { socket ->
 *     when (val negotiation = socket.handshake.applicationProtocol) {
 *         is ProtocolNegotiation.Agreed -> speak(negotiation.protocol, socket)
 *         else -> speakHttp11(socket)
 *     }
 * }
 * ```
 */
interface TlsClientSocket : ClientSocket {
    /** What the handshake settled. */
    val handshake: TlsHandshake
}

/** What a completed TLS handshake settled: the [applicationProtocol] and the protocol [version]. */
class TlsHandshake(
    val applicationProtocol: ProtocolNegotiation,
    val version: TlsVersion,
) {
    override fun equals(other: Any?): Boolean =
        other is TlsHandshake && applicationProtocol == other.applicationProtocol && version == other.version

    override fun hashCode(): Int = 31 * applicationProtocol.hashCode() + version.hashCode()

    override fun toString(): String = "TlsHandshake($applicationProtocol, $version)"
}

/** How the client's ALPN offer ([TlsConfig.applicationProtocols]) was answered (RFC 7301). */
sealed interface ProtocolNegotiation {
    /** The server picked [protocol], one of those offered. */
    @JvmInline
    value class Agreed(
        val protocol: ApplicationProtocol,
    ) : ProtocolNegotiation

    /** Protocols were offered and the server picked none: it does not implement ALPN, or ignored the offer. */
    data object NotNegotiated : ProtocolNegotiation

    /** The config offered no protocol, so the handshake carried no ALPN extension. */
    data object NotOffered : ProtocolNegotiation

    /**
     * The platform cannot offer one, so the handshake carried no ALPN extension: Android 9 (API 28), whose
     * `SSLEngine` gained ALPN in API 29.
     */
    data object UnsupportedByPlatform : ProtocolNegotiation
}

/** A TLS protocol version, by its [wire] code (RFC 8446 §4.2.1). */
enum class TlsVersion(
    val wire: Int,
) {
    Tls10(0x0301),
    Tls11(0x0302),
    Tls12(0x0303),
    Tls13(0x0304),
    ;

    internal companion object {
        /** The version whose wire code is [wire]; a code no TLS version has fails the handshake. */
        fun ofWire(wire: Int): TlsVersion =
            entries.firstOrNull { it.wire == wire }
                ?: throw SSLProtocolException("The handshake settled on wire version 0x${wire.toString(16)}, which is not TLS")
    }
}

/**
 * Connects to [hostname]:[port] and completes a TLS handshake configured by [tls], which takes the place of
 * [TransportConfig.tls] in [config]. Throws [NoApplicationProtocolException] when the server refuses every
 * protocol [TlsConfig.applicationProtocols] offers.
 */
suspend fun ClientSocket.Companion.connectTls(
    port: Int,
    hostname: String? = null,
    tls: TlsConfig = TlsConfig.Default,
    config: TransportConfig = TransportConfig(),
): TlsClientSocket {
    val socket = ClientSocket.allocate(config.copy(tls = tls))
    try {
        socket.open(port, hostname)
        return HandshakenSocket(socket, (socket as TlsHandshakeSource).tlsHandshake())
    } catch (e: Throwable) {
        withContext(NonCancellable) { socket.close() }
        throw e
    }
}

/** [connectTls], then [lambda] with the socket, which is closed when [lambda] ends. */
suspend fun <T> ClientSocket.Companion.connectTls(
    port: Int,
    hostname: String? = null,
    tls: TlsConfig = TlsConfig.Default,
    config: TransportConfig = TransportConfig(),
    lambda: suspend (TlsClientSocket) -> T,
): T {
    val socket = connectTls(port, hostname, tls, config)
    return try {
        lambda(socket)
    } finally {
        withContext(NonCancellable) { socket.close() }
    }
}

/** A platform client socket that has completed the TLS handshake its config asked for. */
internal interface TlsHandshakeSource {
    /** What the handshake settled; only called after `open` completed a TLS handshake. */
    fun tlsHandshake(): TlsHandshake
}

/** The answer to this config's offer when the server picked none. */
internal fun TlsConfig.noneAgreed(): ProtocolNegotiation =
    if (applicationProtocols.isEmpty()) ProtocolNegotiation.NotOffered else ProtocolNegotiation.NotNegotiated

/**
 * The answer to this config's offer when the server picked [picked], a name in the form [naming] gives an offered
 * protocol; a name that was not offered fails the handshake.
 */
internal fun TlsConfig.agreedOn(
    picked: String,
    naming: (ApplicationProtocol) -> String = ApplicationProtocol::name,
): ProtocolNegotiation.Agreed =
    applicationProtocols.firstOrNull { naming(it) == picked }?.let { ProtocolNegotiation.Agreed(it) }
        ?: throw SSLProtocolException("The server picked an application protocol that was not offered: $applicationProtocols")

private class HandshakenSocket(
    private val socket: ClientToServerSocket,
    override val handshake: TlsHandshake,
) : TlsClientSocket,
    ClientSocket by socket {
    override fun toString(): String = "TlsClientSocket($handshake, $socket)"
}
