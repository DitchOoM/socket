package com.ditchoom.tcp

import com.ditchoom.tcp.nwhelpers.IdentityFaultIncomplete
import com.ditchoom.tcp.nwhelpers.IdentityFaultKeyDoesNotMatch
import com.ditchoom.tcp.nwhelpers.IdentityFaultNoPem
import com.ditchoom.tcp.nwhelpers.IdentityFaultUnreadable
import com.ditchoom.tcp.nwhelpers.IdentityFaultUnsupportedKey
import com.ditchoom.tcp.nwhelpers.IdentityFaultWrongPassword
import com.ditchoom.tcp.nwhelpers.nw_helper_identity_fault
import com.ditchoom.tcp.nwhelpers.nw_helper_identity_from_pem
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
 * platform. PKCS#12 goes through `SecPKCS12Import` with `kSecImportToMemoryOnly`, PEM through `SecKeyCreateWithData` and
 * `SecIdentityCreate`; a system without the latter answers [TlsIdentityFault.PemUnsupportedOnPlatform]. Runs off the
 * caller's thread. Throws for an identity that cannot be used, never a silent plaintext or anonymous fallback, and says whether the
 * identity or the system is at fault.
 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun TlsIdentity.toNwIdentity(): Any =
    withContext(Dispatchers.Default) {
        memScoped {
            val said = alloc<IntVar>()
            when (val identity = this@toNwIdentity) {
                is TlsIdentity.Pem ->
                    nw_helper_identity_from_pem(identity.chain.toNSData(), identity.privateKey.toNSData(), said.ptr)
                        ?: throw TransportException(whyNoPemIdentity(said.value))
                is TlsIdentity.Pkcs12 -> {
                    val store = identity.store.toNSData()
                    nw_helper_identity_from_pkcs12(store, identity.password.concatToString(), said.ptr)
                        ?: throw TransportException(whyNoIdentity(store, said.value))
                }
            }
        }
    }

/** Why a PEM chain and key gave no identity: the `IdentityFault` that the helper found. */
@OptIn(ExperimentalForeignApi::class)
internal fun whyNoPemIdentity(fault: Int): TransportFailure.Tls =
    when (fault) {
        IdentityFaultUnreadable -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable)
        IdentityFaultIncomplete -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete)
        IdentityFaultUnsupportedKey -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.UnsupportedKeyAlgorithm)
        IdentityFaultKeyDoesNotMatch -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.KeyDoesNotMatch)
        IdentityFaultNoPem -> TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.PemUnsupportedOnPlatform)
        else -> TlsFault.IdentityNotMade(PlatformDetail.Text("SecIdentityCreate gave none for a leaf and its own key"))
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
            TlsFault.IdentityNotMade(
                PlatformDetail.Text(
                    "from the PKCS#12 store, whose bytes show no fault: SecPKCS12Import OSStatus $status. If it is so every time and the " +
                        "store was made by LibreSSL (macOS's /usr/bin/openssl) with an EC key, make it with OpenSSL or give the key as PEM",
                ),
            )
    }
