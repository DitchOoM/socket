@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.tcp.linux.SSL
import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.ssl_use_pem_identity
import com.ditchoom.tcp.linux.ssl_use_pkcs12_identity
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toCPointer

/**
 * Gives [context] (a server's) or [connection] (one client connection's) the certificate chain and private key of [identity].
 * The buffers are read from their positions to their limits, copied by the TLS library, and not kept. Throws
 * [TransportFailure.Tls.IdentityUnusable] with the fault the identity has.
 */
internal fun useIdentity(
    identity: TlsIdentity,
    context: CPointer<SSL_CTX>?,
    connection: CPointer<SSL>?,
) {
    val fault =
        when (identity) {
            is TlsIdentity.Pem ->
                identity.chain.withNativeAddress { chain, chainLength ->
                    identity.privateKey.withNativeAddress { key, keyLength ->
                        ssl_use_pem_identity(
                            context,
                            connection,
                            chain.toCPointer<ByteVar>(),
                            chainLength,
                            key.toCPointer<ByteVar>(),
                            keyLength,
                        )
                    }
                }
            is TlsIdentity.Pkcs12 ->
                memScoped {
                    // The password crosses into C as a NUL-terminated UTF-8 string: the TLS library's PKCS#12 API takes a char*.
                    // C reads up to the first NUL: one in the password would open the store of the part before it, so it becomes U+FFFD.
                    val text = identity.password.concatToString().replace('\u0000', '\uFFFD')
                    val password = text.cstr.getPointer(this)
                    identity.store.withNativeAddress { store, length ->
                        ssl_use_pkcs12_identity(context, connection, store.toCPointer<UByteVar>(), length, password)
                    }
                }
        }
    if (fault != 0) throw TransportException(TransportFailure.Tls.IdentityUnusable(faultOf(fault)))
}

private fun faultOf(code: Int): TlsIdentityFault =
    when (code) {
        2 -> TlsIdentityFault.Incomplete
        3 -> TlsIdentityFault.WrongPassword
        4 -> TlsIdentityFault.UnsupportedKeyAlgorithm
        5 -> TlsIdentityFault.KeyDoesNotMatch
        else -> TlsIdentityFault.Unreadable
    }
