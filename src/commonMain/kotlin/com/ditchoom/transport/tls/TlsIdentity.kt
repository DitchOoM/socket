package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig

/**
 * A certificate chain and its private key: what a TLS server proves to its clients ([TlsServerConfig.of]), and what a TLS
 * client proves to a server that asks for a certificate ([TlsConfig.withClientIdentity], mutual TLS). The library reads the
 * buffers once, when the server binds or the client connects, and keeps no reference to them: the caller may clear them
 * once that answers.
 */
sealed interface TlsIdentity {
    companion object {
        /** The PEM identity of [chain] (certificates, leaf first) and [privateKey] (one unencrypted PKCS#8 key); see [Pem]. */
        fun pem(
            chain: ReadBuffer,
            privateKey: ReadBuffer,
        ): TlsIdentity = Pem(chain, privateKey)

        /** The identity in the PKCS#12 [store], opened with [password]; see [Pkcs12]. */
        fun pkcs12(
            store: ReadBuffer,
            password: CharArray,
        ): TlsIdentity = Pkcs12(store, password)
    }

    /**
     * PEM text: [chain] holds the certificates leaf first (`BEGIN CERTIFICATE`), [privateKey] one unencrypted PKCS#8 key
     * (`BEGIN PRIVATE KEY`) for the leaf. Each is read from its position to its limit; neither position moves.
     */
    data class Pem(
        val chain: ReadBuffer,
        val privateKey: ReadBuffer,
    ) : TlsIdentity {
        override fun toString(): String = "Pem(chain=${chain.remaining()} bytes, privateKey=redacted)"
    }

    /**
     * A PKCS#12 store ([store], read from its position to its limit) holding the key and chain, opened with [password].
     * The only form every platform can open without touching a host keychain.
     */
    data class Pkcs12(
        val store: ReadBuffer,
        val password: CharArray,
    ) : TlsIdentity {
        override fun equals(other: Any?): Boolean = other is Pkcs12 && store == other.store && password.contentEquals(other.password)

        override fun hashCode(): Int = 31 * store.hashCode() + password.contentHashCode()

        override fun toString(): String = "Pkcs12(store=${store.remaining()} bytes, password=redacted)"
    }
}
