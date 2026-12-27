package com.ditchoom.tcp

import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/**
 * For a platform that cannot yet present a client certificate: throws [TlsIdentityException] with
 * [TlsIdentityFault.ClientIdentityUnsupported] when [tls] asks for one, so a connect never goes on without the identity the
 * caller configured. The connect answers [com.ditchoom.transport.ConnectionFailureReason.TlsIdentityUnusable].
 */
internal fun refuseClientIdentity(tls: TlsConfig?) {
    if (tls?.clientIdentity is ClientIdentityUse.Presents) {
        throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ClientIdentityUnsupported))
    }
}
