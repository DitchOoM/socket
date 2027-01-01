package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.ChainRole
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TrustedRoots

/** What a system's trust is: a list of roots, or a judge of a chain and a name. */
internal sealed interface SystemTrust {
    /** The roots are the whole of it: BoringSSL is given them by [load], which refuses a connect that finds none, and checks the chain in the handshake. */
    class Roots(
        val load: (QuicheApi, QuicheConfig, BufferFactory) -> Unit,
    ) : SystemTrust

    /**
     * It is asked itself, with the server's name, and hands out no roots: [over] these PEM authorities beside its own, with the name as the check
     * says, for the chain of a server or of a client as [ChainRole] says.
     */
    class Judge(
        val over: (own: List<String>, hostname: HostnameCheck, role: ChainRole) -> ChainJudge,
    ) : SystemTrust
}

/** This platform's. */
internal expect val systemTrust: SystemTrust

/**
 * With no root of the system's asked for, BoringSSL has the chain in the handshake; also where the system's trust is a list of roots. Otherwise the
 * system decides, after it.
 */
internal fun platformChainTrust(options: QuicClientOptions): PlatformChainTrust =
    when (val asked = rootsAsked(options)) {
        RootsAsked.NoChain -> PlatformChainTrust.InHandshake
        is RootsAsked.Checked ->
            when (asked.check.roots) {
                is TrustedRoots.Only -> PlatformChainTrust.InHandshake
                is TrustedRoots.System, is TrustedRoots.SystemAnd ->
                    when (val trust = systemTrust) {
                        is SystemTrust.Roots -> PlatformChainTrust.InHandshake
                        is SystemTrust.Judge ->
                            PlatformChainTrust.AfterHandshake(
                                trust.over(namedAnchors(asked.check.roots), asked.check.hostname, ChainRole.Server),
                                asked.check.pins,
                            )
                    }
            }
    }
