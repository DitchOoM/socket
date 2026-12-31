@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.TlsIdentity

/**
 * A [TlsIdentity] as Node's `key` / `cert` (PEM) or `pfx` / `passphrase` (PKCS#12) options. Node reads views of the caller's
 * buffers while it builds the secure context and keeps nothing: the identity buffers stay where they were.
 */
internal object NodeIdentity {
    /** Sets [identity] on [target], an options object for `tls.createSecureContext`, `tls.createServer` or `tls.connect`. */
    fun applyTo(
        identity: TlsIdentity,
        target: dynamic,
    ) {
        when (identity) {
            is TlsIdentity.Pem -> {
                target.cert = view(identity.chain)
                target.key = view(identity.privateKey)
            }
            is TlsIdentity.Pkcs12 -> {
                target.pfx = view(identity.store)
                target.passphrase = identity.password.concatToString()
            }
        }
    }

    /**
     * A client's secure context holding [identity]; [trusting] sets the CAs it trusts, Node's own where it sets none. It speaks
     * [clientCertificateMinimumTlsVersion] or newer.
     * Throws [TransportFailure.Tls.IdentityUnusable] for an identity Node cannot use: this is where a wrong password, a key that is not the
     * certificate's, or text that is not PEM is found, once, instead of at every handshake.
     */
    fun context(
        identity: TlsIdentity,
        trusting: (dynamic) -> Unit,
    ): dynamic {
        val options: dynamic = js("({})")
        applyTo(identity, options)
        refuseRenegotiation(options)
        stateMinimumTlsVersion(options, clientCertificateMinimumTlsVersion)
        trusting(options)
        try {
            return nodeModule("tls").createSecureContext(options)
        } catch (e: Throwable) {
            throw TransportException(TransportFailure.Tls.IdentityUnusable(faultOf(e, identity)), e)
        }
    }

    private fun view(buffer: ReadBuffer) = buffer.asUint8Array(buffer.position(), buffer.remaining())

    private fun faultOf(
        failure: Throwable,
        identity: TlsIdentity,
    ): TlsIdentityFault {
        val text = (failure.asDynamic().message as? String).orEmpty().lowercase()
        val code = (failure.asDynamic().code as? String).orEmpty().lowercase()
        val said = "$text $code"
        return when {
            identity is TlsIdentity.Pkcs12 && listOf("mac verify", "bad decrypt", "bad_decrypt").any { it in said } ->
                TlsIdentityFault.WrongPassword
            "key values mismatch" in said || "key_values_mismatch" in said -> TlsIdentityFault.KeyDoesNotMatch
            "unsupported" in said || "unknown public key" in said -> TlsIdentityFault.UnsupportedKeyAlgorithm
            "no start line" in said || "no_start_line" in said -> TlsIdentityFault.Incomplete
            else -> TlsIdentityFault.Unreadable
        }
    }
}

/**
 * A TLS 1.2 peer that begins a new handshake on an open connection is told `no_renegotiation` (RFC 5246 section 7.2.2), as on the other
 * platforms: Node takes up three in ten minutes by itself. [options] make a secure context, or a connection or server that makes its own.
 */
internal fun refuseRenegotiation(options: dynamic) {
    options.secureOptions = SSL_OP_NO_RENEGOTIATION
}

/** Has every connection of a server made of [options] do the whole handshake: no client resumes a session with it, by a ticket or without one. */
internal fun resumeNothing(options: dynamic) {
    val soFar = options.secureOptions
    options.secureOptions = (if (jsTypeOf(soFar) == "number") soFar.unsafeCast<Int>() else 0) or SSL_OP_NO_TICKET
}

/**
 * A client certificate is offered only over TLS 1.3. There Node answers the server's Finished, the last of its proof, and all but a
 * verifier that suspends is asked ([NodeServerCheck]) in the same turn, before the client's own flight is written: a server refused then is sent
 * no certificate. While a verifier is suspended the flight goes out, so a server it refuses has seen the certificate.
 */
internal val clientCertificateMinimumTlsVersion: MinimumTlsVersion = MinimumTlsVersion.Tls13

/**
 * The lowest TLS version, said to Node as `minVersion` instead of taken from its default (`tls.DEFAULT_MIN_VERSION`, which an app or the
 * `--tls-min-v1.x` flags change). [options] make a secure context, or a connection or server that makes its own: a connection given a
 * secure context ignores its own, so the context carries it.
 */
internal fun stateMinimumTlsVersion(
    options: dynamic,
    minimum: MinimumTlsVersion,
) {
    options.minVersion = if (minimum == MinimumTlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
}

/** openssl/ssl.h, `SSL_OP_BIT(30)`: part of OpenSSL's ABI, and `crypto.constants.SSL_OP_NO_RENEGOTIATION` in Node. */
private const val SSL_OP_NO_RENEGOTIATION = 1 shl 30

/** openssl/ssl.h, `SSL_OP_BIT(14)`. Without tickets a session would have to be found in a cache, and a `tls.Server` has none of its own. */
private const val SSL_OP_NO_TICKET = 1 shl 14
