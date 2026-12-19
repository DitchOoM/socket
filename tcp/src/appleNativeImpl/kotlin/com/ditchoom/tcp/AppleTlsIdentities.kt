package com.ditchoom.tcp

import com.ditchoom.tcp.nwhelpers.IdentityFaultIncomplete
import com.ditchoom.tcp.nwhelpers.IdentityFaultNone
import com.ditchoom.tcp.nwhelpers.IdentityFaultUnreadable
import com.ditchoom.tcp.nwhelpers.IdentityFaultWrongPassword
import com.ditchoom.tcp.nwhelpers.nw_helper_identity_from_pkcs12
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A [TlsIdentity] as a Security identity, made in process memory: no keychain item is added, read or changed, on any Apple
 * platform. Only PKCS#12 is supported, through `SecPKCS12Import` with `kSecImportToMemoryOnly`; a PEM identity would need
 * `SecIdentityCreate`, a private symbol that risks App Store rejection, so [TlsIdentity.Pem] throws [TlsIdentityException]
 * with [TlsIdentityFault.PemUnsupportedOnPlatform] before anything is read, for servers and clients alike. Runs off the
 * caller's thread. Throws [TlsIdentityException] for an identity that cannot be used, never a silent plaintext or anonymous
 * fallback.
 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun TlsIdentity.toNwIdentity(forServer: Boolean): Any {
    val pkcs12 =
        this as? TlsIdentity.Pkcs12
            ?: throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.PemUnsupportedOnPlatform))
    return withContext(Dispatchers.Default) {
        memScoped {
            val fault = alloc<IntVar>()
            fault.value = IdentityFaultNone
            val made = nw_helper_identity_from_pkcs12(pkcs12.store.toNSData(), pkcs12.password.concatToString(), fault.ptr)
            if (made != null) return@memScoped made
            throw TransportException(
                TransportFailure.Tls.IdentityUnusable(
                    when (fault.value) {
                        IdentityFaultUnreadable -> TlsIdentityFault.Unreadable
                        IdentityFaultIncomplete -> TlsIdentityFault.Incomplete
                        IdentityFaultWrongPassword -> TlsIdentityFault.WrongPassword
                        else -> if (forServer) TlsIdentityFault.ServerTlsUnsupported else TlsIdentityFault.ClientIdentityUnsupported
                    },
                ),
            )
        }
    }
}
