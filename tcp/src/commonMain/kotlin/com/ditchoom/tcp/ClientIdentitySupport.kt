package com.ditchoom.tcp

import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsIdentityException
import com.ditchoom.transport.TlsIdentityFault

/**
 * For a platform that cannot yet present a client certificate: throws [TlsIdentityException] with
 * [TlsIdentityFault.ClientIdentityUnsupported] when [tls] asks for one, so a connect never goes on without the identity the
 * caller configured. The connect answers [com.ditchoom.transport.ConnectionFailureReason.TlsIdentityUnusable].
 */
internal fun refuseClientIdentity(tls: TlsConfig?) {
    if (tls?.clientIdentity != null) throw TlsIdentityException(TlsIdentityFault.ClientIdentityUnsupported)
}
