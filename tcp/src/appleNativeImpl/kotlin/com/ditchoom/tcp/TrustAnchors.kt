package com.ditchoom.tcp

import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.TrustedRoots
import platform.Foundation.NSData
import platform.Foundation.create

/** The roots a TLS client's certificate chain must lead to, as Security.framework takes them. */
internal sealed interface TrustAnchors {
    val used: TrustStoreUsed

    /** The system's. */
    data object System : TrustAnchors {
        override val used: TrustStoreUsed get() = TrustStoreUsed.SystemAnchors
    }

    /** These DER [certificates] alone. A connection given them resumes no session and offers none to others. */
    class Only(
        val certificates: List<NSData>,
    ) : TrustAnchors {
        override val used: TrustStoreUsed get() = TrustStoreUsed.SuppliedAnchors
    }

    /** These DER [certificates] beside the system's roots, with the sessions of [Only]. */
    class BesideTheSystems(
        val certificates: List<NSData>,
    ) : TrustAnchors {
        override val used: TrustStoreUsed get() = TrustStoreUsed.SystemAndSupplied
    }

    companion object {
        /** [roots], where [system] stands for the system's own. */
        fun of(
            roots: TrustedRoots,
            system: TrustAnchors,
        ): TrustAnchors =
            when (roots) {
                TrustedRoots.System -> system
                is TrustedRoots.Only -> Only(roots.certificates.map(::derOfPem))
                is TrustedRoots.SystemAnd -> BesideTheSystems(roots.certificates.map(::derOfPem))
            }

        /** One PEM block, whose base64 was read when the roots were made. */
        @OptIn(kotlinx.cinterop.BetaInteropApi::class)
        private fun derOfPem(block: String): NSData {
            val base64 = block.lineSequence().filterNot { it.startsWith("-----") }.joinToString("")
            // Bytes that are no certificate add no root: what cannot be read trusts nobody.
            return NSData.create(base64EncodedString = base64, options = 0u) ?: NSData()
        }
    }
}
