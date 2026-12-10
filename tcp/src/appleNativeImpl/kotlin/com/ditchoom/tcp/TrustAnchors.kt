package com.ditchoom.tcp

import platform.Foundation.NSData

/** The roots a TLS client's certificate chain must lead to. */
internal sealed interface TrustAnchors {
    /** The system's. */
    data object System : TrustAnchors

    /** These DER [certificates] alone. A connection given them resumes no session and offers none to others. */
    class Only(
        val certificates: List<NSData>,
    ) : TrustAnchors
}
