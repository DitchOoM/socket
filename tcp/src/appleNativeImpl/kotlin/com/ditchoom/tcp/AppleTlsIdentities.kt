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
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import platform.Foundation.NSData

/**
 * A [TlsIdentity] as a Security identity, made in process memory: no keychain item is added, read or changed, on any Apple
 * platform. PKCS#12 goes through `SecPKCS12Import` with `kSecImportToMemoryOnly`, PEM through `SecKeyCreateWithData` and
 * `SecIdentityCreate`; a system without the latter answers [TlsIdentityFault.PemUnsupportedOnPlatform]. Throws for an identity that
 * cannot be used, never a silent plaintext or anonymous fallback, and says whether the identity or the system is at fault.
 *
 * `SecPKCS12Import` waits for the system's trust service, for as long as that takes, and nothing interrupts it. So [security] is asked in a
 * scope of its own and the caller only awaits the answer: one that is cancelled, or whose time is up, leaves at once.
 */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun TlsIdentity.toNwIdentity(security: AsksSecurity = AsksSecurity.Itself): Any {
    // Read here: the caller may have its buffers back before the system answers.
    val make: () -> Any =
        when (this) {
            is TlsIdentity.Pem -> {
                val chain = chain.toNSData()
                val key = privateKey.toNSData()

                fun(): Any = identityOrThrow(::whyNoPemIdentity) { nw_helper_identity_from_pem(chain, key, it) }
            }
            is TlsIdentity.Pkcs12 -> {
                val store = store.toNSData()
                val password = password.concatToString()

                fun(): Any = identityOrThrow({ whyNoIdentity(store, it) }) { nw_helper_identity_from_pkcs12(store, password, it) }
            }
        }
    return CoroutineScope(Dispatchers.IO).async { security.ask(make) }.await()
}

/** Where Security.framework is asked for an identity, on a thread that may block: a test holds its answer back here. */
internal fun interface AsksSecurity {
    fun ask(make: () -> Any): Any

    companion object {
        val Itself = AsksSecurity { make -> make() }
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun identityOrThrow(
    why: (Int) -> TransportFailure.Tls,
    make: (said: CPointer<IntVar>) -> Any?,
): Any =
    memScoped {
        val said = alloc<IntVar>()
        make(said.ptr) ?: throw TransportException(why(said.value))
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
