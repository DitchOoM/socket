package com.ditchoom.tcp

import com.ditchoom.tcp.nwhelpers.IdentityFaultIncomplete
import com.ditchoom.tcp.nwhelpers.IdentityFaultUnreadable
import com.ditchoom.tcp.nwhelpers.IdentityFaultWrongPassword
import com.ditchoom.tcp.nwhelpers.nw_helper_identity_fault
import com.ditchoom.tcp.nwhelpers.nw_helper_identity_from_pkcs12
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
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
import platform.Foundation.NSData

/**
 * A [TlsIdentity] as a Security identity, made in process memory: no keychain item is added, read or changed, on any Apple
 * platform. Only PKCS#12 is supported, through `SecPKCS12Import` with `kSecImportToMemoryOnly`; a PEM identity would need
 * `SecIdentityCreate`, a private symbol that risks App Store rejection, so [TlsIdentity.Pem] throws
 * with [TlsIdentityFault.PemUnsupportedOnPlatform] before anything is read, for servers and clients alike. Runs off the
 * caller's thread. Throws for an identity that cannot be used, never a silent plaintext or anonymous fallback; [whyNoIdentity] says
 * whether the store or the system is at fault.
 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun TlsIdentity.toNwIdentity(): Any {
    val pkcs12 =
        this as? TlsIdentity.Pkcs12
            ?: throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.PemUnsupportedOnPlatform))
    return withContext(Dispatchers.Default) {
        memScoped {
            val status = alloc<IntVar>()
            val store = pkcs12.store.toNSData()
            nw_helper_identity_from_pkcs12(store, pkcs12.password.concatToString(), status.ptr)
                ?: throw TransportException(whyNoIdentity(store, status.value))
        }
    }
}

/**
 * Why [store] gave no identity when `SecPKCS12Import` answered [status]. A fault of the store is told only when the status or the
 * store itself shows it; anything else is the system's, with its status, and never "your store is incomplete".
 */
@OptIn(ExperimentalForeignApi::class)
internal fun whyNoIdentity(
    store: NSData,
    status: Int,
): TransportFailure.Tls =
    when (nw_helper_identity_fault(store, status)) {
        IdentityFaultUnreadable -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable)
        IdentityFaultIncomplete -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete)
        IdentityFaultWrongPassword -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.WrongPassword)
        else ->
            TlsFault.Platform(
                PlatformDetail.Text(
                    "the system made no identity from the PKCS#12 store, whose bytes show no fault: SecPKCS12Import OSStatus $status",
                ),
            )
    }
