package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.edge.refuse
import com.ditchoom.transport.tls.TrustedRoots

/** What the system's trust is on a native platform: a list of roots, or a judge of a chain and a name. No platform has neither. */
internal sealed interface NativeSystemTrust {
    /** The roots are the whole of it: BoringSSL is given them by [load], which refuses a connect that finds none, and checks the chain in the handshake. */
    class Roots(
        val load: (QuicheApi, QuicheConfig, BufferFactory) -> Unit,
    ) : NativeSystemTrust

    /** It is asked itself, with the server's name, and hands out no roots. */
    class Judge(
        val check: PlatformChainTrust.AfterHandshake,
    ) : NativeSystemTrust
}

/** This platform's. */
internal expect val nativeSystemTrust: NativeSystemTrust

/** With anchors of the caller's own, or no chain asked for, BoringSSL has the chain in the handshake. Otherwise the system's trust decides. */
internal actual fun platformChainTrust(options: QuicClientOptions): PlatformChainTrust =
    when (val asked = rootsAsked(options)) {
        RootsAsked.NoChain -> PlatformChainTrust.InHandshake
        is RootsAsked.Checked ->
            when (asked.roots) {
                is TrustedRoots.Only -> PlatformChainTrust.InHandshake
                is TrustedRoots.SystemAnd -> refuse(QuicRefusal.Option.Trust.NotBuiltYet)
                TrustedRoots.System ->
                    when (val trust = nativeSystemTrust) {
                        is NativeSystemTrust.Roots -> PlatformChainTrust.InHandshake
                        is NativeSystemTrust.Judge -> trust.check
                    }
            }
    }
