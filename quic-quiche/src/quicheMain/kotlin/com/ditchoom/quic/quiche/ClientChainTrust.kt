package com.ditchoom.quic.quiche

import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.ChainRole
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.TrustedRoots

/** Whether a client that shows no certificate is let in. */
internal enum class ClientCertificate { Optional, Required }

/**
 * Who judges a client's chain: BoringSSL in the handshake, against roots it was given, or the platform's trust after it. The platform's trust
 * hands out no roots, so a server that is to ask it has a [judge] here or does not collect clients' chains at all.
 */
internal sealed interface ClientChainTrust {
    /** Nothing asked, or BoringSSL judges the chain in the handshake: a client it refuses never reaches the connection. */
    data object InHandshake : ClientChainTrust

    /**
     * The handshake only COLLECTS the client's chain; it is NOT judged there. [judge] must answer for it before the connection, a stream, a
     * datagram or any byte of the client reaches the application, and before the server sends application data of its own.
     */
    class AfterHandshake(
        val judge: ChainJudge,
        val certificate: ClientCertificate,
    ) : ClientChainTrust
}

/** The trust [auth] asks for on a system whose trust is [system]; the roots [TrustedRoots.System] alone names are refused before this is asked. */
internal fun clientChainTrust(
    auth: ClientAuth,
    system: SystemTrust,
): ClientChainTrust =
    when (auth) {
        ClientAuth.None -> ClientChainTrust.InHandshake
        is ClientAuth.Optional -> trustOf(auth.trust, ClientCertificate.Optional, system)
        is ClientAuth.Required -> trustOf(auth.trust, ClientCertificate.Required, system)
    }

@OptIn(InsecureTlsApi::class)
private fun trustOf(
    roots: TrustedRoots,
    certificate: ClientCertificate,
    system: SystemTrust,
): ClientChainTrust =
    when (roots) {
        is TrustedRoots.Only, is TrustedRoots.System -> ClientChainTrust.InHandshake
        is TrustedRoots.SystemAnd ->
            when (system) {
                is SystemTrust.Roots -> ClientChainTrust.InHandshake
                // A client names no server: its certificate is held to its use, not to a name.
                is SystemTrust.Judge ->
                    ClientChainTrust.AfterHandshake(system.over(namedAnchors(roots), HostnameCheck.Skipped, ChainRole.Client), certificate)
            }
    }
