package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.edge.refuse
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.X509PinFields
import com.ditchoom.transport.tls.parsePinnedLeafFieldsJvm

/**
 * With anchors of the caller's own, or no check asked for, BoringSSL has the chain in the handshake. Otherwise the system's trust
 * decides, where [systemTrust] says.
 */
internal actual fun platformChainTrust(options: QuicClientOptions): PlatformChainTrust =
    when (val asked = rootsAsked(options)) {
        RootsAsked.NoChain -> PlatformChainTrust.InHandshake
        is RootsAsked.Checked ->
            when (asked.roots) {
                is TrustedRoots.Only -> PlatformChainTrust.InHandshake
                is TrustedRoots.SystemAnd -> refuse(QuicRefusal.Option.Trust.NotBuiltYet)
                TrustedRoots.System ->
                    when (val trust = systemTrust) {
                        is SystemTrust.Roots -> PlatformChainTrust.InHandshake
                        is SystemTrust.Judge -> trust.check
                    }
            }
    }

/** What a system's trust is: a list of roots, or a judge of a chain and a name. */
internal sealed interface SystemTrust {
    /** The roots are the whole of it: BoringSSL is given [pem] and checks the chain in the handshake. */
    class Roots(
        val pem: () -> List<String>,
    ) : SystemTrust

    /** It is asked itself, with the server's name, and hands out no roots. */
    class Judge(
        val check: PlatformChainTrust.AfterHandshake,
    ) : SystemTrust
}

/** This platform's. */
internal expect val systemTrust: SystemTrust

internal actual fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields? = parsePinnedLeafFieldsJvm(der)
